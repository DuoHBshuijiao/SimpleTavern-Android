package com.simpletavern.app.stage.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.core.model.*
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class CachePriceInput(
    val currency: String = "USD", val fixed: String = "", val write: String = "", val storage: String = "",
) {
    fun rule(owner: GeminiCacheOwner, id: String): GeminiCachePricingRule {
        val code = currency.trim().uppercase()
        if (!code.matches(Regex("[A-Z]{3}"))) throw StError.Validation("币种请使用三位英文代码。")
        fun rate(text: String, name: String): String? {
            val value = text.trim().ifEmpty { return null }
            if (value.length <= 64 && value.matches(Regex("([0-9]+(\\.[0-9]*)?|\\.[0-9]+)"))) {
                try { return GeminiCachePricing.money(GeminiCachePricing.decimal(value)) }
                catch (_: StError.Validation) { }
            }
            throw StError.Validation("请检查$name，填写非负数，最多保留 12 位小数。")
        }
        val rule = GeminiCachePricingRule(id, code, rate(fixed, "固定创建费"), rate(write, "写入单价"),
            rate(storage, "存储单价"), owner.providerId, owner.model, owner.chatId, owner.sourceNamespace)
        if (listOfNotNull(rule.creationPerOperation, rule.creationPerMillionTokens, rule.storagePerMillionTokenHours).isEmpty())
            throw StError.Validation("至少填写一项单价。免费项请填 0。")
        return rule
    }
}

/** Edit one always-active rule for this exact scope. Timed, disabled and catalog rules are independent. */
internal class CachePriceScope(val snapshot: GeminiCachePricingSnapshot, private val owner: GeminiCacheOwner) {
    private val rules = snapshot.value.rules
    private val local = rules.filter { it.source == "user" && it.enabled && it.effectiveFrom == null && it.effectiveTo == null &&
        it.providerId == owner.providerId && it.model == owner.model && it.chatId == owner.chatId &&
        it.sourceNamespace == owner.sourceNamespace }
    private val current = local.singleOrNull()
    private val id = current?.id ?: "cache-" + UUID.randomUUID()
    val ambiguous = local.size > 1
    val existing = current != null
    val initial = current?.let {
        fun display(value: String?) = value?.let { price -> GeminiCachePricing.money(GeminiCachePricing.decimal(price)) }.orEmpty()
        CachePriceInput(it.currency, display(it.creationPerOperation), display(it.creationPerMillionTokens),
            display(it.storagePerMillionTokenHours))
    } ?: CachePriceInput()

    private fun merged(input: CachePriceInput?, at: String): GeminiCachePricingRuleSet {
        if (ambiguous) throw StError.Validation("当前范围内有多条单价，无法确定要修改的规则。")
        if (input == null && !existing) throw StError.Validation("没有可移除的本会话单价。")
        val replacement = input?.rule(owner, id)
        val next = when {
            replacement == null -> rules.filterNot { it.id == id }
            existing -> rules.map { if (it.id == id) replacement else it }
            else -> rules + replacement
        }
        if (next.size > 200) throw StError.Validation("单价规则已达上限，暂时无法添加。")
        val set = snapshot.value.copy(rules = next)
        if (replacement != null && GeminiCachePricing.select(set, owner, at).rule?.id != id)
            throw StError.Validation("这条单价与当前生效的其他规则冲突，请核对有效时段。")
        return set
    }

    fun changes(input: CachePriceInput?, at: String) = merged(input, at).rules.filter { it.source == "user" }

    fun quote(input: CachePriceInput, tokens: String, seconds: String, at: String): GeminiCacheCostQuote {
        val count = if (tokens.isBlank()) null else tokens.trim().toLongOrNull()?.takeIf { it >= 0 }
            ?: throw StError.Validation("Token 数请填非负整数，未知可留空。")
        val ttl = seconds.trim().toLongOrNull()?.takeIf { it in 1..604800 }
            ?: throw StError.Validation("保留时长请填写 1 到 604800 之间的整数秒。")
        val set = if (input == initial) snapshot.value else merged(input, at)
        return GeminiCachePricing.quote(GeminiCachePricing.select(set, owner, at), owner, at, count, ttl)
    }
}

