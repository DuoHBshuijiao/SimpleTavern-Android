package com.simpletavern.app.stage.pages

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.stage.session.AdvancedConnectionFields
import com.simpletavern.app.stage.session.ModelSettings
import com.simpletavern.app.stage.session.PromptCacheFields
import com.simpletavern.core.api.DefaultConnection
import com.simpletavern.core.api.DefaultConnectionEdit
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.StError
import kotlinx.coroutines.*

/** This value is short-lived. Never put a draft key into saved state, prefs or logs. */
private class ConnectionForm(val start: DefaultConnection) {
    var model by mutableStateOf(start.model)
    var protocol by mutableStateOf(start.protocol)
    var base by mutableStateOf(start.baseUrl)
    var key by mutableStateOf("")
    var replace by mutableStateOf(false)
    var remove by mutableStateOf(false)
    var anonymous by mutableStateOf(start.allowUnauthenticated)
    var alternatives by mutableStateOf(start.candidates.joinToString("\n"))
    var field by mutableStateOf(start.maxTokenField)
    var cache by mutableStateOf(start.promptCache.value)
    private val initialHeaders = start.headers.orEmpty().entries.joinToString("\n") { "${it.key}: ${it.value}" }
    var headers by mutableStateOf(initialHeaders)
    val moved get() = base.trim().trimEnd('/') != start.baseUrl.trimEnd('/') || protocol != start.protocol
    val dirty get() = model != start.model || protocol != start.protocol || base != start.baseUrl ||
        key.isNotEmpty() || remove || headers != initialHeaders || field != start.maxTokenField ||
        cache != start.promptCache.value || anonymous != start.allowUnauthenticated || alternatives != start.candidates.joinToString("\n")
    val showKey get() = !anonymous && !remove && (!start.hasCredential || replace || moved)
    fun edit(): DefaultConnectionEdit {
        if (model.isBlank()) throw StError.Validation("请填写默认模型")
        if (base.isBlank()) throw StError.Validation("请填写 API 基础地址")
        if (showKey && key.isBlank() && !(start.headers == null && !moved && !replace))
            throw StError.Validation(if (moved && start.hasCredential) "更改地址或协议后需要重新输入密钥" else "请填写 API 密钥，或选择无需密钥")
        return DefaultConnectionEdit(model, base, protocol, alternatives.lines(), when {
            remove || anonymous -> ""
            showKey && key.isNotBlank() -> key.trim()
            else -> null
        }, anonymous, if (start.headers == null) null else ModelSettings.parseHeaders(headers), field,
            promptCache = cache.takeIf { it != start.promptCache.value })
    }
}

