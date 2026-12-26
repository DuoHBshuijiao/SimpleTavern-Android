package com.simpletavern.core.memory

import com.simpletavern.core.data.ChatRepository
import com.simpletavern.core.data.Jsonx
import com.simpletavern.core.data.MemoryStore
import com.simpletavern.core.data.TaskStore
import com.simpletavern.core.model.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.security.MessageDigest

/** Preview, generation and commit share one definition of the boundary, including tool exchanges. */
internal class HistoryCompression(
    private val chats: ChatRepository,
    private val memory: MemoryStore,
    private val tasks: TaskStore,
) {
    suspend fun plan(chatId: String, keep: Int, ownTask: String? = null): HistoryCompressionPlan = chats.transaction {
        val session = chats.getSession(chatId) ?: throw StError.NotFound("会话不存在")
        if (tasks.activeGeneration(chatId).isNotEmpty() || tasks.activeMaintenance(chatId).isNotEmpty() ||
            tasks.activeSummaries(chatId).any { it.id != ownTask })
            throw StError.Conflict("请先结束当前会话正在进行的回复、状态维护或记忆总结")
        val count = chats.messageCount(chatId)
        if (keep < 0 || count - keep < 2) throw StError.Validation("至少留出两条旧消息用于压缩")
        if (count > 20_000) throw StError.Validation("一次最多检查两万条记录，请先缩小会话范围")
        val boundary = count.toInt() - keep
        val digest = MessageDigest.getInstance("SHA-256")
        fun record(json: String) {
            digest.update(json.toByteArray())
            digest.update(0)
        }
        // A changed alternate, attachment, author or memory is a different operation even if the
        // selected prose looks identical. Do not keep a second full snapshot in a task row.
        record(Jsonx.encode(session))
        memory.getMemory(chatId)?.let { record(Jsonx.encode(it)) }
        var previous = -1L
        var length = 0L
        var offset = 0
        var chainStart = -1
        var cut = boundary
        var through = ""
        var texts = 0
        var characters = 0
        var alternatives = 0
        var files = 0
        var chunks = 0
        var chunkSize = 0
        var chunkTexts = 0
        // Move the cut back to the start of any call/results/reply group straddling it.
        while (offset < count) {
            currentCoroutineContext().ensureActive()
            val page = chats.pageMessages(chatId, 200, offset)
            if (page.isEmpty()) throw StError.Conflict("会话记录已变化，请重新预览")
            for (node in page) {
                if (node.orderIndex <= previous) throw StError.Conflict("消息顺序异常，无法安全压缩")
                previous = node.orderIndex
                val current = node.selected ?: throw StError.Conflict("有消息没有选中版本")
                if (offset == boundary && chainStart >= 0) cut = chainStart
                if (current.role == ChatRole.tool || current.role == ChatRole.assistant &&
                    !current.toolCallsJson.isNullOrBlank() && current.toolCallsJson != "[]") {
                    if (chainStart == -1) chainStart = offset
                } else chainStart = -1
                val json = Jsonx.encode(node)
                length += json.length
                if (length > 20_000_000L) throw StError.Validation("会话内容过长，无法在一次操作中安全压缩")
                record(json)
                offset++
            }
        }
        if (cut < 2) throw StError.Validation("保留完整的工具调用后，可压缩的消息不足两条")
        offset = 0
        while (offset < cut) {
            currentCoroutineContext().ensureActive()
            val page = chats.pageMessages(chatId, minOf(200, cut - offset), offset)
            if (page.isEmpty()) throw StError.Conflict("会话记录已变化，请重新预览")
            for (node in page) {
                val c = node.selected!!
                through = c.id
                alternatives += node.candidates.size - 1
                files += node.candidates.sumOf { it.images.size + it.attachments.size }
                val row = SelectedMessage(node.id, node.orderIndex, c)
                if (!eligibleForSummary(row)) continue
                val size = summaryLine(row).length
                if (size > 50_000) throw StError.Validation("有一条消息超过五万字符，无法完整总结")
                if (chunkTexts == 0 || chunkTexts == 500 || chunkSize + size > 50_000) {
                    chunks++; chunkSize = 0; chunkTexts = 0
                }
                chunkTexts++
                chunkSize += size
                characters += c.content.length
                texts++
            }
            offset += page.size
        }
        if (texts == 0) throw StError.Validation("选中的范围没有可总结的已完成正文")
        if (chunks > 128) throw StError.Validation("分段请求超过 128 次，无法一次压缩")
        HistoryCompressionPlan(chatId, keep, count.toInt() - cut, cut, texts, alternatives,
            files, characters, chunks, through, java.util.Base64.getEncoder().encodeToString(digest.digest()))
    }

    suspend fun check(expected: HistoryCompressionPlan, taskId: String? = null) {
        if (plan(expected.chatId, expected.requestedKeep, taskId) != expected)
            throw StError.Conflict("消息、候选、设置或情景记忆已经变化，请重新预览")
    }
}

internal fun eligibleForSummary(row: SelectedMessage): Boolean {
    val c = row.candidate
    if (c.role !in setOf(ChatRole.user, ChatRole.assistant, ChatRole.system) || c.content.isBlank()) return false
    val status = Jsonx.decodeOrNull<GenerationMetadata>(c.generationMetadataJson)?.status?.lowercase()
    return status !in setOf("queued", "running", "awaiting_tools", "stopping", "stopped", "failed", "interrupted")
}

internal fun summaryLine(row: SelectedMessage) =
    "${row.candidate.senderName ?: row.candidate.role.name}: ${row.candidate.content}\n"