@Composable
internal fun CacheCostLines(quote: GeminiCacheCostQuote) {
    fun amount(value: String?) = if (value == null || quote.currency == null) "未知" else "$value ${quote.currency}"
    @Composable fun line(title: String, value: String?, total: Boolean = false) {
        Row(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            BasicText(title, style = Ledger.body)
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                BasicText(amount(value), style = if (total && value != null) Ledger.action else Ledger.body)
            }
        }
    }
    Column(Modifier.fillMaxWidth()) {
        line("创建费", quote.creationAmount)
        if (quote.creationAmount == null && (quote.creationFixedAmount != null || quote.creationTokenAmount != null))
            LedgerNote("固定费 ${amount(quote.creationFixedAmount)} · 写入费 ${amount(quote.creationTokenAmount)}")
        line("预计存储费", quote.projectedStorageAmount)
        line("预计总价", quote.projectedTotalAmount, total = true)
        if (quote.projectedTotalAmount == null) LedgerNote(when (quote.reason) {
            "no_matching_cache_price" -> "当前模型没有可用单价，无法估算费用。"
            "ambiguous_cache_price" -> "多条单价规则同时匹配，无法确定价格。"
            "pricing_configuration_invalid" -> "单价配置无效，暂时无法试算。"
            else -> "部分单价或用量未知，未按免费计算。"
        })
    }
}

