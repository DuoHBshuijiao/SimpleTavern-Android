package com.simpletavern.app.stage.pages

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.core.api.ModelCatalogEntry
import com.simpletavern.core.api.ModelCatalogPage
import com.simpletavern.core.api.ModelCatalogPriceSelection
import com.simpletavern.core.model.PricingRule
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

@Composable
internal fun PriceCatalog(book: PriceBook, back: () -> Unit, saved: (PricingRule) -> Unit) {
    var query by remember { mutableStateOf("") }
    var offset by remember { mutableIntStateOf(0) }
    var provider by remember { mutableStateOf<String?>(null) }
    var picking by remember { mutableStateOf(false) }
    var page by remember { mutableStateOf<ModelCatalogPage?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var entry by remember { mutableStateOf<ModelCatalogEntry?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    val list = rememberLazyListState()
    val providers = rememberLazyListState()
    val focus = LocalFocusManager.current
    LaunchedEffect(query, offset, provider, retry) {
        page = null
        problem = null
        if (query.isNotEmpty()) delay(180)
        try {
            val result = book.core.getModelCatalog(provider, query.trim(), offset, limit = 32)
            ensureActive()
            page = result
            list.requestScrollToItem(0)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            problem = "无法读取本机目录，请重试。"
        }
    }
    val data = page
    val selected = entry
    if (selected != null) {
        CatalogPreview(book, selected, { entry = null }, saved)
        return
    }
    val selectedName = data?.providers?.firstOrNull { it.id == provider }?.name
    val date = data?.generatedAt?.take(10)?.takeIf(String::isNotBlank)
    LedgerPage("价格目录", date?.let { "本机参考价 · $it" } ?: "本机参考价",
        { if (picking) picking = false else back() }, scrollContent = false) {
        if (picking && data != null) {
            BookRows(Modifier.weight(1f), providers) {
                item {
                    LedgerRow("所有供应商", picked = provider == null) {
                        offset = 0; provider = null; picking = false
                    }
                }
                items(data.providers.filter { it.modelCount > 0 }, key = { it.id }) { source ->
                    LedgerRow(source.name, "${source.id} · ${source.modelCount} 个模型", picked = provider == source.id) {
                        offset = 0; provider = source.id; picking = false
                    }
                }
            }
            return@LedgerPage
        }
        BookSearch(query, "搜索模型名称或 ID") { next ->
            if (next.length <= 256) { query = next; offset = 0 }
            else problem = "搜索词最多 256 个字符。"
        }
        when {
            problem != null -> {
                BasicText(problem!!, style = Ledger.error)
                LedgerButton("重新读取") { retry++ }
            }
            data == null -> LedgerNote("正在读取目录…")
            else -> {
                BookRows(Modifier.weight(1f), list) {
                    item {
                        Column {
                            LedgerRow(selectedName ?: "所有供应商", "共 ${data.total} 个模型 · 点击切换") {
                                focus.clearFocus()
                                picking = true
                            }
                            LedgerNote("美元 / 百万 token。只在本机读取，价格可能已变动。")
                            if (data.models.isEmpty()) LedgerNote("没有匹配的模型。")
                        }
                    }
                    items(data.models, key = { it.providerId to it.modelId }) { model ->
                        val rate = model.costPerMillion
                        val cost = when {
                            model.extraPricing.isNotEmpty() -> "含分档等额外条件"
                            rate.isEmpty() -> "暂无基础单价"
                            else -> "输入 ${rate["input"] ?: "—"}  输出 ${rate["output"] ?: "—"}"
                        }
                        LedgerRow(model.modelId, "${model.providerId} · $cost") {
                            focus.clearFocus()
                            entry = model
                        }
                    }
                    item {
                        LedgerButtons {
                            if (offset > 0) LedgerButton("上一页") { offset = (offset - 32).coerceAtLeast(0) }
                            data.nextOffset?.let { start -> LedgerButton("下一页") { offset = start } }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CatalogPreview(book: PriceBook, model: ModelCatalogEntry,
                           back: () -> Unit, saved: (PricingRule) -> Unit) {
    val focus = LocalFocusManager.current
    var mode by remember { mutableStateOf<String?>(null) }
    var tier by remember { mutableStateOf("standard") }
    var provider by remember { mutableStateOf(book.connections.firstOrNull { it.title == "当前会话" }?.id.orEmpty()) }
    var confirming by remember { mutableStateOf(false) }
    var preview by remember(mode) { mutableStateOf<PricingRule?>(null) }
    var issue by remember { mutableStateOf<String?>(null) }

    // Let the same converter used for catalog installation decide whether the rates are
    // complete enough to offer. Nothing is written until the second tap.
    LaunchedEffect(mode) {
        preview = null
        issue = null
        try {
            val item = ModelCatalogPriceSelection(model.providerId, model.modelId, model.providerId, mode)
            preview = book.core.previewModelPricingCatalog(listOf(item)).single()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            issue = priceProblem(e)
        }
    }

    val selection = preview
    val data = book.snapshot ?: return
    val rule = if (selection == null) null else try {
        selection.copy(provider = provider.priceProvider(true), serviceTier = tier.priceTier())
    } catch (_: PriceInputError) { null }
    val existing = rule?.let { r -> data.catalogPrices.firstOrNull { it.samePriceTarget(r) } }
    fun dismiss() {
        if (book.busy) return
        if (confirming) confirming = false else {
            if (!book.conflict) book.problem = null
            back()
        }
    }
    LedgerPage(if (confirming) "核对价格" else "目录价格", model.providerId, { dismiss() }) {
        BasicText(model.modelId, style = Ledger.body)
        if (!confirming && model.modes.isNotEmpty()) {
            LedgerButtons {
                LedgerButton("基础", selected = mode == null) { mode = null }
                model.modes.keys.forEach { key ->
                    LedgerButton(key, selected = mode == key) { mode = key }
                }
            }
        }
        if (rule != null && confirming) {
            LedgerNote("${rule.provider} · ${tierName(rule.serviceTier)} · ${mode ?: "基础"}")
            LedgerNote(if (existing == null) "加入已安装的目录价格，保留其他目录条目和自定义规则。"
                else "将替换同一连接、模型和档位的目录价格。历史费用保持不变。")
            if (data.customPrices.any { it.enabled && it.canonicalModelId.equals(rule.canonicalModelId, true) &&
                    it.serviceTier.equals(rule.serviceTier, true) &&
                    (it.provider.isNullOrBlank() || it.provider.equals(rule.provider, true)) })
                LedgerNote("同模型已有自定义规则，满足条件时将优先生效。")
        }
        when {
            issue != null -> BasicText(issue!!, style = Ledger.error)
            selection == null -> LedgerNote("正在读取价格…")
            else -> {
                LedgerSection("美元 / 百万 token")
                selection.rates().forEachIndexed { index, (name, rate) ->
                    val before = if (confirming && existing != null)
                        "${existing.rates()[index].second ?: "—"} ${existing.currency} → " else ""
                    LedgerNote("$name   $before${rate ?: "—"}")
                }
                val warning = selection.catalogWarning()
                if (warning != null) {
                    BasicText(warning, style = Ledger.error)
                    return@LedgerPage
                }
                if (!confirming) {
                    LedgerNote("缺少单价的项目不按免费计算。请核对连接，目录中的供应商不一定对应你的服务商。")
                    PriceBinding(book, provider, required = true) { id, _ -> provider = id; book.problem = null }
                    PriceField("服务档位", tier, "standard") { tier = it; book.problem = null }
                }
                book.problem?.let { BasicText(it, style = Ledger.error) }
                if (book.conflict) {
                    LedgerButton("重新核对价格", enabled = !book.busy) { book.load { confirming = false } }
                } else LedgerButtons {
                    if (confirming && rule != null) {
                        LedgerButton(if (book.busy) "正在保存…" else "确认安装", selected = true, enabled = !book.busy) {
                            book.submit({
                                // Install exactly the prices the user confirmed. Re-reading a refreshed
                                // catalog here could silently select different rates or drop old models.
                                book.core.installPricingCatalog(data.withCatalogPrice(rule), data.version)
                            }) { updated -> saved(updated.catalogPrices.first { it.samePriceTarget(rule) }) }
                        }
                        LedgerButton("返回修改", enabled = !book.busy) { confirming = false }
                    } else {
                        LedgerButton("核对价格", selected = true) {
                            focus.clearFocus()
                            if (rule == null) book.problem = "请检查连接 ID 和服务档位。"
                            else { confirming = true; book.problem = null }
                        }
                    }
                }
            }
        }
    }
}
