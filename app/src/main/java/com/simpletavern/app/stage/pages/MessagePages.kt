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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.FullEditor
import com.simpletavern.app.stage.ledger.Ledger
import com.simpletavern.app.stage.ledger.LedgerButton
import com.simpletavern.app.stage.ledger.LedgerButtons
import com.simpletavern.app.stage.ledger.LedgerConfirm
import com.simpletavern.app.stage.ledger.LedgerField
import com.simpletavern.app.stage.ledger.LedgerNote
import com.simpletavern.app.stage.ledger.LedgerPage
import com.simpletavern.app.stage.ledger.LedgerRow
import com.simpletavern.app.stage.ledger.LedgerSection
import com.simpletavern.core.api.CharacterCardImportDraft
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.ChatRole
import com.simpletavern.core.model.MessageCandidate
import com.simpletavern.core.model.QuickMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID

/** Adds a message to the end of session [chatId] without asking for a reply (feature S24). */
@Composable
fun AppendMessagePage(core: SimpleTavernCore, chatId: String, busy: Boolean, onDone: () -> Unit, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var role by remember { mutableStateOf(ChatRole.user) }
    var text by remember { mutableStateOf("") }
    var full by remember { mutableStateOf(false) }
    var line by remember { mutableStateOf<String?>(null) }
    if (full) {
        FullEditor("这条消息", text, onDone = { text = it; full = false }, onClose = { full = false }, saveLabel = "写好了")
        return
    }
    LedgerPage("追加一条消息", "放到牌堆最后，不要回复", onClose) {
        line?.let { BasicText(it, style = Ledger.error, modifier = Modifier.padding(top = 6.dp)) }
        if (busy) LedgerNote("正在写回复，写完才能追加。")
        for ((r, words) in listOf(ChatRole.user to "你说的", ChatRole.assistant to "角色说的", ChatRole.system to "系统消息")) {
            LedgerRow(words, picked = role == r) { role = r }
        }
        LedgerField("内容", text, { text = it }, onExpand = { full = true })
        LedgerButtons {
            LedgerButton("放到最后", enabled = !busy && text.isNotBlank()) {
                scope.launch {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            val chat = core.getChat(chatId)
                            core.appendMessage(chatId, MessageCandidate(UUID.randomUUID().toString(), role, text,
                                characterId = chat.characterId.takeIf { role == ChatRole.assistant && !chat.isGroup }, createdAt = Instant.now().toString()))
                        }
                    }.onSuccess { onDone() }.onFailure { line = DataWords.readable(it) }
                }
            }
        }
    }
}

/**
 * Text kept ready to drop into a message (feature S38), such as a new character's details, which goes into the
 * history where it is sent rather than into the prompt where it would break the cache. With [onPick] a tap puts
 * one into the message being written; without it, a tap edits.
 */
@Composable
fun QuickMessagesPage(core: SimpleTavernCore, onPick: ((String) -> Unit)?, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var list by remember { mutableStateOf<List<QuickMessage>?>(null) }
    var editing by remember { mutableStateOf<QuickMessage?>(null) }
    var managing by remember { mutableStateOf(onPick == null) }
    var line by remember { mutableStateOf<String?>(null) }
    var reloads by remember { mutableIntStateOf(0) }
    LaunchedEffect(reloads) {
        list = runCatching { withContext(Dispatchers.IO) { core.listQuickMessages() } }.onFailure { line = DataWords.readable(it) }.getOrDefault(emptyList())
    }
    editing?.let { q ->
        QuickMessageEditor(core, q, onClose = { editing = null; reloads++ })
        return
    }
    LedgerPage("快捷消息", if (onPick != null && !managing) "点一条放进正在写的消息" else "点一条修改", onClose) {
        line?.let { BasicText(it, style = Ledger.error, modifier = Modifier.padding(top = 6.dp)) }
        LedgerNote("常用的一段话，比如新角色的资料。它作为普通消息发出去，不改提示词，不影响缓存。")
        val items = list
        if (items == null) LedgerNote("正在读…")
        else if (items.isEmpty()) LedgerNote("还没有快捷消息。")
        items?.forEach { q ->
            LedgerRow(q.name, q.content.trim().replace(Regex("\\s+"), " ").take(50)) {
                if (onPick != null && !managing) onPick(q.content) else editing = q
            }
        }
        LedgerButtons {
            LedgerButton("新建一条") {
                val at = Instant.now().toString()
                editing = QuickMessage(UUID.randomUUID().toString(), "", "", at, at)
            }
            if (onPick != null) LedgerButton(if (managing) "回去挑一条" else "改这些…") { managing = !managing }
        }
    }
}

@Composable
private fun QuickMessageEditor(core: SimpleTavernCore, start: QuickMessage, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(start.name) }
    var content by remember { mutableStateOf(start.content) }
    var full by remember { mutableStateOf(false) }
    var asking by remember { mutableStateOf(false) }
    var line by remember { mutableStateOf<String?>(null) }
    val dirty = name != start.name || content != start.content
    fun work(block: suspend () -> Unit) = scope.launch {
        runCatching { withContext(Dispatchers.IO) { block() } }.onSuccess { onClose() }.onFailure { line = DataWords.readable(it) }
    }
    fun save() = work { core.saveQuickMessage(start.copy(name = name.trim(), content = content, updatedAt = Instant.now().toString())) }
    if (full) {
        FullEditor(name.ifBlank { "快捷消息" }, content, onDone = { content = it; full = false }, onClose = { full = false }, saveLabel = "写好了")
        return
    }
    LedgerPage(name.ifBlank { "新的快捷消息" }, null, onClose, dirty = dirty, onSave = { save() }) {
        line?.let { BasicText(it, style = Ledger.error, modifier = Modifier.padding(top = 6.dp)) }
        LedgerField("名字", name, { name = it }, hint = "比如：新角色小林", singleLine = true)
        LedgerField("内容", content, { content = it }, onExpand = { full = true })
        LedgerButtons { LedgerButton("保存", enabled = name.isNotBlank() && content.isNotBlank()) { save() } }
        if (asking) LedgerConfirm("删掉「${start.name}」？", yes = "删掉", onYes = { work { core.deleteQuickMessage(start.id) } }, onNo = { asking = false })
        else if (start.name.isNotEmpty()) LedgerButtons { LedgerButton("删掉", danger = true) { asking = true } }
    }
}