@Composable
internal fun CachePricesPage(c: CacheController, owner: GeminiCacheOwner, back: () -> Unit) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var prices by remember(c, owner) { mutableStateOf<CachePriceScope?>(null) }
    var input by remember(c, owner) { mutableStateOf(CachePriceInput()) }
    var tokens by remember(c, owner) { mutableStateOf("100000") }
    var seconds by remember(c, owner) { mutableStateOf("3600") }
    var reading by remember(c, owner) { mutableIntStateOf(0) }
    var busy by remember(c, owner) { mutableStateOf(true) }
    var conflict by remember(c, owner) { mutableStateOf(false) }
    var message by remember(c, owner) { mutableStateOf<String?>(null) }
    var remove by remember(c, owner) { mutableStateOf(false) }
    LaunchedEffect(c, owner, reading) {
        busy = true
        try {
            val latest = withContext(Dispatchers.IO) { CachePriceScope(c.source.prices(), owner) }
            if (prices == null) input = latest.initial
            prices = latest
            conflict = false
            message = if (input != latest.initial) "已刷新单价，保留了你的输入。请核对后重新保存。" else null
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { message = "无法读取缓存单价，请重试。" }
        finally { busy = false }
    }
    val current = prices
    val dirty = current != null && input != current.initial
    fun edit(next: CachePriceInput) {
        if (!busy) { input = next; remove = false; if (!conflict) message = null }
    }
    fun save(delete: Boolean = false) {
        if (current == null || busy || conflict) return
        focus.clearFocus()
        val next = input.takeUnless { delete }
        busy = true
        remove = false
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    c.source.savePrices(current.changes(next, Instant.now().toString()), current.snapshot.version)
                }
                back()
                c.message = if (delete) "已移除本会话单价" else "已保存本会话单价"
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: StError.Conflict) { conflict = true; message = "单价已在别处更改。刷新后可保留当前输入。" }
            catch (e: StError.Validation) { message = e.message.takeIf { (it.firstOrNull()?.code ?: 0) in 0x3400..0x9fff } ?: "请检查单价与规则数量。" }
            catch (_: Exception) { message = "保存失败，已保留当前输入。" }
            finally { busy = false }
        }
    }
    LedgerPage("价格与试算", if (busy) "处理中…" else owner.model, { if (!busy) back() },
        dirty = dirty && !busy, onSave = { save() }, scrollContent = false) {
        message?.let { BasicText(it, style = if (conflict || current == null) Ledger.error else Ledger.note) }
        if ((conflict || current == null) && !busy) LedgerButton(if (conflict) "保留输入并刷新" else "重新读取") { reading++ }
        if (current == null) return@LedgerPage
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 32.dp)) {
            LedgerNote("只应用于本会话、当前连接和模型。新操作按保存时的单价试算，已有记录保持原价。")
            if (current.ambiguous) {
                LedgerNote("当前范围有多条有效规则，无法单独修改。")
                return@Column
            }
            LedgerSection("缓存单价")
            LedgerButtons {
                for ((code, title) in listOf("USD" to "美元", "CNY" to "人民币", "EUR" to "欧元")) {
                    LedgerButton(title, selected = input.currency == code) { edit(input.copy(currency = code)) }
                }
            }
            LedgerField("币种代码", input.currency, { edit(input.copy(currency = it)) }, "三位字母，如 USD", singleLine = true)
            RateField("固定创建费 · 每次", input.fixed) { edit(input.copy(fixed = it)) }
            RateField("写入单价 · 每百万 Token", input.write) { edit(input.copy(write = it)) }
            RateField("存储单价 · 每百万 Token 每小时", input.storage) { edit(input.copy(storage = it)) }
            LedgerNote("各项可留空。留空表示未知，确定免费请填 0。")
            LedgerSection("本机试算")
            LedgerField("Token 数", tokens, { tokens = it }, "未知", singleLine = true, numeric = true)
            LedgerField("保留时长（秒）", seconds, { seconds = it }, "1 到 604800", singleLine = true, numeric = true)
            val estimate by produceState<Result<GeminiCacheCostQuote>?>(null, current, input, tokens, seconds) {
                value = null
                value = withContext(Dispatchers.Default) {
                    runCatching { current.quote(input, tokens, seconds, Instant.now().toString()) }
                }
            }
            val quote = estimate?.getOrNull()
            if (quote != null) {
                LedgerNote(when {
                    dirty -> "按本次输入试算"
                    current.existing -> "按已保存的本会话单价试算"
                    quote.pricingRuleId != null -> "按其他匹配规则试算，填写上方单价可覆盖"
                    else -> "填写上方单价后试算"
                })
                CacheCostLines(quote)
            } else if (estimate == null) LedgerNote("正在试算…")
            else BasicText(estimate?.exceptionOrNull()?.message?.takeIf { (it.firstOrNull()?.code ?: 0) in 0x3400..0x9fff }
                ?: "请检查单价和试算输入。", style = Ledger.error)
            LedgerNote("试算用量不会保存，也不会发起请求。实际费用以服务商账单为准。")
            if (dirty) LedgerButton("撤销修改") { edit(current.initial) }
            if (current.existing) {
                if (remove) LedgerConfirm("移除后将回到其他匹配单价或未知价格。当前输入也将放弃。",
                    "确认移除", onYes = { save(true) }, onNo = { remove = false })
                else LedgerButton("移除本会话单价", danger = true, enabled = !busy && !conflict) { remove = true }
            }
        }
    }
}

@Composable
private fun RateField(label: String, value: String, onValue: (String) -> Unit) {
    BasicText(label, style = Ledger.label, modifier = Modifier.padding(top = 10.dp, bottom = 6.dp))
    BasicTextField(value, onValueChange = onValue, singleLine = true, textStyle = Ledger.body,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), cursorBrush = SolidColor(Ledger.accent),
        modifier = Modifier.fillMaxWidth().background(Ledger.field, RoundedCornerShape(10.dp))
            .heightIn(min = 48.dp).padding(12.dp).semantics { contentDescription = label },
        decorationBox = { input -> Box {
            if (value.isEmpty()) BasicText("未知", style = Ledger.body.copy(color = Ledger.muted))
            input()
        } })
}
