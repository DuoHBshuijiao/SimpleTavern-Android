package com.simpletavern.app.stage.pages

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.core.api.*
import com.simpletavern.core.model.*
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*

private val searchServices = linkedMapOf("tavily" to "Tavily", "bocha" to "博查", "brave" to "Brave")
private val searchDepths = linkedMapOf("" to "默认", "basic" to "基础", "advanced" to "深入", "fast" to "快速", "ultra-fast" to "极速")

/** Ephemeral drafts. No stored secret is loaded, revealed or placed in saved instance state. */
private class SearchForm(val start: SearchSettingsSnapshot) {
    var provider by mutableStateOf(start.provider)
    var geminiSearch by mutableStateOf(start.geminiSearch)
    val options = mutableStateMapOf<String, SearchProviderOptions>().apply { putAll(start.options) }
    val keys = mutableStateMapOf<String, String>()
    val replacing = mutableStateMapOf<String, Boolean>()
    val removing = mutableStateMapOf<String, Boolean>()
    val dirty get() = provider != start.provider || geminiSearch != start.geminiSearch || options.toMap() != start.options ||
        keys.values.any { it.isNotEmpty() } || removing.values.any { it }
    fun moved(id: String) = start.options.getValue(id).origin != options.getValue(id).origin
    fun resetKey(id: String) { keys.remove(id); replacing.remove(id); removing.remove(id) }
    fun edit(): SearchSettingsEdit {
        val values = mutableMapOf<String, String>()
        for ((id, label) in searchServices) {
            val key = keys[id].orEmpty().trim()
            val limit = options.getValue(id).limit
            val range = when (id) { "tavily" -> 0..20; "bocha" -> 1..50; else -> 1..20 }
            if (limit.isNotEmpty() && (limit.toIntOrNull()?.let { it in range } != true || !limit.all(Char::isDigit)))
                throw StError.Validation("$label 的结果上限应为 ${range.first} 到 ${range.last} 之间的整数。")
            when {
                removing[id] == true -> values[id] = ""
                key.isNotEmpty() -> values[id] = key
                !keys[id].isNullOrEmpty() -> throw StError.Validation("请检查 $label 的密钥格式。")
                moved(id) && start.configured[id] == true -> throw StError.Validation("更换博查地址后，请重新填写密钥或移除原密钥。")
            }
        }
        return SearchSettingsEdit(provider, options.toMap(), values, geminiSearch)
    }
}

