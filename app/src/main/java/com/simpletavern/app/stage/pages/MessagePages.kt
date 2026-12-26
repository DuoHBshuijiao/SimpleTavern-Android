package com.simpletavern.app.stage.pages

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import com.simpletavern.app.stage.ledger.LedgerField
import com.simpletavern.app.stage.ledger.LedgerNote
import com.simpletavern.app.stage.ledger.LedgerPage
import com.simpletavern.app.stage.ledger.LedgerRow
import com.simpletavern.app.stage.ledger.LedgerSection
import com.simpletavern.core.api.CharacterCardImportDraft
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.ChatRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Adds a message to the end of session [chatId] without asking for a reply (feature S24). */
@Composable
fun AppendMessagePage(core: SimpleTavernCore, chatId: String, busy: Boolean, onDone: () -> Unit, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var role by remember { mutableStateOf(ChatRole.user) }
    var speakers by remember(chatId) { mutableStateOf<List<Pair<String, String>>?>(null) }
    var chosen by remember(chatId) { mutableStateOf<String?>(null) }
    var saving by remember(chatId) { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    var full by remember { mutableStateOf(false) }
    var line by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(chatId) {
        try {
            val chat = core.getChat(chatId)
            speakers = if (chat.isGroup) {
                val characters = core.listCharacters().associateBy { it.id }
                chat.memberIds.map { it to (characters[it]?.name ?: "角色已移除") }
            } else emptyList()
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { line = DataWords.readable(e) }
    }
    if (full) {
        FullEditor("这条消息", text, onDone = { text = it; full = false }, onClose = { full = false }, saveLabel = "写好了")
        return
    }
    LedgerPage("追加一条消息", "添加到会话末尾，不请求模型回复", onClose) {
        line?.let { BasicText(it, style = Ledger.error, modifier = Modifier.padding(top = 6.dp)) }
        if (busy) LedgerNote("正在写回复，写完才能追加。")
        for ((r, words) in listOf(ChatRole.user to "你说的", ChatRole.assistant to "角色说的", ChatRole.system to "系统消息")) {
            LedgerRow(words, picked = role == r) { role = r }
        }
        if (role == ChatRole.assistant && !speakers.isNullOrEmpty()) {
            LedgerSection("选择发言成员")
            speakers.orEmpty().forEach { (id, name) ->
                LedgerRow(name, picked = chosen == id) { chosen = id }
            }
        }
        LedgerField("内容", text, { text = it }, onExpand = { full = true })
        LedgerButtons {
            val valid = speakers != null && (role != ChatRole.assistant || speakers.orEmpty().isEmpty() || chosen != null)
            LedgerButton("放到最后", enabled = valid && !busy && !saving && text.isNotBlank()) {
                if (saving) return@LedgerButton
                saving = true
                scope.launch(Dispatchers.Main.immediate) {
                    try {
                        core.appendManualMessage(chatId, role, text, chosen)
                        onDone()
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { line = DataWords.readable(e) }
                    finally { saving = false }
                }
            }
        }
    }
}

/** In a conversation a tap inserts the snippet, while a long press always opens the editor. */
@Composable
fun QuickMessagesPage(core: SimpleTavernCore, onPick: ((String) -> Unit)?, onClose: () -> Unit) {
    TextLibrary(core, injections = false, onPick = onPick, onClose = onClose)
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
                character = if (chat.isGroup) "群聊" else runCatching { core.getCharacter(chat.characterId).name }.getOrDefault("角色")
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
fun CharacterCardImportPage(core: SimpleTavernCore, onDone: (String) -> Unit, onClose: () -> Unit) =
    CharacterCardImportPage(core, onDone, onClose, onAvatarDone = { onClose() })

@Composable
fun CharacterCardImportPage(core: SimpleTavernCore, onDone: (String) -> Unit, onClose: () -> Unit,
                            onAvatarDone: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf<CharacterCardImportDraft?>(null) }
    var reading by remember { mutableStateOf(false) }
    var line by remember { mutableStateOf<String?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        reading = true
        draft = null
        line = null
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { core.previewCharacterCardImport(uri) } }
                .onSuccess { draft = it }.onFailure { line = DataWords.readable(it) }
            reading = false
        }
    }
    CharacterCardReview(core, draft, onDone, onClose, onAvatarDone, reading, line) {
        pick.launch(arrayOf("image/png", "application/json", "*/*"))
    }
}

@Composable
internal fun CharacterCardReview(core: SimpleTavernCore, draft: CharacterCardImportDraft?, onDone: (String) -> Unit,
                                 onClose: () -> Unit, onAvatarDone: (String) -> Unit, reading: Boolean = false,
                                 readError: String? = null, pick: () -> Unit) {
    val scope = rememberCoroutineScope()
    var saving by remember(draft) { mutableStateOf(false) }
    var avatarOnly by remember(draft) { mutableStateOf(false) }
    var error by remember(draft) { mutableStateOf<String?>(null) }
    if (draft != null && avatarOnly) {
        CharacterAvatarImportPage(core, draft, onAvatarDone, onBack = { avatarOnly = false })
        return
    }
    LedgerPage("导入角色卡", "SillyTavern 的 PNG 或 JSON", { if (!saving) onClose() }) {
        (readError ?: error)?.let { BasicText(it, style = Ledger.error, modifier = Modifier.padding(top = 6.dp)) }
        LedgerButtons { LedgerButton(if (reading) "正在读…" else "选一个文件…", enabled = !reading && !saving, onClick = pick) }
        val d = draft ?: return@LedgerPage
        val p = d.preview
        LedgerSection(p.character.name.ifBlank { "（没有名字）" })
        p.character.description.trim().takeIf { it.isNotEmpty() }?.let { LedgerNote(it.take(300)) }
        LedgerRow("开场白 ${p.openingMessages.size} 条")
        p.worldBook?.let { LedgerRow("带一本世界书：${it.name}", "${it.entries.size} 条，导入后挂在这个角色上") }
        LedgerRow(if (p.hasEmbeddedAvatar) "带头像" else "没有头像")
        p.warnings.forEach { LedgerNote("注意：$it") }
        LedgerButtons {
            LedgerButton(if (saving) "正在导入…" else "导入", enabled = !saving) {
                if (saving) return@LedgerButton
                saving = true
                scope.launch {
                    runCatching { withContext(Dispatchers.IO) { core.commitCharacterCardImport(d) } }
                        .onSuccess { onDone(it.character.id) }.onFailure { error = DataWords.readable(it) }
                    saving = false
                }
            }
            if (p.hasEmbeddedAvatar && p.sourceFormat == "png") {
                LedgerButton("只用头像", enabled = !saving) { if (!saving) avatarOnly = true }
            }
        }
    }
}
