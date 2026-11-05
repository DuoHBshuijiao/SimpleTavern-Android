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
import com.simpletavern.app.stage.ledger.LedgerConfirm
import com.simpletavern.core.model.ChatSession
import com.simpletavern.core.model.LongTermMemory
import com.simpletavern.core.model.Scenario
import com.simpletavern.core.model.MemorySummaryJob
import com.simpletavern.core.model.TaskStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A session's long-term memory (features Me01, Me02, Me07). The memory belongs to the scenario the session
 * mounts: one story line of the character, shared by every session that mounts it. Here the scenario is
 * mounted, changed, renamed or deleted; its memory read and edited; and the messages not yet in it summarised
 * onto its end with the session's own model. A summary runs in the backend; leaving the page does not stop it,
 * and coming back shows it again.
 */
@Composable
fun MemoryPage(core: SimpleTavernCore, chatId: String, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var memory by remember { mutableStateOf<LongTermMemory?>(null) }
    var chat by remember { mutableStateOf<ChatSession?>(null) }
    var scenario by remember { mutableStateOf<Scenario?>(null) }
    var scenarios by remember { mutableStateOf<List<Scenario>>(emptyList()) }
    var sharing by remember { mutableIntStateOf(0) }
    var loaded by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf<String?>(null) }
    var creating by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<MemorySummaryJob?>(null) }
    var progress by remember { mutableStateOf<String?>(null) }
    var line by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var reloads by remember { mutableIntStateOf(0) }
    LaunchedEffect(reloads) {
        runCatching {
            withContext(Dispatchers.IO) {
                val c = core.getChat(chatId)
                val s = c.overrides.scenarioId?.let { runCatching { core.getScenario(it) }.getOrNull() }
                val shared = s?.let { m -> core.listChats().count { it.overrides.scenarioId == m.id } } ?: 0
                listOf(c, s, core.listScenarios(c.characterId), shared, core.getMemory(chatId),
                    core.listMemorySummaryJobs(chatId).firstOrNull { !it.status.isTerminal })
            }
        }.onSuccess { r ->
            chat = r[0] as ChatSession; scenario = r[1] as Scenario?
            @Suppress("UNCHECKED_CAST")
            scenarios = r[2] as List<Scenario>
            sharing = r[3] as Int; memory = r[4] as LongTermMemory?
            (r[5] as MemorySummaryJob?)?.let { job = it }
            loaded = true
        }.onFailure { line = DataWords.readable(it) to true; loaded = true }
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
    fun act(done: String?, block: suspend () -> Unit) = scope.launch {
        runCatching { withContext(Dispatchers.IO) { block() } }
            .onSuccess { line = done?.let { it to false } }.onFailure { line = DataWords.readable(it) to true }
        reloads++
    }

    if (editing) {
        FullEditor("编辑记忆", memory?.content.orEmpty(), onDone = { text ->
            editing = false
            act("记忆改好了。") { core.editMemory(chatId, text, memory?.version) }
        }, onClose = { editing = false })
        return
    }

    val mounted = scenario
    LedgerPage("本局记忆", mounted?.let { "情景「${it.name}」" + if (it.version > 0) " · 第 ${it.version} 版" else "" } ?: "没挂情景", onClose) {
        line?.let { (t, bad) -> BasicText(t, style = if (bad) Ledger.error else Ledger.note, modifier = Modifier.padding(top = 6.dp)) }
        if (!loaded) { LedgerNote("正在读…"); return@LedgerPage }
        LedgerNote("长期记忆会放进每次请求里，让模型记得早先的事。记忆属于情景：一个角色的一条故事线。挂同一个情景的几局共用一份记忆，哪一局总结都接在它后面。")

        LedgerSection("情景")
        if (mounted == null) {
            LedgerNote("这一局没挂情景，不带长期记忆。在这里写记忆或总结时，会新建一个用这一局名字的情景并挂上。")
        } else {
            LedgerRow(mounted.name, if (sharing > 1) "$sharing 局挂着它" else "只有这一局挂着它")
        }
        val naming0 = naming
        val creating0 = creating
        when {
            deleting && mounted != null -> LedgerConfirm("删掉情景「${mounted.name}」和它的记忆？挂着它的 $sharing 局都会变成没挂情景。删了找不回来。", "删掉",
                onYes = { deleting = false; act("情景删掉了。") { core.deleteScenario(mounted.id) } }, onNo = { deleting = false })
            naming0 != null && mounted != null -> {
                LedgerField("情景的名字", naming0, { naming = it }, singleLine = true)
                LedgerButtons {
                    LedgerButton("改名", enabled = naming0.isNotBlank()) {
                        naming = null
                        act("改好了。") { core.saveScenario(mounted.id, naming0, mounted.content, mounted.version) }
                    }
                    LedgerButton("算了") { naming = null }
                }
            }
            creating0 != null -> {
                LedgerField("新情景的名字", creating0, { creating = it }, singleLine = true, hint = chat?.title)
                LedgerNote("新情景的记忆是空的，建好就挂到这一局。")
                LedgerButtons {
                    LedgerButton("建好并挂上") {
                        creating = null; picking = false
                        act("挂上了新情景。") {
                            val made = core.createScenario(chat!!.characterId, creating0.ifBlank { chat?.title.orEmpty() })
                            core.mountScenario(chatId, made.id)
                        }
                    }
                    LedgerButton("算了") { creating = null }
                }
            }
            picking -> {
                val others = scenarios.filter { it.id != mounted?.id }
                if (others.isEmpty()) LedgerNote("这个角色还没有别的情景。")
                others.forEach { s ->
                    LedgerRow(s.name, s.content.replace(Regex("\\s+"), " ").take(40).ifBlank { "记忆是空的" }) {
                        picking = false
                        act("挂上了「${s.name}」。") { core.mountScenario(chatId, s.id) }
                    }
                }
                LedgerButtons {
                    LedgerButton("新建情景…") { creating = "" }
                    LedgerButton("算了") { picking = false }
                }
            }
            else -> LedgerButtons {
                LedgerButton(if (mounted == null) "挂一个…" else "换一个…", enabled = job == null) { picking = true }
                if (mounted != null) {
                    LedgerButton("卸下", enabled = job == null) { act("卸下了，这一局不再带记忆。") { core.mountScenario(chatId, null) } }
                    LedgerButton("改名…") { naming = mounted.name }
                    LedgerButton("删掉…", danger = true, enabled = job == null) { deleting = true }
                }
            }
        }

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

/** One message found across sessions: which session, whose, and the words around the match. */
class GlobalHit(val chatId: String, val candidateId: String, val session: String, val character: String, val snippet: String, val at: String)

/**
 * Searching every session (feature F02), newest first. A tap opens that session at the card found ([onGo] with
 * the session and the message version's id).
 */
@Composable
fun GlobalSearchPage(core: SimpleTavernCore, onGo: (chatId: String, candidateId: String) -> Unit, onClose: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var hits by remember { mutableStateOf<List<GlobalHit>?>(null) }
    var line by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(query) {
        val q = query.trim()
        if (q.isEmpty()) { hits = null; return@LaunchedEffect }
        delay(350)
        runCatching {
            withContext(Dispatchers.IO) {
                val found = core.searchAllMessages(q, 200)
                val chats = core.listChats().associateBy { it.id }
                val names = core.listCharacters().associate { it.id to it.name }
                found.mapNotNull { h ->
                    val chat = chats[h.chatId] ?: return@mapNotNull null
                    GlobalHit(h.chatId, h.candidate.id, chat.title, names[chat.characterId].orEmpty(), SessionSearch.snippet(h.candidate.content, q), h.candidate.createdAt)
                }
            }
        }.onSuccess { hits = it; line = null }.onFailure { line = DataWords.readable(it) }
    }
    LedgerPage("搜索全部会话", hits?.let { list -> "找到 ${list.size} 条，在 ${list.map { it.chatId }.distinct().size} 局里" + if (list.size >= 200) "（只列最新的 200 条）" else "" }, onClose) {
        LedgerField("要找的字", query, { query = it }, hint = "人名、地名、一句话…", singleLine = true)
        line?.let { BasicText(it, style = Ledger.error, modifier = Modifier.padding(top = 6.dp)) }
        val list = hits
        when {
            list == null -> LedgerNote("所有会话里每条消息的每个版本都会搜到，新的在前。点一条就打开那一局，翻到那张牌。")
            list.isEmpty() -> LedgerNote("没找到。")
            else -> list.forEach { h ->
                LedgerRow(h.snippet, listOf(h.character, h.session, h.at.take(10)).filter { it.isNotBlank() }.joinToString(" · ")) { onGo(h.chatId, h.candidateId) }
            }
        }
    }
}
