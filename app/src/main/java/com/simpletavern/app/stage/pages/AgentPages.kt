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
import com.simpletavern.app.stage.ledger.Ledger
import com.simpletavern.app.stage.ledger.LedgerButton
import com.simpletavern.app.stage.ledger.LedgerButtons
import com.simpletavern.app.stage.ledger.LedgerConfirm
import com.simpletavern.app.stage.ledger.LedgerField
import com.simpletavern.app.stage.ledger.LedgerNote
import com.simpletavern.app.stage.ledger.LedgerPage
import com.simpletavern.app.stage.ledger.LedgerRow
import com.simpletavern.app.stage.ledger.LedgerSection
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.ApprovalRequest
import com.simpletavern.core.model.CharacterSettings
import com.simpletavern.core.model.ChatRole
import com.simpletavern.core.model.PromptInjection
import com.simpletavern.core.model.UserQuestionAnswer
import com.simpletavern.core.model.UserQuestionRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/** Words for prompt injections and tools, shared by the library, the character page and requests. */
object AgentWords {
    fun position(p: String) = when (p) {
        "before_system_prompt" -> "系统提示词之前"
        "after_system_prompt" -> "系统提示词之后"
        "top_of_chat" -> "对话最前面"
        "bottom_of_chat" -> "最新一条消息之前"
        else -> "倒数第几条消息之前"
    }

    fun where(p: PromptInjection) = if (p.position == "at_depth") "倒数第 ${p.injectDepth} 条之前" else position(p.position)

    fun role(r: ChatRole) = if (r == ChatRole.assistant) "以角色的口吻" else "以你的口吻"

    /** The character's own tool switches, in the order the page lists them. */
    val tools = listOf(
        "time_info" to ("时间" to "读设备当前的日期和时间"),
        "javascript_engine" to ("计算" to "运行一小段 JavaScript，算数、处理文字"),
        "ask_user" to ("问你" to "停下来向你提问，你答了再接着写"),
        "clipboard" to ("剪贴板" to "读剪贴板；写入要你同意"),
    )

    fun tool(name: String) = when (name) {
        "shell" -> "运行命令"
        "read_file" -> "读文件"
        "list_dir" -> "看目录"
        "create_file" -> "新建文件"
        "write_file" -> "写文件"
        "edit_file" -> "改文件"
        "delete_file" -> "删文件"
        "rename_file" -> "改文件名"
        "clipboard_tool" -> "用剪贴板"
        "calendar_create" -> "建日程"
        else -> name
    }
}

/**
 * The prompt-injection library (feature X15, RikkaHub's mode injection): snippets placed in every request at
 * a fixed position, for the characters that turn them on (on the character page).
 */
@Composable
fun PromptInjectionLibraryPage(core: SimpleTavernCore, onClose: () -> Unit) {
    var list by remember { mutableStateOf<List<PromptInjection>?>(null) }
    var editing by remember { mutableStateOf<PromptInjection?>(null) }
    var reloads by remember { mutableIntStateOf(0) }
    var line by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(reloads) {
        runCatching { withContext(Dispatchers.IO) { core.listPromptInjections() } }
            .onSuccess { list = it }.onFailure { line = DataWords.readable(it); list = emptyList() }
    }
    editing?.let { p ->
        PromptInjectionEditor(core, p, isNew = list?.none { it.id == p.id } != false, onClose = { editing = null; reloads++ })
        return
    }
    LedgerPage("提示词注入", list?.let { "${it.size} 段" }, onClose) {
        line?.let { BasicText(it, style = Ledger.error, modifier = Modifier.padding(top = 6.dp)) }
        LedgerNote("每段注入会放进请求里固定的位置，比如系统提示词前后、对话最前面、倒数第几条消息之前。在角色卡上选这个角色用哪几段，这个角色的每一局都跟着用。")
        val items = list
        if (items == null) { LedgerNote("正在读…"); return@LedgerPage }
        if (items.isEmpty()) LedgerNote("还没有注入。")
        items.forEach { p ->
            LedgerRow((if (p.enabled) "" else "（关）") + p.name.ifBlank { "未命名" },
                "${AgentWords.where(p)} · 优先级 ${p.priority} · ${p.content.replace(Regex("\\s+"), " ").take(30)}") { editing = p }
        }
        LedgerButtons {
            LedgerButton("新建一段") {
                val now = Instant.now().toString()
                editing = PromptInjection(UUID.randomUUID().toString().replace("-", ""), "", createdAt = now, updatedAt = now)
            }
        }
    }
}

