package com.simpletavern.app.stage.pages

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.FullEditor
import com.simpletavern.app.stage.ledger.FullEditorSearch
import com.simpletavern.app.stage.ledger.Ledger
import com.simpletavern.app.stage.ledger.LedgerButton
import com.simpletavern.app.stage.ledger.LedgerButtons
import com.simpletavern.app.stage.ledger.LedgerField
import com.simpletavern.app.stage.ledger.LedgerNote
import com.simpletavern.app.stage.ledger.LedgerPage
import com.simpletavern.app.stage.ledger.LedgerRow
import com.simpletavern.app.stage.ledger.LedgerSection
import com.simpletavern.app.stage.session.StageCard
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.LongTermMemory
import com.simpletavern.core.model.MemorySummaryJob
import com.simpletavern.core.model.TaskStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A session's long-term memory (features Me01, Me02): read and edit it, and summarise the messages not yet in
 * it onto its end, with the session's own model. A summary runs in the backend; leaving the page does not stop
 * it, and coming back shows it again.
 */
@Composable
fun MemoryPage(core: SimpleTavernCore, chatId: String, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var memory by remember { mutableStateOf<LongTermMemory?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<MemorySummaryJob?>(null) }
    var progress by remember { mutableStateOf<String?>(null) }
    var line by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var reloads by remember { mutableIntStateOf(0) }
    LaunchedEffect(reloads) {
        runCatching {
            withContext(Dispatchers.IO) { core.getMemory(chatId) to core.listMemorySummaryJobs(chatId).firstOrNull { !it.status.isTerminal } }
        }.onSuccess { (m, running) -> memory = m; if (running != null) job = running; loaded = true }
            .onFailure { line = DataWords.readable(it) to true; loaded = true }
    }
    // A summary being written: its progress until it ends, then the memory read again.
    LaunchedEffect(job?.id) {
        val id = job?.id ?: return@LaunchedEffect
        while (true) {
            val (j, p) = runCatching { withContext(Dispatchers.IO) { core.getMemorySummaryJob(id) to core.getMemorySummaryProgress(id) } }.getOrNull() ?: break
            progress = if (p.totalChunks > 0) "正在总结… 第 ${(p.completedChunks + 1).coerceAtMost(p.totalChunks)} / ${p.totalChunks} 段，已读 ${p.processedMessageCount} / ${p.sourceMessageCount} 条" else "正在总结…"
            if (j.status.isTerminal) {
                line = when (j.status) {
                    TaskStatus.SUCCEEDED -> "总结好了，接在了记忆后面。" to false
                    TaskStatus.STOPPED -> "总结停了，记忆没有改。" to false
                    else -> "总结没成功：" + (j.failureReason ?: "原因不明") to true
                }
                job = null; progress = null; reloads++
                break
            }
            delay(700)
        }
    }

    if (editing) {
        FullEditor("编辑记忆", memory?.content.orEmpty(), onDone = { text ->
            editing = false
            scope.launch {
                runCatching { withContext(Dispatchers.IO) { core.editMemory(chatId, text, memory?.version) } }
                    .onSuccess { line = "记忆改好了。" to false }.onFailure { line = DataWords.readable(it) to true }
                reloads++
            }
        }, onClose = { editing = false })
        return
    }

    LedgerPage("本局记忆", memory?.let { "第 ${it.version} 版 · ${it.updatedAt.take(16).replace('T', ' ')}" }, onClose) {
        line?.let { (t, bad) -> BasicText(t, style = if (bad) Ledger.error else Ledger.note, modifier = Modifier.padding(top = 6.dp)) }
        if (!loaded) { LedgerNote("正在读…"); return@LedgerPage }
        LedgerNote("长期记忆会放进每次请求里，让模型记得早先的事。可以手写，也可以让模型把还没总结过的消息总结进来。")

        LedgerSection("记忆")
        val text = memory?.content.orEmpty()
        if (text.isBlank()) LedgerNote("还是空的。") else BasicText(text, style = Ledger.body, modifier = Modifier.padding(vertical = 6.dp))
        LedgerButtons { LedgerButton("编辑", enabled = job == null) { editing = true } }

        LedgerSection("总结")
        val running = job
        if (running != null) {
            LedgerNote(progress ?: "正在总结…")
            LedgerButtons {
                LedgerButton("停止总结") {
                    scope.launch { runCatching { withContext(Dispatchers.IO) { core.stopTask(running.id) } }.onFailure { line = DataWords.readable(it) to true } }
                }
            }
        } else {
            LedgerNote("用这一局现在的模型，把记忆之后的消息总结一段，接在记忆后面（不会从头重写）。会产生一次正常的请求费用。")
            LedgerButtons {
                LedgerButton("总结新的消息") {
                    scope.launch {
                        runCatching { withContext(Dispatchers.IO) { core.startMemorySummary(chatId) } }
                            .onSuccess { job = it; line = null }.onFailure { line = DataWords.readable(it) to true }
                    }
                }
            }
        }
    }
}