@Composable
internal fun WebSearchSettingsPage(core: SimpleTavernCore, assistantId: String?, onClose: () -> Unit) {
    WebSearchEditor(core, assistantId, onClose) { core.querySearchAccount(it, assistantId) }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun WebSearchEditor(core: SimpleTavernCore, assistantId: String?, onClose: () -> Unit,
    query: suspend (SearchSettingsSnapshot) -> WebSearchAccountStatus) = key(core, assistantId) {
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()
    var revealAt by remember { mutableIntStateOf(0) }
    var form by remember { mutableStateOf<SearchForm?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var conflict by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(true) }
    var problem by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var account by remember { mutableStateOf<WebSearchAccountStatus?>(null) }
    var fetching by remember { mutableStateOf<Job?>(null) }
    var confirmRemove by remember { mutableStateOf(false) }
    fun clear() {
        fetching?.cancel()
        fetching = null
        account = null
        confirmRemove = false
        message = null
        if (!conflict) problem = null
    }
    fun update(block: () -> Unit) { if (!busy) { clear(); block() } }
    fun failed(error: Exception, fallback: String) {
        if (error is CancellationException) throw error
        conflict = error is StError.Conflict
        problem = when (error) {
            is StError.Conflict -> "设置或密钥已在别处更改，请重新读取。"
            is StError.NotFound -> "找不到当前助手，请返回后重试。"
            is StError.Validation -> error.message.takeIf { (it.firstOrNull()?.code ?: 0) in 0x3400..0x9fff } ?: fallback
            else -> fallback
        }
    }
    LaunchedEffect(reload) {
        busy = true
        conflict = false
        discard = false
        clear()
        try { form = SearchForm(core.loadSearchSettings(assistantId)) }
        catch (e: Exception) { failed(e, "读取失败，请检查来源设置后重试。") }
        finally { busy = false }
    }
    val f = form
    val dirty = f?.dirty == true
    fun save() {
        // The header can outlive the loading composition and later saves. Always read the live draft.
        val draft = form ?: return
        if (busy || !draft.dirty) return
        focus.clearFocus()
        if (conflict) { discard = true; return }
        clear()
        busy = true
        scope.launch {
            try {
                val next = core.saveSearchSettings(draft.start, draft.edit(), assistantId)
                form = SearchForm(next)
                message = if (next.cleanupPending) "设置已保存。旧密钥已解除关联，本机清理未完成。" else "搜索设置已保存"
            } catch (e: Exception) { failed(e, "无法保存，请检查密钥和搜索参数。") }
            finally { busy = false }
        }
    }
    fun refresh() {
        val draft = form ?: return
        if (busy || draft.dirty || conflict || fetching != null) return
        focus.clearFocus()
        clear()
        val provider = draft.provider
        val requestedAt = scroll.value
        fetching = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = query(draft.start)
                ensureActive()
                if (draft === form && provider == result.provider && provider == draft.provider && !draft.dirty) {
                    revealAt = requestedAt
                    account = result
                }
            } catch (e: Exception) {
                ensureActive()
                failed(e, "本次查询未完成，请检查连接和密钥后重试。")
            } finally { if (fetching == coroutineContext.job) fetching = null }
        }
        fetching?.start()
    }
    val title = if (assistantId == null) "全局搜索服务" else "当前助手的搜索服务"
    LedgerPage("搜索服务", when {
        busy -> "处理中…"
        dirty -> "尚未保存"
        else -> title
    }, onClose = { if (!busy) { clear(); onClose() } }, dirty = dirty && !busy, onSave = { save() }, scrollContent = false) {
        problem?.let { BasicText(it, style = Ledger.error) }
        message?.let { LedgerNote(it) }
        if (f == null || conflict) {
            if (!busy) {
                if (discard) LedgerConfirm("重新读取会放弃尚未保存的设置和新密钥。", "放弃并读取",
                    onYes = { reload++ }, onNo = { discard = false })
                else LedgerButton("重新读取") { if (dirty) discard = true else reload++ }
            }
            if (f == null) return@LedgerPage
        }
        val id = f.provider
        val options = f.options.getValue(id)
        val configured = f.start.configured[id] == true
        val removing = f.removing[id] == true
        val moved = f.moved(id)
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll).padding(bottom = 32.dp)) {
            LedgerSection("Gemini 首选来源")
            LedgerButtons {
                for ((value, label) in listOf("native" to "Google 搜索", "independent" to "第三方")) {
                    val active = value == f.geminiSearch
                    Box(Modifier.semantics { selected = active }) {
                        LedgerButton(label, selected = active, enabled = !busy) {
                            if (!active) update { focus.clearFocus(); f.geminiSearch = value }
                        }
                    }
                }
            }
            LedgerNote(if (f.geminiSearch == "native") "联网搜索默认关闭。启用后按预设选择，预设未指定时使用 Google 搜索。"
                else "联网搜索默认关闭。启用后优先使用 ${searchServices.getValue(id)}，也可在会话中另选来源。")
            LedgerSection("第三方搜索服务")
            LedgerButtons {
                for ((key, name) in searchServices) Box(Modifier.semantics { selected = key == id }) {
                    LedgerButton(name, selected = key == id, enabled = !busy) {
                        if (key != id) update { focus.clearFocus(); f.provider = key }
                    }
                }
            }
            LedgerNote(if (assistantId == null) "用于选择第三方搜索的会话。切换服务不会清除其他服务的设置。"
                else "只影响当前助手，密钥与全局设置分开保存。")
            if (id == "bocha") {
                SearchLabel("API 根地址")
                LedgerButtons {
                    for (host in listOf("api.bocha.cn", "api.bochaai.com")) {
                        val url = "https://$host"
                        LedgerButton(host, selected = url == options.origin) {
                            if (url != options.origin) update {
                                focus.clearFocus()
                                f.resetKey(id)
                                f.options[id] = options.copy(origin = url)
                            }
                        }
                    }
                }
                if (moved && configured && !removing) LedgerNote("地址已更改，请重新填写密钥。原密钥不会自动发送到新地址。")
            }
            val label = when (id) { "brave" -> "Brave Subscription Token"; "bocha" -> "博查 API Key"; else -> "Tavily API Key" }
            if (removing) {
                LedgerNote("保存后将解除此服务的密钥关联。")
                LedgerButton("撤销移除") { update { f.resetKey(id) } }
            } else {
                if (configured && !moved && f.replacing[id] != true) {
                    LedgerRow(label, "已保存 · 点此替换") { update { f.replacing[id] = true } }
                } else key(id) {
                    SearchField(label, f.keys[id].orEmpty(), if (configured) "输入新密钥" else "仅在本机加密保存", secret = true) {
                        update { f.keys[id] = it }
                    }
                }
                if (configured) {
                    if (confirmRemove) LedgerConfirm("保存后本配置将不再使用该密钥。已共享的密钥保留在原处。", "确认移除",
                        onYes = { update { f.resetKey(id); f.removing[id] = true } }, onNo = { confirmRemove = false })
                    else LedgerButtons {
                        if (f.replacing[id] == true && !moved) LedgerButton("保留原密钥") { update { f.resetKey(id) } }
                        LedgerButton("移除密钥", danger = true) { update { focus.clearFocus(); confirmRemove = true } }
                    }
                }
            }
            val range = when (id) { "tavily" -> "0–20"; "bocha" -> "1–50"; else -> "1–20" }
            key(id) {
                SearchField("结果上限（$range）", options.limit, "服务默认") { update { f.options[id] = options.copy(limit = it) } }
            }
            if (id == "tavily") {
                SearchLabel("搜索深度")
                LedgerButtons {
                    val depths = if (f.start.options.getValue(id).depth == "original") searchDepths + ("original" to "来源值") else searchDepths
                    for ((depth, text) in depths) LedgerButton(text, selected = depth == options.depth) {
                        update { focus.clearFocus(); f.options[id] = options.copy(depth = depth) }
                    }
                }
                if (options.depth == "advanced") LedgerNote("深入搜索可能消耗更多额度。")
            }
            LedgerSection("用量与余额")
            when {
                id == "brave" -> LedgerNote("Brave 未提供可用的额度查询接口，请前往服务商控制台查看。保存搜索结果前请确认使用授权。")
                dirty -> LedgerNote("请先保存更改，再查询当前服务的额度。")
                !configured -> LedgerNote("保存密钥后可查询额度。")
                else -> {
                    if (fetching != null) LedgerButton("停止查询") { clear() }
                    else LedgerButton(if (account == null) "查询额度" else "刷新额度", enabled = !busy && !conflict) { refresh() }
                    val result = account?.takeIf { it.provider == id }
                    val reveal = remember { BringIntoViewRequester() }
                    Column(Modifier.bringIntoViewRequester(reveal).padding(bottom = 8.dp)) {
                        if (result != null) SearchQuota(result)
                        LedgerNote("查询只联系 ${searchServices[id]}，不会发送会话内容或执行搜索。")
                    }
                    LaunchedEffect(result) {
                        if (result == null) return@LaunchedEffect
                        // Let the new rows measure. Leave a reader who has scrolled away in place.
                        withFrameNanos { }
                        if (scroll.value == revealAt && !scroll.isScrollInProgress) reveal.bringIntoView()
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchLabel(text: String) {
    BasicText(text, style = Ledger.label, modifier = Modifier.padding(top = 10.dp, bottom = 6.dp))
}

@Composable
private fun SearchField(label: String, value: String, hint: String, secret: Boolean = false, onChange: (String) -> Unit) {
    SearchLabel(label)
    BasicTextField(value, onValueChange = onChange, singleLine = true, textStyle = Ledger.body,
        keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else KeyboardType.Number),
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        cursorBrush = SolidColor(Ledger.accent), modifier = Modifier.fillMaxWidth()
            .background(Ledger.field, RoundedCornerShape(10.dp)).heightIn(min = 48.dp).padding(12.dp)
            .semantics { contentDescription = label },
        decorationBox = { input -> Box {
            if (value.isEmpty()) BasicText(hint, style = Ledger.body.copy(color = Ledger.muted))
            input()
        } })
}

@Composable
private fun SearchQuota(status: WebSearchAccountStatus) {
    val usage = status.usage
    if (status.state != WebSearchAccountState.AVAILABLE || usage == null) {
        BasicText(when (status.httpStatus) {
            401, 403 -> "服务商拒绝访问，请核对密钥和账户权限。"
            429 -> "查询过于频繁，请稍后重试。"
            else -> "暂时无法读取额度，请稍后重试。"
        }, style = Ledger.error)
        return
    }
    fun number(field: String): BigDecimal? = usage.values[field]?.takeIf { it.length <= 128 }?.toBigDecimalOrNull()
        ?.takeIf { it.scale() in -64..64 }
    if (status.provider == "bocha") {
        LedgerRow("账户余额", number("remaining")?.toPlainString() ?: "未知")
        LedgerNote("余额由博查返回，接口未注明币种。")
    } else {
        QuotaMeter("当前密钥", number("key.usage"), number("key.limit"))
        QuotaMeter("套餐内用量", number("account.plan_usage"), number("account.plan_limit"))
        QuotaMeter("按量付费用量", number("account.paygo_usage"), number("account.paygo_limit"))
        val actions = listOf("search" to "搜索", "extract" to "提取", "crawl" to "抓取", "map" to "映射", "research" to "研究")
        for ((owner, title) in listOf("key" to "当前密钥明细", "account" to "账户明细")) {
            val details = actions.mapNotNull { (name, label) ->
                number("$owner.${name}_usage")?.let { "$label ${it.toPlainString()}" }
            }
            if (details.isNotEmpty()) LedgerNote("$title · ${details.joinToString(" · ")}")
        }
    }
    val time = status.checkedAt?.let { runCatching { OffsetDateTime.parse(it).atZoneSameInstant(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("MM-dd HH:mm")) }.getOrNull() }
    if (time != null) LedgerNote("查询时间 · $time")
}

@Composable
private fun QuotaMeter(label: String, used: BigDecimal?, limit: BigDecimal?) {
    if (used == null && limit == null) return
    SearchLabel(label)
    val suffix = if (used != null && limit != null) " · 剩余 ${(limit - used).max(BigDecimal.ZERO).toPlainString()}" else ""
    BasicText("${used?.toPlainString() ?: "未知"} / ${limit?.toPlainString() ?: "未知"}$suffix", style = Ledger.body)
    if (used == null || limit == null || limit.signum() <= 0) return
    val ratio = used.divide(limit, 4, RoundingMode.HALF_UP).toFloat().coerceIn(0f, 1f)
    val value by animateFloatAsState(ratio, tween(200), label = "当前用量")
    val color by animateColorAsState(if (ratio >= .9f) Ledger.red else Ledger.accent, tween(150), label = "额度提醒")
    Box(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 4.dp).height(7.dp).clip(RoundedCornerShape(5.dp))
        .background(Ledger.field).semantics { progressBarRangeInfo = ProgressBarRangeInfo(ratio, 0f..1f) }) {
        Box(Modifier.fillMaxWidth(value).fillMaxHeight().background(color))
    }
}