@Composable
private fun PromptInjectionEditor(core: SimpleTavernCore, start: PromptInjection, isNew: Boolean, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var p by remember { mutableStateOf(start) }
    var saved by remember { mutableStateOf(if (isNew) null else start) }
    var depth by remember { mutableStateOf(start.injectDepth.toString()) }
    var priority by remember { mutableStateOf(start.priority.toString()) }
    var full by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var line by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    val draft = p.copy(injectDepth = depth.toIntOrNull() ?: p.injectDepth, priority = priority.toIntOrNull() ?: p.priority)
    fun save() = scope.launch {
        if (depth.toIntOrNull()?.takeIf { it in 1..1000 } == null) { line = "深度要填 1 到 1000 的数。" to true; return@launch }
        if (priority.toIntOrNull() == null) { line = "优先级要填一个整数。" to true; return@launch }
        val next = draft.copy(name = draft.name.trim(), updatedAt = Instant.now().toString())
        runCatching { withContext(Dispatchers.IO) { core.savePromptInjection(next) } }
            .onSuccess { p = next; saved = next; line = "存好了。" to false }.onFailure { line = DataWords.readable(it) to true }
    }
    if (full) {
        FullEditor("注入内容", p.content, onDone = { p = p.copy(content = it); full = false }, onClose = { full = false }, saveLabel = "写好了")
        return
    }
    LedgerPage(p.name.ifBlank { "新的注入" }, AgentWords.where(draft), onClose, dirty = draft != saved, onSave = { save() }) {
        line?.let { (t, bad) -> BasicText(t, style = if (bad) Ledger.error else Ledger.note, modifier = Modifier.padding(top = 6.dp)) }
        LedgerField("名字", p.name, { p = p.copy(name = it) }, singleLine = true, hint = "比如：文风、防抢话")
        LedgerRow(if (p.enabled) "开着" else "关着", "点一下切换；关着的不会放进请求") { p = p.copy(enabled = !p.enabled) }
        LedgerField("内容", p.content, { p = p.copy(content = it) }, hint = "放进请求的文字，可以用 {{char}}、{{user}}", onExpand = { full = true })

        LedgerSection("放在哪")
        PromptInjection.POSITIONS.forEach { pos -> LedgerRow(AgentWords.position(pos), picked = p.position == pos) { p = p.copy(position = pos) } }
        if (p.position == "at_depth") LedgerField("倒数第几条之前", depth, { depth = it.filter(Char::isDigit) }, singleLine = true)
        if (p.position !in setOf("before_system_prompt", "after_system_prompt")) {
            LedgerNote("放在对话里的注入是一条单独的消息：")
            listOf(ChatRole.user, ChatRole.assistant).forEach { r -> LedgerRow(AgentWords.role(r), picked = p.role == r) { p = p.copy(role = r) } }
        }
        LedgerField("优先级", priority, { priority = it.filter { c -> c.isDigit() || c == '-' } }, singleLine = true, hint = "同一位置里大的在前")

        LedgerButtons { LedgerButton("保存", enabled = draft != saved) { save() } }
        if (saved != null) {
            LedgerSection("删除")
            if (deleting) LedgerConfirm("删掉这段注入？选了它的角色就不再用它。", "删掉", onYes = {
                deleting = false
                scope.launch {
                    runCatching { withContext(Dispatchers.IO) { core.deletePromptInjection(p.id) } }
                        .onSuccess { onClose() }.onFailure { line = DataWords.readable(it) to true }
                }
            }, onNo = { deleting = false })
            else LedgerButtons { LedgerButton("删掉这段…", danger = true) { deleting = true } }
        }
    }
}

/**
 * The workspace a session mounts (feature X11): a sandbox folder whose files, and shell, the character's
 * workspace tools work in. Several sessions may share one.
 */
