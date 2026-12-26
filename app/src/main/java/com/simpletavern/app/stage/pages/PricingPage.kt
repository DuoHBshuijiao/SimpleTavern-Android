package com.simpletavern.app.stage.pages

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.stage.session.ModelSettings
import com.simpletavern.app.ui.Glyph
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import kotlinx.coroutines.*

internal data class PriceConnection(val title: String, val id: String, val model: String? = null)

private suspend fun <T> optionalSource(read: suspend () -> T): T? = try {
    read()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

// Only pass public identifiers to the screen. The same endpoint can appear under several
// saved presets, while billing uses the resolved credential ID rather than the preset label.
private suspend fun connections(core: SimpleTavernCore, chatId: String?) = withContext(Dispatchers.IO) {
    val active = chatId?.let { optionalSource { core.previewProvider(it) } }
    val default = optionalSource { core.defaultConnection() }
    val presets = optionalSource { ModelSettings.presets(core) }.orEmpty()
    val recent = optionalSource { core.usageEventsPage(UsageFilter(chatId = chatId, kind = "llm"), limit = 50) }
    buildList {
        if (active != null) add(PriceConnection("当前会话", active.credentialId, active.model))
        if (default != null && default.credentialId.isNotBlank())
            add(PriceConnection("默认连接", default.credentialId, default.model.takeIf { it.isNotBlank() }))
        presets.forEach { add(PriceConnection("预设 · ${it.name}", it.credentialId, it.models.firstOrNull())) }
        recent?.items?.forEach { event ->
            val id = event.provider?.takeUnless { it.isBlank() || it == "<redacted>" } ?: return@forEach
            val model = (event.context?.requestedModel ?: event.model)?.takeUnless { it.isBlank() || it == "<redacted>" }
            add(PriceConnection("近期用量", id, model))
        }
    }.distinct()
}

@Stable
internal class PriceBook(val core: SimpleTavernCore, private val scope: CoroutineScope) {
    var snapshot by mutableStateOf<PricingSnapshot?>(null)
        private set
    var connections by mutableStateOf(emptyList<PriceConnection>())
    var busy by mutableStateOf(false)
        private set
    var problem by mutableStateOf<String?>(null)
    var conflict by mutableStateOf(false)
        private set

    fun load(loaded: (PricingSnapshot) -> Unit = {}) = submit({ core.getPricingRules() }, loaded)

    fun submit(work: suspend () -> PricingSnapshot, complete: (PricingSnapshot) -> Unit) {
        if (busy) return
        problem = null
        busy = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { work() }
                snapshot = result
                conflict = false
                complete(result)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is StError.Conflict) conflict = true
                problem = priceProblem(e)
            } finally {
                busy = false
            }
        }
    }
}

private sealed interface PricingScreen {
    data class Edit(val price: PricingRule, val new: Boolean) : PricingScreen
    data class Trial(val price: PricingRule?) : PricingScreen
    data object Catalog : PricingScreen
}

