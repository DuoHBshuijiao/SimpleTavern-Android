package com.simpletavern.app.stage.pages

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.ChatSession
import com.simpletavern.core.model.ForkLineage
import com.simpletavern.core.model.MessageNode
import com.simpletavern.core.model.StError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Both a whole-chat copy and a fork at a message store the original selected candidate ID.
 * Copied nodes have new IDs. The historical one-based ordinal is a label, never a lookup key.
 */
internal class Lineage(
    val current: ChatSession,
    val upstream: ForkLineage,
    val source: ChatSession?,
    val origin: MessageNode?,
    val focus: MessageNode?,
    val children: List<ChatSession>,
    val siblings: List<ChatSession>,
) {
    private val versions = focus?.candidates?.mapIndexed { i, message -> message.id to i + 1 }?.toMap().orEmpty()
    val related = if (focus == null) emptyList() else children.filter {
        it.forkedFromMessageId == focus.id || it.forkedFromMessageId?.let(versions::containsKey) == true
    }
    fun versionOf(child: ChatSession) = child.forkedFromMessageId?.let(versions::get)
    val originalVersion = origin?.candidates?.indexOfFirst { it.id == upstream.originMessageId }
        ?.takeIf { it >= 0 }?.plus(1)

    companion object {
        private suspend fun resolve(core: SimpleTavernCore, chatId: String, id: String?): MessageNode? {
            if (id == null) return null
            val node = try {
                core.getMessageNodeForCandidate(id)
            } catch (_: StError.NotFound) {
                // A historical import can carry a node ID instead of a candidate ID.
                try { core.getMessageNode(id) } catch (_: StError.NotFound) { null }
            }
            return node?.takeIf { it.chatId == chatId && (it.id == id || it.candidates.any { c -> c.id == id }) }
        }

        suspend fun read(core: SimpleTavernCore, chatId: String, anchor: String? = null): Lineage = withContext(Dispatchers.IO) {
            val upstream = core.forkLineage(chatId)
            val chats = core.listChats()
            val current = chats.firstOrNull { it.id == chatId } ?: throw StError.NotFound("chat")
            val source = chats.firstOrNull { it.id == upstream.originChatId && it.id != chatId }
            val peers = upstream.siblings.mapTo(mutableSetOf()) { it.id }
            val recent = compareByDescending<ChatSession> { it.createdAt }.thenBy { it.id }
            Lineage(
                current, upstream, source,
                source?.let { resolve(core, it.id, upstream.originMessageId) },
                resolve(core, chatId, anchor),
                chats.filter { it.id != chatId && it.forkedFromChatId == chatId }.sortedWith(recent),
                chats.filter { it.id in peers && it.forkedFromChatId == upstream.originChatId &&
                    it.forkedFromMessageId == upstream.originMessageId }.sortedWith(recent),
            )
        }
    }

    /** Recheck the destination on tap. Never switch the selected candidate just to visit the source. */
    suspend fun destination(core: SimpleTavernCore, target: ChatSession): Pair<String, String?> = withContext(Dispatchers.IO) {
        val live = core.getChat(target.id)
        if (live.id == current.id || live.isGroup != target.isGroup) throw StError.Conflict("destination changed")
        if (target.id == source?.id) {
            val latest = core.forkLineage(current.id)
            if (latest.originChatId != live.id || latest.originMessageId != upstream.originMessageId)
                throw StError.Conflict("origin changed")
            val node = resolve(core, live.id, latest.originMessageId)
            if (node?.id != origin?.id || node?.selected?.id != origin?.selected?.id)
                throw StError.Conflict("origin message changed")
            live.id to node?.id
        } else {
            if (live.forkedFromChatId != target.forkedFromChatId || live.forkedFromMessageId != target.forkedFromMessageId)
                throw StError.Conflict("branch changed")
            live.id to null
        }
    }
}

@Composable
internal fun LineageEntry(onOpen: () -> Unit) {
    LedgerRow("来源与分支", "回到来源消息，查看子分支和同一位置的其他分支", onClick = onOpen)
}

private val dateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

private fun forkPoint(index: Int?): String = when {
    index == 0 -> "从空会话创建"
    index != null && index > 0 -> "创建时第 $index 条消息"
    else -> "未记录原位置"
}

