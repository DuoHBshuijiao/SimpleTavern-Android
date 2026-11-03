package com.simpletavern.app.stage.pages

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import com.simpletavern.app.stage.ledger.Ledger
import com.simpletavern.app.stage.ledger.LedgerButton
import com.simpletavern.app.stage.ledger.LedgerButtons
import com.simpletavern.app.stage.ledger.LedgerNote
import com.simpletavern.app.stage.ledger.LedgerPage
import com.simpletavern.app.stage.ledger.LedgerRow
import com.simpletavern.app.stage.ledger.LedgerSection
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.CharacterCard
import com.simpletavern.core.model.ChatOverrides
import com.simpletavern.core.model.ChatSession
import com.simpletavern.core.model.WorldBook
import com.simpletavern.core.model.WorldBookAttachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant

/**
 * Which world books a session uses (features W06, W08, W09), as the author ruled: a session follows the books
 * bound to its character until one is taken off or put on in it; from then on the session keeps its own list
 * (the backend's "session" selection mode), which later changes to the character do not touch.
 */
object SessionBooks {
    enum class From(val label: String) {
        CHARACTER("跟着角色"), SESSION("这一局挂的"), GLOBAL("全局"), BOOK("书里记着这一局"),
    }

    class Mounted(val book: WorldBook, val from: From)

    /** Where each book the session uses ([active], as the backend lists them) comes from. */
    fun mounted(chat: ChatSession, character: CharacterCard?, active: List<WorldBook>): List<Mounted> {
        val o = chat.overrides
        val own = o.worldBookAttachments.map { it.worldBookId }
        val characters = character?.attachedWorldBookIds.orEmpty()
        return active.map { b ->
            val from = when {
                o.worldBookSelectionMode != "session" && b.id in characters -> From.CHARACTER
                o.worldBookSelectionMode != "character" && b.id in own -> From.SESSION
                b.globalActive -> From.GLOBAL
                else -> From.BOOK
            }
            Mounted(b, from)
        }
    }

    /** The session follows its character's books, with nothing of its own. */
    fun following(o: ChatOverrides) = o.worldBookSelectionMode == "merge" && o.worldBookAttachments.isEmpty()

    /** The books the session lists itself, once it keeps its own: what it showed, the character's included. */
    private fun ownList(o: ChatOverrides, character: CharacterCard?): List<WorldBookAttachment> {
        val kept = if (o.worldBookSelectionMode == "character") emptyList() else o.worldBookAttachments
        val inherited = if (o.worldBookSelectionMode == "session") emptyList() else character?.attachedWorldBookIds.orEmpty()
            .filter { id -> kept.none { it.worldBookId == id } }.map { WorldBookAttachment(it) }
        return kept + inherited
    }

    /** Takes book [id] off the session. A global book is excluded from it; one only the book itself names is not handled here. */
    fun unmount(o: ChatOverrides, character: CharacterCard?, id: String, global: Boolean): ChatOverrides {
        val own = ownList(o, character)
        return when {
            own.any { it.worldBookId == id } -> o.copy(worldBookSelectionMode = "session", worldBookAttachments = own.filterNot { it.worldBookId == id })
            global -> o.copy(worldBookGlobalExclusions = (o.worldBookGlobalExclusions + id).distinct())
            else -> o
        }
    }

    /** Puts book [id] on the session (or lets a global one back in). */
    fun mount(o: ChatOverrides, character: CharacterCard?, id: String): ChatOverrides {
        if (id in o.worldBookGlobalExclusions) return o.copy(worldBookGlobalExclusions = o.worldBookGlobalExclusions - id)
        val own = ownList(o, character)
        if (own.any { it.worldBookId == id }) return o
        return o.copy(worldBookSelectionMode = "session", worldBookAttachments = own + WorldBookAttachment(id))
    }

    /** Back to following the character's books. */
    fun follow(o: ChatOverrides): ChatOverrides = o.copy(worldBookSelectionMode = "merge", worldBookAttachments = emptyList())
}

/** The world book library (features W01, W02): every book, importing one, and reading what is in it. */
@Composable
fun WorldBookLibraryPage(core: SimpleTavernCore, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var books by remember { mutableStateOf<List<WorldBook>?>(null) }
    var reading by remember { mutableStateOf<WorldBook?>(null) }
    var line by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var reloads by remember { mutableIntStateOf(0) }
    LaunchedEffect(reloads) {
        books = runCatching { withContext(Dispatchers.IO) { core.listWorldBooks().sortedBy { it.name } } }
            .onFailure { line = DataWords.readable(it) to true }.getOrDefault(emptyList())
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        line = "正在导入…" to false
        scope.launch {
            line = runCatching { withContext(Dispatchers.IO) { core.importWorldBook(uri, uri.lastPathSegment?.substringAfterLast('/') ?: "世界书.json") } }
                .fold({ r -> "导入了「${r.worldBook.name}」，${r.worldBook.entries.size} 条" + (r.warnings.takeIf { it.isNotEmpty() }?.let { "（${it.size} 处提醒）" } ?: "") + "。还没挂到任何角色或会话上。" to false },
                    { DataWords.readable(it) to true })
            reloads++
        }
    }
    reading?.let { b -> WorldBookReadPage(b, onClose = { reading = null }); return }
    LedgerPage("世界书", books?.let { "${it.size} 本" }, onClose) {
        line?.let { (t, bad) -> BasicText(t, style = if (bad) Ledger.error else Ledger.note, modifier = Modifier.padding(top = 6.dp)) }
        LedgerButtons { LedgerButton("导入世界书…") { pick.launch(arrayOf("application/json", "text/plain", "*/*")) } }
        LedgerNote("SimpleTavern 或 SillyTavern 的世界书 JSON。挂到角色上在角色卡里，挂到某一局在「本局」里。")
        LedgerSection("书库")
        when (val list = books) {
            null -> LedgerNote("正在读…")
            else -> if (list.isEmpty()) LedgerNote("还没有世界书。") else list.forEach { b ->
                LedgerRow(b.name, listOfNotNull("${b.entries.size} 条", "全局".takeIf { b.globalActive }, "导入的".takeIf { b.sourceNamespace != null }).joinToString(" · ")) { reading = b }
            }
        }
    }
}