/** One message found by a search: the card it is, which version, and the words around the match. */
class SearchHit(val card: Int?, val version: Int, val number: Int?, val snippet: String)

object SessionSearch {
    /** [around] characters either side of the first match of [query] in [text], on one line. */
    fun snippet(text: String, query: String, around: Int = 40): String {
        val flat = text.replace(Regex("\\s+"), " ").trim()
        val at = FullEditorSearch.matches(flat, query).firstOrNull() ?: return flat.take(around * 2)
        val from = (at - around).coerceAtLeast(0)
        val to = (at + query.length + around).coerceAtMost(flat.length)
        return (if (from > 0) "…" else "") + flat.substring(from, to) + if (to < flat.length) "…" else ""
    }

    /** Where candidate [candidateId] is among [cards]: the card and the version it is, or null for one not on the table. */
    fun locate(cards: List<StageCard>, candidateId: String): Pair<Int, Int>? {
        cards.forEachIndexed { i, c -> c.candidateIds.indexOf(candidateId).takeIf { it >= 0 }?.let { return i to it } }
        return null
    }
}

/**
 * Searching this session's messages (feature F01): every version of every message, newest result first, with the
 * words around the match; a tap goes to that card (and that version).
 */
@Composable
fun SearchPage(core: SimpleTavernCore, chatId: String, cards: List<StageCard>, onGo: (card: Int, version: Int) -> Unit, onClose: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var hits by remember { mutableStateOf<List<SearchHit>?>(null) }
    var line by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(query) {
        val q = query.trim()
        if (q.isEmpty()) { hits = null; return@LaunchedEffect }
        delay(300)
        runCatching { withContext(Dispatchers.IO) { core.searchMessages(chatId, q, 100, 0) } }
            .onSuccess { found ->
                line = null
                hits = found.map { m ->
                    val at = SessionSearch.locate(cards, m.id)
                    SearchHit(at?.first, at?.second ?: 0, at?.let { cards[it.first].number }, SessionSearch.snippet(m.content, q))
                }.sortedByDescending { it.card ?: -1 }
            }
            .onFailure { line = DataWords.readable(it) }
    }
    LedgerPage("搜索这一局", hits?.let { "找到 ${it.size} 条" + if (it.size >= 100) "（只列前 100 条）" else "" }, onClose) {
        LedgerField("要找的字", query, { query = it }, hint = "人名、地名、一句话…", singleLine = true)
        line?.let { BasicText(it, style = Ledger.error, modifier = Modifier.padding(top = 6.dp)) }
        val list = hits
        when {
            list == null -> LedgerNote("每条消息的每个版本都会搜到。")
            list.isEmpty() -> LedgerNote("没找到。")
            else -> list.forEach { h ->
                val where = h.number?.let { n -> "第 $n 张" + if ((cards.getOrNull(h.card!!)?.versions ?: 1) > 1) " · 第 ${h.version + 1} 个版本" else "" } ?: "不在牌上（工具或隐藏的消息）"
                LedgerRow(h.snippet, where, onClick = h.card?.let { c -> { onGo(c, h.version) } })
            }
        }
    }
}