/** Picks some of session [chatId]'s messages and writes just those out (feature I10). */
@Composable
fun MessageExportPage(core: SimpleTavernCore, chatId: String, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf("") }
    var character by remember { mutableStateOf("") }
    var messages by remember { mutableStateOf<List<FileMessage>?>(null) }
    var picked by remember { mutableStateOf(emptySet<Int>()) }
    var withReasoning by remember { mutableStateOf(false) }
    var format by remember { mutableStateOf<SessionFormat?>(null) }
    var line by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    LaunchedEffect(chatId) {
        runCatching {
            withContext(Dispatchers.IO) {
                val chat = core.getChat(chatId)
                title = chat.title
                character = runCatching { core.getCharacter(chat.characterId).name }.getOrDefault("角色")
                sessionMessages(core, chatId)
            }
        }.onSuccess { messages = it }.onFailure { line = DataWords.readable(it) to true; messages = emptyList() }
    }
    val write = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val f = format
        format = null
        val all = messages
        if (uri != null && f != null && all != null) scope.launch {
            runCatching {
                val chosen = all.filterIndexed { i, _ -> i in picked }
                val text = when (f) {
                    SessionFormat.MARKDOWN -> SessionExport.markdown(title, chosen, withReasoning)
                    SessionFormat.TXT -> SessionExport.txt(title, chosen)
                    SessionFormat.JSON -> SessionExport.json(title, character, chosen)
                    else -> SessionExport.jsonl(chosen)
                }
                withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray(Charsets.UTF_8)) } }
            }.onSuccess { line = "导出好了（${f.label}，${picked.size} 条）。" to false }.onFailure { line = DataWords.readable(it) to true }
        }
    }
    val all = messages
    LedgerPage("挑几条导出", "选了 ${picked.size} 条", onClose) {
        line?.let { (t, bad) -> BasicText(t, style = if (bad) Ledger.error else Ledger.note, modifier = Modifier.padding(top = 6.dp)) }
        if (all == null) { LedgerNote("正在读…"); return@LedgerPage }
        LedgerRow(if (withReasoning) "【Markdown 带思考内容】" else "Markdown 不带思考内容", "点一下切换") { withReasoning = !withReasoning }
        LedgerButtons {
            for (f in listOf(SessionFormat.MARKDOWN, SessionFormat.TXT, SessionFormat.JSON, SessionFormat.JSONL)) LedgerButton(f.label, enabled = picked.isNotEmpty()) {
                format = f
                write.launch("${title.ifBlank { "会话" }.replace(Regex("[\\\\/:*?\"<>|]"), "_")}-选段.${f.ext}")
            }
        }
        LedgerButtons {
            LedgerButton("全选") { picked = all.indices.toSet() }
            LedgerButton("全不选") { picked = emptySet() }
        }
        LedgerSection("消息")
        all.forEachIndexed { i, m ->
            val on = i in picked
            LedgerRow((if (on) "✓ " else "") + "${i + 1}. ${m.name}", m.content.trim().replace(Regex("\\s+"), " ").take(50).ifEmpty { "（只有思考）" }, picked = on) {
                picked = if (on) picked - i else picked + i
            }
        }
    }
}

/** Imports a SillyTavern character card, PNG or JSON (feature I05): picks the file, shows what is in it, adds it. */
@Composable
fun CharacterCardImportPage(core: SimpleTavernCore, onDone: (String) -> Unit, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf<CharacterCardImportDraft?>(null) }
    var busy by remember { mutableStateOf(false) }
    var line by remember { mutableStateOf<String?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        busy = true
        line = null
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { core.previewCharacterCardImport(uri) } }
                .onSuccess { draft = it }.onFailure { line = DataWords.readable(it) }
            busy = false
        }
    }
    LedgerPage("导入角色卡", "SillyTavern 的 PNG 或 JSON", onClose) {
        line?.let { BasicText(it, style = Ledger.error, modifier = Modifier.padding(top = 6.dp)) }
        LedgerButtons { LedgerButton(if (busy) "正在读…" else "选一个文件…", enabled = !busy) { pick.launch(arrayOf("image/png", "application/json", "*/*")) } }
        val d = draft ?: return@LedgerPage
        val p = d.preview
        LedgerSection(p.character.name.ifBlank { "（没有名字）" })
        p.character.description.trim().takeIf { it.isNotEmpty() }?.let { LedgerNote(it.take(300)) }
        LedgerRow("开场白 ${p.openingMessages.size} 条")
        p.worldBook?.let { LedgerRow("带一本世界书：${it.name}", "${it.entries.size} 条，导入后挂在这个角色上") }
        LedgerRow(if (p.hasEmbeddedAvatar) "带头像" else "没有头像")
        p.warnings.forEach { LedgerNote("注意：$it") }
        LedgerButtons {
            LedgerButton("导入", enabled = !busy) {
                busy = true
                scope.launch {
                    runCatching { withContext(Dispatchers.IO) { core.commitCharacterCardImport(d) } }
                        .onSuccess { onDone(it.character.id) }.onFailure { line = DataWords.readable(it) }
                    busy = false
                }
            }
        }
    }
}
