package com.simpletavern.app.stage.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.core.model.CostSnapshot
import com.simpletavern.core.model.PricingRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun PriceCalculator(book: PriceBook, target: PricingRule?, onClose: () -> Unit) {
    val current = book.connections.firstOrNull { it.title == "当前会话" }
    var draft by remember {
        mutableStateOf(PriceTrial(
            model = target?.canonicalModelId ?: target?.aliases?.firstOrNull() ?: current?.model.orEmpty(),
            provider = target?.provider ?: current?.id.orEmpty(),
            tier = target?.serviceTier ?: "standard",
        ))
    }
    var advanced by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<CostSnapshot?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    fun update(input: PriceTrial) {
        if (busy) return
        draft = input
        report = null
        error = null
    }
    fun runTrial() {
        if (busy) return
        focus.clearFocus()
        busy = true
        val trial = draft
        scope.launch {
            try {
                report = book.core.estimateUsageCost(trial.tokens(), trial.provider.priceProvider(false), trial.model.trim())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = priceProblem(e)
            } finally {
                busy = false
            }
        }
    }
    val form = rememberScrollState()
    LaunchedEffect(report, error) {
        if (report != null || error != null) {
            withFrameNanos { }
            form.scrollTo(form.maxValue)
        }
    }
    LedgerPage("试算费用", "使用当前有效规则 · 不发请求", onClose, scrollContent = false) {
        Column(Modifier.fillMaxSize().verticalScroll(form).padding(bottom = 24.dp)) {
            LedgerNote("手动输入独立的 token 数。试算时留空按 0 处理，不记入用量。")
            PriceField("模型 ID", draft.model) { update(draft.copy(model = it)) }
            PriceBinding(book, draft.provider, required = false) { id, model ->
                update(draft.copy(provider = id, model = draft.model.ifBlank { model.orEmpty() }))
            }
            PriceField("服务档位", draft.tier, "standard") { update(draft.copy(tier = it)) }
            val number = KeyboardType.Number
            PricePair(
                { PriceField("普通输入", draft.input, "不含缓存", number) { update(draft.copy(input = it)) } },
                { PriceField("输出", draft.output, "包含思考", number) { update(draft.copy(output = it)) } },
            )
            LedgerRow("缓存和实际模型", if (advanced) "收起" else "填写缓存读写数或返回的模型名") { advanced = !advanced }
            if (advanced) {
                PricePair(
                    { PriceField("缓存读取", draft.read, "0", number) { update(draft.copy(read = it)) } },
                    { PriceField("缓存写入", draft.write, "不含 1 小时", number) { update(draft.copy(write = it)) } },
                )
                PriceField("缓存写入 · 1 小时", draft.longWrite, "0", number) { update(draft.copy(longWrite = it)) }
                PriceField("实际模型 ID", draft.resolved, "留空仅匹配请求模型") { update(draft.copy(resolved = it)) }
            }
            LedgerButtons {
                LedgerButton(if (busy) "正在试算…" else "计算费用", selected = true, enabled = !busy) { runTrial() }
                LedgerButton("清空数量", enabled = !busy) {
                    update(draft.copy(input = "", output = "", read = "", write = "", longWrite = ""))
                }
            }
            error?.let { BasicText(it, style = Ledger.error) }
            report?.let { result ->
                val sameVersion = result.pricingRevision == book.snapshot?.value?.revision
                val match = book.snapshot?.value?.rules?.firstOrNull { it.id == result.pricingRuleId }
                val code = result.estimatedCurrency.orEmpty()
                Column(Modifier.fillMaxWidth().background(Ledger.panel, RoundedCornerShape(12.dp)).padding(12.dp)) {
                    val estimate = result.estimatedAmount
                    BasicText(if (estimate == null) "无法完整估算" else "$estimate $code", style = Ledger.title)
                    if (sameVersion && match != null) {
                        LedgerNote("命中 ${if (match.source == "user") "自定义" else "目录"} · ${match.title}")
                        if (target != null && target.id != match.id) LedgerNote("命中的是另一条规则，请核对优先级。")
                    } else if (!sameVersion) LedgerNote("价格已在别处更改，试算使用最新版本。")
                    if (result.reason == "no_matching_price") LedgerNote("未匹配到价格，请核对连接、模型、服务档位和有效期。")
                    else if (estimate == null && result.components.isEmpty()) LedgerNote("请检查输入的模型和数量。")
                    result.components.filter { it.tokens != 0L }.forEach { part ->
                        val label = when (part.name) {
                            "input" -> "输入"
                            "output" -> "输出"
                            "cache_read" -> "缓存读取"
                            "cache_write_long" -> "一小时写入"
                            else -> "缓存写入"
                        }
                        val amount = part.amount?.let { "$it $code" } ?: "缺少单价"
                        LedgerNote("$label  ${part.tokens} token · $amount")
                    }
                    result.partialEstimatedAmount?.let { LedgerNote("仅已知部分合计 $it $code") }
                }
            }
        }
    }
}