@Composable
fun WorkspacePage(core: SimpleTavernCore, chatId: String, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var mounted by remember { mutableStateOf<String?>(null) }
    var boxes by remember { mutableStateOf<List<Pair<String, String>>?>(null) }
    var naming by remember { mutableStateOf<String?>(null) }
    var line by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var reloads by remember { mutableIntStateOf(0) }
    LaunchedEffect(reloads) {
        runCatching { withContext(Dispatchers.IO) { core.getChat(chatId).sandboxId to core.listSandboxes().map { it.id to it.name } } }
            .onSuccess { (m, b) -> mounted = m; boxes = b }.onFailure { line = DataWords.readable(it) to true; boxes = emptyList() }
    }
    var user by remember { mutableStateOf<WorkspaceUser?>(null) }
    LaunchedEffect(reloads) {
        runCatching {
            withContext(Dispatchers.IO) {
                val chat = core.getChat(chatId)
                WorkspaceUser(chat.characterId, core.getCharacter(chat.characterId).name, core.getCharacterSettings(chat.characterId),
                    chat.isGroup, chat.overrides.assistant != null)
            }
        }.onSuccess { user = it }
    }
    fun act(done: String, block: suspend () -> Unit) = scope.launch {
        runCatching { withContext(Dispatchers.IO) { block() } }
            .onSuccess { line = done to false }
            .onFailure { e ->
                line = (if ("PRoot" in (e.message ?: "")) "这台设备上建不了工作区：它要 arm64 的 Linux 运行环境，模拟器和一部分设备没有。"
                    else DataWords.readable(e)) to true
            }
        reloads++
    }
    val list = boxes
    val current = list?.firstOrNull { it.first == mounted }
    LedgerPage("工作区", current?.second ?: "没挂工作区", onClose) {
        line?.let { (t, bad) -> BasicText(t, style = if (bad) Ledger.error else Ledger.note, modifier = Modifier.padding(top = 6.dp)) }
        LedgerNote("工作区是一个文件夹，挂上以后，角色就能在这里读写文件、运行命令（Linux 环境，只有 arm64 的手机上能用）。新建和改文件默认要你同意。")
        if (list == null) { LedgerNote("正在读…"); return@LedgerPage }
        LedgerSection("这一局")
        if (current == null) LedgerNote("没挂工作区。") else {
            LedgerRow(current.second, "正挂着")
            user?.let { u ->
                when {
                    u.assistantChat -> LedgerNote("这一局是助手会话，工具按助手自己的设置走，角色卡上的开关管不到。")
                    u.group -> LedgerNote("群聊里每个角色看自己角色卡上的「工作区」开关，开着的才能用。")
                    u.settings.workspaceTools -> LedgerNote("「${u.name}」的「工作区」工具开着，模型能用这个工作区。")
                    else -> {
                        BasicText("「${u.name}」角色卡上的「工作区」工具还关着，模型用不了这个工作区。", style = Ledger.error, modifier = Modifier.padding(top = 6.dp))
                        LedgerButtons { LedgerButton("替它打开") { act("开好了。") { core.saveCharacterSettings(u.id, u.settings.copy(workspaceTools = true)) } } }
                    }
                }
            }
            LedgerButtons { LedgerButton("卸下") { act("卸下了。") { core.setChatWorkspace(chatId, null) } } }
        }
        LedgerSection("挂一个")
        list.filter { it.first != mounted }.forEach { (id, name) -> LedgerRow(name, "点一下挂到这一局") { act("挂上了「$name」。") { core.setChatWorkspace(chatId, id) } } }
        val n = naming
        if (n == null) LedgerButtons { LedgerButton("新建工作区…") { naming = "" } }
        else {
            LedgerField("工作区的名字", n, { naming = it }, singleLine = true)
            LedgerButtons {
                LedgerButton("建好并挂上", enabled = n.isNotBlank()) {
                    naming = null
                    act("建好了，挂在这一局。") { core.setChatWorkspace(chatId, core.createSandbox(n.trim())) }
                }
                LedgerButton("算了") { naming = null }
            }
        }
    }
}

/**
 * A tool call waiting on the player (feature X14): a question the character asks (ask_user), answered by
 * picking options or writing; or a tool that needs consent, allowed or refused. [onLater] puts it away until
 * the next request.
 */