@Composable
internal fun DefaultConnectionPage(core: SimpleTavernCore, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var reload by remember { mutableIntStateOf(0) }
    var form by remember { mutableStateOf<ConnectionForm?>(null) }
    var chooser by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf<Job?>(null) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var stale by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var more by remember { mutableStateOf(false) }
    val scroll = rememberScrollState()
    fun clearResult() {
        testing?.cancel()
        testing = null
        feedback = null
        failure = null
    }
    fun update(block: () -> Unit) {
        if (!saving) { clearResult(); block() }
    }
    fun problem(error: Exception) {
        if (error is CancellationException) throw error
        if (error is StError.Conflict) stale = true
        failure = when (error) {
            is StError.Conflict -> "默认连接已变化，请重新读取。"
            is StError.Unsupported -> "这个服务需要专用预设或其他协议。"
            is StError.Validation -> error.message.takeIf { (it.firstOrNull()?.code ?: 0) in 0x3400..0x9fff }
                ?: "请检查地址、协议、密钥和请求头。"
            else -> "无法完成操作，请检查连接设置后重试。"
        }
    }
    LaunchedEffect(core, reload) {
        clearResult()
        form = null
        stale = false
        discard = false
        confirm = false
        try {
            form = ConnectionForm(core.defaultConnection())
            scroll.scrollTo(0)
        } catch (error: Exception) { problem(error) }
    }
    val f = form
    fun save(delete: Boolean = false) {
        if (saving || f == null || testing != null) return
        focus.clearFocus()
        clearResult()
        saving = true
        scope.launch {
            try {
                if (delete) core.removeDefaultConnection(f.start)
                else core.saveDefaultConnection(f.start, f.edit())
                onClose()
            } catch (e: Exception) { problem(e) }
            finally { saving = false }
        }
    }
    fun test() {
        if (saving || f == null || testing != null) return
        focus.clearFocus()
        clearResult()
        testing = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = core.testDefaultConnection(f.start, f.edit())
                ensureActive()
                if (result.success) feedback = "已连接 · ${result.latencyMs} 毫秒" + if (f.dirty) " · 尚未保存" else ""
                else failure = result.message?.replace("预设", "连接") ?: "连接失败，请检查配置"
            } catch (e: Exception) { problem(e) }
            finally { if (testing == coroutineContext.job) testing = null }
        }
        testing?.start()
    }
    val changed = f?.dirty == true
    val status = when {
        saving -> "正在保存…"
        testing != null -> "正在测试…"
        changed -> "尚未保存"
        f?.start?.usable == true -> "未选择预设时使用"
        f?.start?.configured == true -> "需要配置密钥"
        else -> "本机对话和助手"
    }
    LedgerPage("默认连接", status, { if (!saving) { clearResult(); onClose() } },
        dirty = changed && !saving, onSave = { if (testing != null) clearResult(); save() }, scrollContent = false) {
        failure?.let { BasicText(it, style = Ledger.error, maxLines = 3, overflow = TextOverflow.Ellipsis) }
        if (f == null) {
            if (failure == null) LedgerNote("正在读取…") else LedgerButton("重新读取") { reload++ }
            return@LedgerPage
        }
        if (stale) {
            if (discard) LedgerConfirm("重新读取会放弃当前编辑。", "放弃并读取", onYes = { reload++ }, onNo = { discard = false })
            else LedgerButton("重新读取") { discard = true }
        }
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll).padding(bottom = 36.dp)) {
            if (!f.start.readOnly) {
                LedgerField("默认模型", f.model, { update { f.model = it } }, "服务商提供的模型 ID", singleLine = true)
                LedgerField("API 基础地址", f.base, { update { f.base = it } }, "https://…/v1", singleLine = true)
                LedgerRow("协议", ModelSettings.PROTOCOLS.firstOrNull { it.first == f.protocol }?.second ?: "自动识别") {
                    if (!saving) { focus.clearFocus(); chooser = true }
                }
                if (f.base.trim().startsWith("http://", ignoreCase = true))
                    LedgerNote("HTTP 不加密传输。仅在可信的本地环境中使用。")
                if (f.showKey) {
                    LedgerField("API 密钥", f.key, { update { f.key = it } },
                        if (f.start.hasCredential) "输入新的密钥" else "保存在本机加密存储", singleLine = true, password = true)
                    if (f.start.hasCredential && f.moved) LedgerNote("地址或协议已变更，原密钥不会自动用于新连接。")
                } else if (f.start.hasCredential && !f.remove && !f.anonymous) {
                    LedgerRow("API 密钥", "已保存 · 点此替换") { update { f.replace = true } }
                }
                LedgerButtons {
                    if (f.start.hasCredential && (f.replace || f.remove || f.anonymous)) {
                        LedgerButton("保留原密钥", enabled = !f.moved) {
                            update { f.replace = false; f.remove = false; f.anonymous = false; f.key = "" }
                        }
                    }
                    if (f.start.hasCredential && !f.remove && !f.anonymous) LedgerButton("移除密钥", danger = true) {
                        update { f.remove = true; f.replace = false; f.key = "" }
                    }
                    if (!f.start.hasCredential || f.remove || f.anonymous) LedgerButton("无需密钥", selected = f.anonymous) {
                        update { f.anonymous = !f.anonymous; f.key = "" }
                    }
                }
                if (f.anonymous) LedgerNote("仅适用于允许匿名请求的服务。")
                else if (f.remove) LedgerNote("保存后将解除密钥关联，补充密钥后才能继续生成。")
                Spacer(Modifier.height(10.dp))
                LedgerButtons {
                    if (testing != null) LedgerButton("停止测试") { clearResult() }
                    else LedgerButton("测试连接", enabled = !saving && (!f.remove || f.anonymous), selected = true) { test() }
                    feedback?.let { LedgerNote(it) }
                }
                LedgerNote("测试只发送一条短请求，可能产生费用。不会附带聊天记录，也不会自动保存。")
                if (f.protocol in setOf("openai_compatible_chat", "auto") &&
                    com.simpletavern.core.llm.isDeepSeekChatEndpoint(f.base)) {
                    LedgerNote("DeepSeek 对话携带工具时，会一并回传历史思考内容。")
                }
                LedgerRow("候选模型", if (more) "收起" else "在会话中快速切换") { focus.clearFocus(); more = !more }
                AnimatedVisibility(more, enter = expandVertically(tween(160)) + fadeIn(tween(130)),
                    exit = shrinkVertically(tween(130)) + fadeOut(tween(95))) {
                    LedgerField("每行一个模型 ID", f.alternatives, { update { f.alternatives = it } }, "不必重复填写默认模型")
                }
                AdvancedConnectionFields(f.protocol, f.headers, { update { f.headers = it } }, f.field,
                    { update { f.field = it } }, editable = f.start.headers != null)
                PromptCacheFields(f.start.promptCache, f.cache, f.protocol, f.base, f.model.trim(),
                    f.start.promptCache.providerId.takeUnless { f.moved }) { update { f.cache = it } }
            } else LedgerNote("此连接含专用配置，已保留。请通过对应预设管理，或移除后重新配置。")
            if (f.start.configured || f.start.readOnly) {
                Spacer(Modifier.height(14.dp))
                if (!confirm) LedgerButton("移除默认连接", danger = true) { focus.clearFocus(); confirm = true }
                else LedgerConfirm("没有单独指定预设的会话和助手将失去默认连接。保留已有预设、消息和情景记忆。",
                    "确认移除", onYes = { clearResult(); save(delete = true) }, onNo = { confirm = false })
            }
        }
    }
    if (chooser && f != null) {
        OptionMenu("连接协议", items = (ModelSettings.PROTOCOLS.map { it.first to it.second } + ("auto" to "自动识别")).map { (id, label) ->
            MenuItem(label, if (id == f.protocol) "已选择" else null) {
                update {
                    f.protocol = id
                    if (id !in listOf("openai_compatible_chat", "auto")) f.field = ""
                }
                chooser = false
            }
        }) { chooser = false }
    }
}