@Composable
private fun BranchRows(title: String, rows: List<ChatSession>, enabled: Boolean,
                       version: (ChatSession) -> Int? = { null }, open: (ChatSession) -> Unit) {
    LedgerSection("$title · ${rows.size}")
    if (rows.isEmpty()) {
        LedgerNote("这里还没有分支。")
        return
    }
    var count by remember(rows) { mutableIntStateOf(24) }
    rows.take(count).forEach { row ->
        key(row.id) {
            val created = remember(row.createdAt) {
                runCatching { Instant.parse(row.createdAt).atZone(ZoneId.systemDefault()).format(dateFormat) }.getOrNull()
            }
            val detail = listOfNotNull(
                forkPoint(row.forkedFromMessageIndex), version(row)?.let { "版本 $it" }, created,
                "群聊".takeIf { row.isGroup },
            ).joinToString(" · ")
            LedgerRow(row.title.ifBlank { "未命名会话" }, detail, onClick = if (enabled) ({ open(row) }) else null)
        }
    }
    if (count < rows.size) LedgerButtons { LedgerButton("继续显示（剩余 ${rows.size - count}）") { count += 24 } }
}

@Composable
internal fun LineagePage(
    core: SimpleTavernCore,
    chatId: String,
    anchor: String? = null,
    onOpen: (String, String?) -> Unit,
    onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var focused by remember(chatId, anchor) { mutableStateOf(anchor != null) }
    var data by remember(chatId, anchor) { mutableStateOf<Lineage?>(null) }
    var problem by remember(chatId, anchor) { mutableStateOf<String?>(null) }
    var reload by remember(chatId, anchor) { mutableIntStateOf(0) }
    var busy by remember(chatId, anchor) { mutableStateOf(false) }
    LaunchedEffect(chatId, anchor, reload) {
        data = null
        try {
            data = Lineage.read(core, chatId, anchor)
        } catch (e: CancellationException) {
            throw e
        } catch (_: StError.NotFound) {
            problem = "当前会话已被删除。"
        } catch (_: Exception) {
            problem = "无法读取分支，请重试。"
        }
    }
    fun open(target: ChatSession) {
        val loaded = data ?: return
        if (busy) return
        busy = true
        scope.launch(Dispatchers.Main.immediate) {
            try {
                val (id, node) = loaded.destination(core, target)
                onOpen(id, node)
            } catch (e: CancellationException) {
                throw e
            } catch (_: StError.NotFound) {
                problem = "目标会话已删除。"
                reload++
            } catch (_: StError.Conflict) {
                problem = "分支或来源消息已变化，请核对更新后的信息。"
                reload++
            } catch (_: Exception) {
                problem = "暂时无法打开会话，请重试。"
            } finally {
                busy = false
            }
        }
    }
    LedgerPage(if (focused) "此处的分支" else "来源与分支", data?.current?.title, onClose) {
        problem?.let { BasicText(it, style = Ledger.error) }
        val loaded = data
        if (loaded == null) {
            if (problem == null) LedgerNote("正在读取分支…")
            else LedgerButtons { LedgerButton("重新加载") { problem = null; reload++ } }
            return@LedgerPage
        }
        if (focused) {
            val node = loaded.focus
            if (node == null) LedgerNote("原消息已删除或不在此会话中。")
            else {
                LedgerNote(node.selected?.content?.trim()?.take(120)?.ifBlank { null } ?: "这条消息没有正文。")
                if (node.candidates.size > 1) LedgerNote("当前为版本 ${node.selectedIndex + 1}，下方包括其他版本建立的分支。")
            }
            LedgerButtons { LedgerButton("查看全部分支（${loaded.children.size}）") { focused = false } }
            if (node != null) BranchRows("从此处建立", loaded.related, !busy, loaded::versionOf, ::open)
            return@LedgerPage
        }
        if (anchor != null) LedgerButtons { LedgerButton("仅看此处的分支") { focused = true } }
        LedgerSection("来源会话")
        val source = loaded.source
        val node = loaded.origin
        when {
            loaded.upstream.originChatId == null -> LedgerNote("当前会话没有记录来源。")
            source == null -> LedgerNote("来源会话已删除或未导入。当前分支可以继续使用。")
            else -> {
                val original = loaded.originalVersion
                val detail = when {
                    loaded.upstream.originMessageId == null -> forkPoint(loaded.upstream.originMessageIndex)
                    node == null -> "来源消息或原版本已删除。可打开会话，无法定位原消息。"
                    original != null && original != node.selectedIndex + 1 ->
                        "分支来自版本 $original。将定位到同一条消息，保留当前版本 ${node.selectedIndex + 1}。"
                    else -> forkPoint(loaded.upstream.originMessageIndex) + " · 定位原消息"
                }
                LedgerRow(source.title.ifBlank { "未命名会话" }, if (source.isGroup) "群聊 · $detail" else detail,
                    onClick = if (!busy) ({ open(source) }) else null)
            }
        }
        BranchRows("子分支", loaded.children, !busy, open = ::open)
        if (loaded.siblings.isNotEmpty()) BranchRows("同一来源位置的其他分支", loaded.siblings, !busy, open = ::open)
    }
}