@Composable
fun ToolRequestPage(core: SimpleTavernCore, request: ApprovalRequest, onLater: () -> Unit) {
    val scope = rememberCoroutineScope()
    var question by remember(request.id) { mutableStateOf<UserQuestionRequest?>(null) }
    var picked by remember(request.id) { mutableStateOf<Map<String, List<String>>>(emptyMap()) }
    var written by remember(request.id) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var line by remember(request.id) { mutableStateOf<String?>(null) }
    var busy by remember(request.id) { mutableStateOf(false) }
    val asking = request.toolName == "ask_user"
    LaunchedEffect(request.id) {
        if (asking) runCatching { withContext(Dispatchers.IO) { core.getUserQuestion(request.id) } }
            .onSuccess { question = it }.onFailure { line = DataWords.readable(it) }
    }
    fun act(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { block() } }.onFailure { line = DataWords.readable(it) }
            busy = false
        }
    }
    LedgerPage(if (asking) "角色在问你" else "角色要${AgentWords.tool(request.toolName)}", if (asking) "答了它才接着写" else "允许了才会做", onLater) {
        line?.let { BasicText(it, style = Ledger.error, modifier = Modifier.padding(top = 6.dp)) }
        if (asking) {
            val q = question
            if (q == null) { LedgerNote("正在读问题…"); return@LedgerPage }
            q.questions.forEach { item ->
                LedgerSection(item.question)
                val mine = picked[item.id].orEmpty()
                item.options.forEach { option ->
                    LedgerRow(option, picked = option in mine) {
                        picked = picked + (item.id to when {
                            item.selectionType == "multi" -> if (option in mine) mine - option else mine + option
                            option in mine -> emptyList()
                            else -> listOf(option)
                        })
                        if (item.selectionType == "single") written = written - item.id
                    }
                }
                if (item.selectionType == "multi" && item.options.isNotEmpty()) LedgerNote("可以选几个，也可以再写几句。")
                LedgerField(if (item.options.isEmpty()) "你的回答" else "或者自己写", written[item.id].orEmpty(), { text ->
                    written = written + (item.id to text)
                    if (item.selectionType == "single" && text.isNotBlank()) picked = picked - item.id
                })
            }
            val answers = q.questions.associate { it.id to UserQuestionAnswer(picked[it.id].orEmpty(), written[it.id]?.takeIf { t -> t.isNotBlank() }) }
            val complete = answers.values.all { it.selectedOptions.isNotEmpty() || it.text != null }
            LedgerButtons {
                LedgerButton(if (busy) "正在交…" else "回答", enabled = complete && !busy) { act { core.submitUserAnswers(request.id, answers) } }
                LedgerButton("不回答", danger = true, enabled = !busy) { act { core.reject(request.id) } }
                LedgerButton("先收起") { onLater() }
            }
            if (!complete) LedgerNote("每个问题都要答。")
        } else {
            val args = runCatching { JSONObject(request.argumentsJson) }.getOrDefault(JSONObject())
            val shown = listOf("command" to "命令", "path" to "文件", "from" to "原名", "to" to "新名", "text" to "文字", "action" to "动作")
                .mapNotNull { (k, label) -> args.optString(k).takeIf { it.isNotEmpty() }?.let { label to it } }
            shown.forEach { (label, value) -> LedgerRow(value, label) }
            args.optString("content").takeIf { it.isNotEmpty() }?.let {
                LedgerSection("要写进去的内容")
                BasicText(it.take(20_000), style = Ledger.body, modifier = Modifier.padding(vertical = 6.dp))
            }
            if (shown.isEmpty() && !args.has("content")) BasicText(request.argumentsJson.take(4_000), style = Ledger.note)
            LedgerButtons {
                LedgerButton(if (busy) "正在…" else "允许", enabled = !busy) { act { core.approve(request.id) } }
                LedgerButton("拒绝", danger = true, enabled = !busy) { act { core.reject(request.id) } }
                LedgerButton("先收起") { onLater() }
            }
        }
    }
}

/** Who would use a workspace mounted on this session. */
private class WorkspaceUser(val id: String, val name: String, val settings: CharacterSettings, val group: Boolean, val assistantChat: Boolean)