@Composable
internal fun PricingPage(core: SimpleTavernCore, chatId: String?, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val book = remember(core, chatId) { PriceBook(core, scope) }
    var screen by remember { mutableStateOf<PricingScreen?>(null) }
    var query by remember { mutableStateOf("") }
    var expanded by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val scroll = rememberLazyListState()
    LaunchedEffect(book) {
        book.load()
        book.connections = connections(core, chatId)
    }
    fun open(next: PricingScreen) {
        book.problem = null
        message = null
        screen = next
    }
    fun closePane() {
        if (book.busy && book.snapshot == null) return
        if (!book.conflict) book.problem = null
        screen = null
    }
    fun saved(rule: PricingRule) {
        closePane()
        expanded = rule.id
        query = ""
        message = "已保存 · ${rule.title}"
        val snapshot = book.snapshot ?: return
        val index = (snapshot.customPrices + snapshot.catalogPrices).indexOfFirst { it.id == rule.id }
        if (index >= 0) scroll.requestScrollToItem(if (index == 0) 0 else index + 1)
    }
    when (val current = screen) {
        is PricingScreen.Edit -> {
            PriceEditor(book, current.price, current.new, { closePane() }, { saved(it) })
            return
        }
        is PricingScreen.Trial -> {
            PriceCalculator(book, current.price) { closePane() }
            return
        }
        PricingScreen.Catalog -> {
            PriceCatalog(book, { closePane() }, { saved(it) })
            return
        }
        null -> Unit
    }

    val snapshot = book.snapshot
    val users = remember(snapshot) { snapshot?.customPrices.orEmpty() }
    val catalog = remember(snapshot) { snapshot?.catalogPrices.orEmpty() }
    val filtered = remember(users, catalog, query) {
        val term = query.trim()
        (users + catalog).filter {
            term.isEmpty() || it.title.contains(term, true) || it.provider?.contains(term, true) == true ||
                it.aliases.any { alias -> alias.contains(term, true) } || it.regexAliases.any { pattern -> pattern.contains(term, true) }
        }
    }
    fun change(r: PricingRule, delta: Int = 0, remove: Boolean = false) {
        val expected = snapshot?.version ?: return
        val reference = r.source == "catalog"
        val rules = (if (reference) catalog else users).toMutableList()
        val at = rules.indexOf(r)
        if (at < 0 || (at + delta) !in rules.indices) return
        when {
            remove -> rules.removeAt(at)
            delta != 0 -> rules.add(at + delta, rules.removeAt(at))
            else -> rules[at] = r.copy(enabled = !r.enabled)
        }
        message = null
        book.submit({
            if (reference) core.installPricingCatalog(rules, expected)
            else core.replacePricingRules(rules, expected)
        }) {
            if (remove) expanded = null
            message = when {
                remove -> "已移除 · ${r.title}"
                delta != 0 -> "已移至第 ${at + delta + 1} 条"
                r.enabled -> "已停用 · ${r.title}"
                else -> "已启用 · ${r.title}"
            }
        }
    }
    val ready = !book.busy && !book.conflict && snapshot != null
    val subtitle = when {
        book.busy -> "正在处理…"
        snapshot == null -> "所有会话"
        else -> "自定义 ${users.size} 条 · 目录 ${catalog.size} 条"
    }
    LedgerPage("模型价格", subtitle, { if (!book.busy) onClose() }, scrollContent = false) {
        if (book.problem != null || book.conflict) {
            BasicText(book.problem ?: "价格已更新，请重新读取。", style = Ledger.error)
            LedgerButton("重新读取", enabled = !book.busy) { book.load { expanded = null; message = null } }
        }
        if (snapshot == null) return@LedgerPage
        if (message != null && book.problem == null) BasicText(message!!,
            modifier = Modifier.padding(vertical = 4.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = Ledger.section)
        BookRows(Modifier.weight(1f), scroll) {
            item("controls") {
                Column {
                    LedgerButtons {
                        LedgerButton("添加规则", enabled = ready, selected = true) {
                            val current = book.connections.firstOrNull { it.title == "当前会话" }
                            val fresh = PricingRule("", provider = current?.id, canonicalModelId = current?.model).asNewPrice()
                            open(PricingScreen.Edit(fresh, true))
                        }
                        LedgerButton("价格目录", enabled = ready) { open(PricingScreen.Catalog) }
                        LedgerButton("试算费用", enabled = ready) { open(PricingScreen.Trial(null)) }
                    }
                    LedgerNote("按每百万 token 计价。设置适用于所有会话的新请求，历史费用保持原样。")
                    if (users.isEmpty() && catalog.isEmpty()) {
                        LedgerSection("尚未设置模型价格")
                        LedgerNote("可从目录添加参考价，或按服务商给出的价格填写规则。服务商直接返回的费用优先。")
                    } else {
                        LedgerNote("精确模型优先于别名和正则。同等匹配时先选自定义，再按列表顺序取第一条。")
                        if (users.size + catalog.size > 4 || query.isNotEmpty()) {
                            BookSearch(query, "搜索模型、别名或连接 ID") { query = it }
                        }
                        if (filtered.isEmpty()) LedgerNote("没有匹配的规则。")
                    }
                }
            }
            items(filtered, key = { "rule:" + it.id }) { rule ->
                val own = rule.source == "user"
                val group = if (own) users else catalog
                val index = group.indexOf(rule)
                PriceLine(rule, book.connections, expanded == rule.id, index, group.size, ready, query.isBlank(),
                    toggle = { if (!book.busy) expanded = if (expanded == rule.id) null else rule.id },
                    edit = { open(PricingScreen.Edit(if (own) rule else rule.asNewPrice(), !own)) },
                    trial = { open(PricingScreen.Trial(rule)) },
                    enable = { change(rule) },
                    move = { change(rule, it) },
                    remove = { change(rule, remove = true) })
            }
        }
    }
}

internal fun tierName(tier: String) = when (tier) {
    "standard" -> "标准"
    "priority" -> "优先"
    "fast" -> "Fast"
    else -> tier
}

@Composable
private fun PriceLine(
    rule: PricingRule, connections: List<PriceConnection>, expanded: Boolean, index: Int, size: Int,
    ready: Boolean, allowMove: Boolean, toggle: () -> Unit, edit: () -> Unit, trial: () -> Unit,
    enable: () -> Unit, move: (Int) -> Unit, remove: () -> Unit,
) {
    val own = rule.source == "user"
    val name = rule.provider?.let { id ->
        val labels = connections.filter { it.id == id && it.title != "近期用量" && it.title != "当前会话" }
        when (labels.size) {
            0 -> id
            1 -> labels.first().title
            else -> "共用连接 · ${labels.size} 项"
        }
    } ?: "所有连接"
    var confirm by remember(expanded, rule) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
        .background(if (expanded) Ledger.highlight else Ledger.panel)) {
        Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = toggle).padding(12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                BasicText(rule.title, style = Ledger.body.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = if (expanded) 8 else 2, overflow = TextOverflow.Ellipsis)
                val kind = if (own) "自定义 ${index + 1}" else "目录"
                val tag = if (rule.enabled) "" else "已停用 · "
                BasicText("$tag$kind · ${tierName(rule.serviceTier)} · $name", style = Ledger.note,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                BasicText("${rule.currency}   输入 ${rule.inputPerMillion ?: "—"}   输出 ${rule.outputPerMillion ?: "—"}",
                    style = Ledger.action)
            }
            Glyph(if (expanded) R.drawable.ic_arrow_down else R.drawable.ic_chevron_right, size = 18)
        }
        AnimatedVisibility(expanded) {
            Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp)) {
                rule.provider?.let { LedgerNote("连接 ID  $it") }
                val cache = rule.rates().drop(2).filter { it.second != null }
                if (cache.isNotEmpty()) LedgerNote(cache.joinToString("  ") { "${it.first} ${it.second}" })
                if (rule.effectiveFrom != null || rule.effectiveTo != null)
                    LedgerNote("${rule.effectiveFrom ?: "不限"} 至 ${rule.effectiveTo ?: "不限"}")
                if (!own) rule.sourceUrl?.let { LedgerNote("价格来源  $it") }
                if (confirm) LedgerConfirm("从所有会话的定价规则中移除「${rule.title}」？历史记录不变。",
                    "确认移除", onYes = { confirm = false; remove() }, onNo = { confirm = false })
                else LedgerButtons {
                    LedgerButton(if (own) "编辑" else "复制为自定义", enabled = ready, selected = true, onClick = edit)
                    LedgerButton("试算", enabled = ready, onClick = trial)
                    if (own) {
                        LedgerButton(if (rule.enabled) "停用" else "启用", enabled = ready, onClick = enable)
                        if (size > 1 && allowMove) {
                            LedgerButton("上移", enabled = ready && index > 0) { move(-1) }
                            LedgerButton("下移", enabled = ready && index + 1 < size) { move(1) }
                        }
                    }
                    LedgerButton("移除", enabled = ready, danger = true) { confirm = true }
                }
            }
        }
    }
}
