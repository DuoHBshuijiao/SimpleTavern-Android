package com.simpletavern.app.stage.pages

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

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
        "shell", "bash", "run_terminal" -> "运行命令"
        "read_file", "workspace_read_file" -> "读取文件"
        "list_dir", "workspace_list_files" -> "查看目录"
        "write_file", "workspace_write_file" -> "写入文件"
        "create_file", "workspace_create_file" -> "创建文件"
        "rename_file" -> "重命名文件"
        "edit_file", "apply_patch" -> "编辑文件"
        "delete_file", "workspace_delete_file" -> "删除文件"
        "get_time_info", "core_get_time" -> "查询时间"
        "eval_javascript" -> "运行 JavaScript"
        "clipboard_tool" -> "使用剪贴板"
        "calendar_create" -> "创建日程"
        "calendar_query" -> "查询日程"
        "web_search", "deepseek_web_search" -> "搜索网页"
        "deepseek_web_fetch" -> "读取网页"
        "ask_user" -> "询问用户"
        "worldbook_list" -> "列出世界书"
        "worldbook_get" -> "读取世界书"
        "worldbook_entry_add" -> "新增世界书条目"
        "worldbook_entry_update" -> "编辑世界书条目"
        "worldbook_entry_delete" -> "删除世界书条目"
        "chat_read_conversation" -> "读取聊天记录"
        "chat_read_long_term_memory" -> "读取长期记忆"
        "chat_append_long_term_memory" -> "追加长期记忆"
        "chat_overwrite_long_term_memory" -> "覆盖长期记忆"
        "chat_list_participants" -> "查询会话成员"
        "chat_read_character_card" -> "读取角色卡"
        "kg_query" -> "查询知识图谱"
        else -> name
    }
}

/** Global injections are enabled per character. */
@Composable
fun PromptInjectionLibraryPage(core: SimpleTavernCore, onClose: () -> Unit) {
    TextLibrary(core, injections = true, onPick = null, onClose = onClose)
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
        LedgerSection("当前会话")
        if (current == null) LedgerNote("没挂工作区。") else {
            LedgerRow(current.second, "正挂着")
            user?.let { u ->
                when {
                    u.assistantChat -> LedgerNote("当前会话是助手会话，工具按助手自己的设置走，角色卡上的开关管不到。")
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
        list.filter { it.first != mounted }.forEach { (id, name) -> LedgerRow(name, "点一下挂到当前会话") { act("挂上了「$name」。") { core.setChatWorkspace(chatId, id) } } }
        val n = naming
        if (n == null) LedgerButtons { LedgerButton("新建工作区…") { naming = "" } }
        else {
            LedgerField("工作区的名字", n, { naming = it }, singleLine = true)
            LedgerButtons {
                LedgerButton("建好并挂上", enabled = n.isNotBlank()) {
                    naming = null
                    act("建好了，挂在当前会话。") { core.setChatWorkspace(chatId, core.createSandbox(n.trim())) }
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
    if (request.toolName == "ask_user") {
        key(request) { QuestionPage(core, request, onLater) }
        return
    }
    val scope = rememberCoroutineScope()
    var line by remember(request.id) { mutableStateOf<String?>(null) }
    var busy by remember(request.id) { mutableStateOf(false) }
    fun act(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { block() } }.onFailure { line = DataWords.readable(it) }
            busy = false
        }
    }
    LedgerPage("角色要${AgentWords.tool(request.toolName)}", "允许了才会做", onLater) {
        line?.let { BasicText(it, style = Ledger.error, modifier = Modifier.padding(top = 6.dp)) }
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

/** Who would use a workspace mounted on this session. */
private class WorkspaceUser(val id: String, val name: String, val settings: CharacterSettings, val group: Boolean, val assistantChat: Boolean)
