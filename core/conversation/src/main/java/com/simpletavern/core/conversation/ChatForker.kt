package com.simpletavern.core.conversation

import com.simpletavern.core.data.ChatRepository
import com.simpletavern.core.data.Jsonx
import com.simpletavern.core.data.TaskStore
import com.simpletavern.core.memory.MemoryService
import com.simpletavern.core.model.*
import java.time.Instant
import java.util.UUID

/** Known references are rewritten; opaque source JSON remains provenance, not live state. */
internal class ChatForker(
    private val chats: ChatRepository,
    private val tasks: TaskStore,
    private val memory: MemoryService,
) {
    suspend fun fork(sourceChatId: String, forkAtMessageId: String, newTitle: String?): ChatSession = chats.transaction {
        val source = chats.getSession(sourceChatId) ?: throw StError.NotFound("chat $sourceChatId")
        if (tasks.activeGeneration(sourceChatId).isNotEmpty()) {
            throw StError.Conflict("stop generation before forking this chat")
        }
        val all = chats.pageMessages(sourceChatId, Int.MAX_VALUE, 0)
        val anchorIndex = all.indexOfFirst { it.id == forkAtMessageId || it.selected?.id == forkAtMessageId }
        if (anchorIndex < 0) throw StError.NotFound("selected message $forkAtMessageId")
        val anchor = all[anchorIndex].selected ?: throw StError.Validation("fork node has no selected message")
        val keep = all.take(anchorIndex + 1)
        if (keep.any { node -> node.candidates.any {
            Jsonx.decodeOrNull<GenerationMetadata>(it.generationMetadataJson)?.status in
                setOf("queued", "running", "awaiting_tools", "stopping")
        } }) throw StError.Conflict("fork includes an unfinished answer")
        // Precomputed IDs keep copied anchors and references aligned.
        val nodeIds = keep.associate { it.id to id() }
        val messageIds = buildMap {
            for (node in keep) for (candidate in node.candidates) put(candidate.id, id())
        }
        val now = Instant.now().toString()
        val session = source.copy(
            id = id(), title = newTitle?.trim()?.takeIf { it.isNotEmpty() } ?: "分叉：${source.title}",
            forkedFromChatId = source.id, forkedFromMessageId = anchor.id,
            forkedFromMessageIndex = anchorIndex + 1,
            overrides = source.overrides.copy(longTermMemory = null, scenarioId = null, contextStartMessageId = null,
                contextStartKeepBeforeMessages = null, lastAutoMemorySummaryAfterMessageId = null,
                lastStateMaintenanceAfterMessageId = null,
                autoMemorySummaryNextAskTier = 1),
            // Keep the source scope for referenced presets/world books, but do not claim its source identity.
            sourceId = null, createdAt = now, updatedAt = now,
        )
        val copied = keep.mapIndexed { index, node -> node.copy(
            id = nodeIds.getValue(node.id), chatId = session.id, orderIndex = index.toLong(),
            parentNodeId = node.parentNodeId?.let { nodeIds[it] },
            candidates = node.candidates.map { candidate ->
                val copiedId = messageIds.getValue(candidate.id)
                candidate.copy(id = copiedId, generationMetadataJson =
                    Jsonx.decodeOrNull<GenerationMetadata>(candidate.generationMetadataJson)?.let { metadata ->
                        Jsonx.encode(metadata.copy(chatId = session.id, messageId = copiedId))
                    } ?: candidate.generationMetadataJson)
            },
        ) }
        chats.saveSession(session)
        chats.replaceAllMessages(session.id, copied)
        // Hard fork: no memory, MVU, KG, task, approval or usage-event rows are copied.
        session
    }

    data class Compression(val plan: HistoryCompressionPlan, val checkpoint: MessageCandidate)

    suspend fun copyAll(
        source: ChatSession,
        newTitle: String?,
        compression: Compression? = null,
        configure: suspend (ChatSession) -> ChatSession = { it },
    ): ChatSession = chats.transaction {
        if (tasks.activeGeneration(source.id).isNotEmpty()) {
            throw StError.Conflict("stop generation before copying this chat")
        }
        // A compressed branch copies only its retained tail. In particular, the old prefix
        // and all its alternate versions are never inserted into the destination database rows.
        val plan = compression?.plan
        val offset = plan?.replaced ?: 0
        val retained = chats.pageMessages(source.id, Int.MAX_VALUE, offset)
        if (plan != null && (source.id != plan.chatId || retained.size != plan.kept)) {
            throw StError.Conflict("会话已变化，请重新预览")
        }

        val nodeIds = retained.associate { it.id to id() }
        val messageIds = buildMap {
            for (node in retained) for (candidate in node.candidates) put(candidate.id, id())
        }
        val lastSelectedId = retained.lastOrNull()?.selected?.id ?: plan?.throughMessageId
        val now = Instant.now().toString()
        val session = source.copy(
            id = id(),
            title = newTitle?.trim()?.takeIf { it.isNotEmpty() } ?: "${source.title}-新分支",
            forkedFromChatId = source.id,
            forkedFromMessageId = lastSelectedId,
            forkedFromMessageIndex = offset + retained.size,
            overrides = source.overrides.copy(
                // A branch gets a snapshot. Further edits must not rewrite its parent.
                scenarioId = null,
                contextStartKeepBeforeMessages = if (plan == null) source.overrides.contextStartKeepBeforeMessages else null,
                autoMemorySummaryNextAskTier = if (plan == null) source.overrides.autoMemorySummaryNextAskTier else 1,
                contextStartMessageId = if (plan != null) null else source.overrides.contextStartMessageId?.let {
                    nodeIds[it] ?: messageIds[it]
                },
                lastAutoMemorySummaryAfterMessageId = source.overrides.lastAutoMemorySummaryAfterMessageId?.let {
                    messageIds[it] ?: nodeIds[it]
                },
                lastStateMaintenanceAfterMessageId = source.overrides.lastStateMaintenanceAfterMessageId?.let {
                    messageIds[it] ?: nodeIds[it]
                },
            ),
            sourceId = null,
            createdAt = now,
            updatedAt = now,
        )
        val first = compression?.let { MessageNode(id(), session.id, 0L, listOf(it.checkpoint)) }
        val copied = retained.mapIndexed { index, node -> node.copy(
            id = nodeIds.getValue(node.id),
            chatId = session.id,
            orderIndex = if (first == null) index.toLong() else index + 1L,
            parentNodeId = node.parentNodeId?.let { nodeIds[it] ?: first?.id },
            candidates = node.candidates.map { candidate ->
                val copiedId = messageIds.getValue(candidate.id)
                candidate.copy(
                    id = copiedId,
                    characterId = candidate.characterId ?: source.characterId.takeIf {
                        !source.isGroup && candidate.role == ChatRole.assistant
                    },
                    generationMetadataJson = Jsonx.decodeOrNull<GenerationMetadata>(candidate.generationMetadataJson)?.let { metadata ->
                        // No worker is copied; stale imported/live markers describe interrupted history here.
                        val status = if (metadata.status in setOf("queued", "running", "awaiting_tools", "stopping"))
                            "interrupted" else metadata.status
                        Jsonx.encode(metadata.copy(chatId = session.id, messageId = copiedId, status = status))
                    } ?: candidate.generationMetadataJson,
                )
            },
        ) }
        val configured = configure(session)
        chats.saveSession(configured)
        chats.replaceAllMessages(configured.id, if (first == null) copied else listOf(first) + copied)
        memory.copySnapshot(source.id, configured.id, nodeIds, messageIds)
        // Group promotion substitutes a different set of rules. A normal branch inherits the
        // parent's state, including which extractions have already contributed to that state.
        if (source.isGroup == configured.isGroup) chats.copyBranchExtractions(retained, copied)
        chats.getSession(configured.id) ?: throw StError.NotFound(configured.id)
    }

    private fun id() = UUID.randomUUID().toString().replace("-", "")
}