/** A book's entries, to read (editing them is low priority for the author, M2). */
@Composable
private fun WorldBookReadPage(book: WorldBook, onClose: () -> Unit) {
    var open by remember { mutableStateOf<String?>(null) }
    LedgerPage(book.name, "${book.entries.size} 条 · 点一条看全文", onClose) {
        book.entries.sortedBy { it.orderIndex }.forEach { e ->
            val title = e.title.ifBlank { e.regex.ifBlank { "（无标题）" } }
            val detail = listOfNotNull(
                "关键词：${e.regex}".takeIf { e.regex.isNotBlank() && e.title.isNotBlank() },
                "常驻".takeIf { e.constantActive }, "已停用".takeIf { !e.enabled },
            ).joinToString(" · ").ifBlank { null }
            LedgerRow(title, detail, picked = open == e.id) { open = if (open == e.id) null else e.id }
            if (open == e.id) LedgerNote(e.content.ifBlank { "（没有内容）" })
        }
    }
}

/** The books session [chatId] uses, where each comes from, taking them off and putting others on. */
@Composable
fun SessionWorldBooksPage(core: SimpleTavernCore, chatId: String, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var chat by remember { mutableStateOf<ChatSession?>(null) }
    var character by remember { mutableStateOf<CharacterCard?>(null) }
    var mounted by remember { mutableStateOf<List<SessionBooks.Mounted>>(emptyList()) }
    var library by remember { mutableStateOf<List<WorldBook>>(emptyList()) }
    var line by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var reloads by remember { mutableIntStateOf(0) }
    LaunchedEffect(reloads) {
        runCatching {
            withContext(Dispatchers.IO) {
                val c = core.getChat(chatId)
                val ch = runCatching { core.getCharacter(c.characterId) }.getOrNull()
                listOf(c, ch, SessionBooks.mounted(c, ch, core.activeWorldBooks(chatId)), core.listWorldBooks().sortedBy { it.name })
            }
        }.onSuccess { (c, ch, m, l) ->
            @Suppress("UNCHECKED_CAST")
            run { chat = c as ChatSession; character = ch as CharacterCard?; mounted = m as List<SessionBooks.Mounted>; library = l as List<WorldBook> }
        }.onFailure { line = DataWords.readable(it) to true }
    }
    fun change(say: String, edit: (ChatOverrides) -> ChatOverrides) {
        if (chat == null || busy) return
        busy = true
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val now = core.getChat(chatId)
                    core.saveChat(now.copy(overrides = edit(now.overrides), updatedAt = Instant.now().toString()))
                }
            }.onSuccess { line = say to false }.onFailure { line = DataWords.readable(it) to true }
            busy = false
            reloads++
        }
    }
    val c = chat
    LedgerPage("本局世界书", c?.title, onClose) {
        line?.let { (t, bad) -> BasicText(t, style = if (bad) Ledger.error else Ledger.note, modifier = Modifier.padding(top = 6.dp)) }
        if (c == null) { LedgerNote("正在读…"); return@LedgerPage }
        val following = SessionBooks.following(c.overrides)
        LedgerNote(if (following) "这一局跟着角色挂的书走。在这里卸下或加挂一本后，这一局就单独记自己的书单，以后改角色卡上的书不影响它。"
            else "这一局单独记着自己的书单。")
        if (!following) LedgerButtons { LedgerButton("改回跟着角色", enabled = !busy) { change("这一局又跟着角色的书了。") { SessionBooks.follow(it) } } }

        LedgerSection("正在用")
        if (mounted.isEmpty()) LedgerNote("这一局没有用任何世界书。")
        mounted.forEach { m ->
            val canRemove = m.from != SessionBooks.From.BOOK
            LedgerRow(m.book.name, "${m.from.label} · ${m.book.entries.size} 条" + if (canRemove) " · 点一下卸下" else "") {
                if (canRemove) change("卸下了「${m.book.name}」。") { SessionBooks.unmount(it, character, m.book.id, m.book.globalActive) }
            }
        }

        LedgerSection("可以挂上")
        val inUse = mounted.map { it.book.id }.toSet()
        val more = library.filter { it.id !in inUse }
        if (more.isEmpty()) LedgerNote("书库里没有别的书了。导入在「设置 → 世界书」。")
        more.forEach { b ->
            LedgerRow(b.name, "${b.entries.size} 条 · 点一下挂上" + if (b.id in c.overrides.worldBookGlobalExclusions) "（全局书，这一局排除了）" else "") {
                change("挂上了「${b.name}」。") { SessionBooks.mount(it, character, b.id) }
            }
        }
    }
}
