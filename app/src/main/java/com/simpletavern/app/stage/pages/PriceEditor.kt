package com.simpletavern.app.stage.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.core.model.PricingRule

@Composable
internal fun PriceField(label: String, value: String, hint: String = "",
                        keyboard: KeyboardType = KeyboardType.Text, multiline: Boolean = false,
                        onValue: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        BasicText(label, style = Ledger.label)
        BasicTextField(value, onValue, textStyle = Ledger.body, singleLine = !multiline, maxLines = if (multiline) 8 else 1,
            cursorBrush = SolidColor(Ledger.accent), keyboardOptions = KeyboardOptions(keyboardType = keyboard),
            modifier = Modifier.fillMaxWidth().padding(top = 5.dp).semantics { contentDescription = label },
            decorationBox = { field ->
                Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).background(Ledger.field, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp), contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) BasicText(hint, style = Ledger.note)
                    field()
                }
            })
    }
}

@Composable
internal fun PricePair(left: @Composable () -> Unit, right: @Composable () -> Unit) {
    if (LocalConfiguration.current.screenWidthDp < 310 * LocalDensity.current.fontScale) {
        left()
        right()
    } else Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.weight(1f)) { left() }
        Box(Modifier.weight(1f)) { right() }
    }
}

@Composable
internal fun PriceBinding(book: PriceBook, provider: String, required: Boolean,
                          onSelected: (id: String, model: String?) -> Unit) {
    var opened by remember { mutableStateOf(false) }
    var q by remember { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val sources = book.connections
    val match = sources.firstOrNull { it.id == provider }
    PriceField("连接 ID", provider, if (required) "请选择对应连接" else "留空匹配所有连接") {
        onSelected(it, null)
    }
    if (sources.isNotEmpty()) {
        LedgerButtons {
            LedgerButton(if (opened) "收起连接" else "选择连接") {
                focus.clearFocus()
                opened = !opened
            }
            if (!required && provider.isNotBlank()) LedgerButton("所有连接") {
                onSelected("", null)
                opened = false
            }
        }
        if (opened) {
            if (sources.size > 5) BookSearch(q, "查找预设或模型") { q = it }
            val rows = remember(sources, q) {
                sources.filter { it.id.contains(q, true) || it.title.contains(q, true) || it.model?.contains(q, true) == true }
            }
            if (rows.isEmpty()) LedgerNote("没有匹配的连接。")
            LazyColumn(Modifier.heightIn(max = 236.dp)) {
                items(rows) { row ->
                    LedgerRow(row.title, listOfNotNull(row.model, row.id).joinToString(" · "), picked = row.id == provider) {
                        focus.clearFocus()
                        onSelected(row.id, row.model)
                        opened = false
                        q = ""
                    }
                }
            }
        } else if (match != null) {
            val labels = sources.filter { it.id == provider && it.title != "当前会话" && it.title != "近期用量" }
            if (labels.size > 1) LedgerNote("此连接由 ${labels.size} 项共用，同模型的价格将一并生效。")
            if (labels.any { it.title == "默认连接" }) LedgerNote("更换默认连接的密钥后，请重新核对连接 ID。")
            else if (labels.size <= 1) LedgerNote("已选 ${match.title}")
        }
    }
}

@Composable
internal fun PriceEditor(book: PriceBook, start: PricingRule, newRule: Boolean,
                         close: () -> Unit, saved: (PricingRule) -> Unit) {
    val initial = remember(start) { PriceDraft(start) }
    var draft by remember { mutableStateOf(initial) }
    var copied by remember { mutableStateOf(false) }
    var extra by remember { mutableStateOf(start.aliases.isNotEmpty() || start.regexAliases.isNotEmpty() ||
        start.effectiveFrom != null || start.effectiveTo != null || start.coversMixedModalities || !start.enabled) }
    val focus = LocalFocusManager.current
    val changed = !book.busy && (initial != draft || newRule && start.rates().any { it.second != null })
    fun update(value: PriceDraft) {
        if (book.busy) return
        draft = value
        if (!book.conflict) book.problem = null
    }
    fun save() {
        if (book.busy || book.conflict) return
        focus.clearFocus()
        val data = book.snapshot ?: return
        val value = draft
        book.submit({
            val rule = value.rule()
            book.core.replacePricingRules(data.withCustomPrice(rule), data.version)
        }) { saved(it.customPrices.single { r -> r.id == value.base.id }) }
    }
    val status = when {
        book.busy -> "正在处理…"
        book.conflict -> "与已保存的规则冲突"
        book.problem != null -> book.problem
        copied -> "将另存为新规则，原件保留"
        changed -> "尚未保存 · 所有会话"
        else -> "所有会话"
    }
    LedgerPage(if (newRule || copied) "添加规则" else "编辑规则", status, { if (!book.busy) close() },
        dirty = changed, onSave = { save() }) {
        if (book.conflict) {
            LedgerNote("价格已在别处更改。重新读取会保留草稿，若同一条已更改则另存为新规则。")
            LedgerButton("核对新版本", enabled = !book.busy) {
                book.load { latest ->
                    if (!newRule && !copied && latest.customPrices.none { it == start }) {
                        draft = draft.copy(base = draft.base.asNewPrice())
                        copied = true
                    }
                }
            }
        }
        book.problem?.let { BasicText(it, style = Ledger.error) }
        if (copied) LedgerNote("旧规则排在前面，可能优先命中。保存后可调整顺序。")
        PriceField("模型 ID", draft.model, "与请求中的模型名称一致") { update(draft.copy(model = it)) }
        PriceBinding(book, draft.provider, required = false) { provider, model ->
            update(draft.copy(provider = provider, model = draft.model.ifBlank { model.orEmpty() }))
        }
        PricePair(
            { PriceField("币种", draft.currency, "USD") { update(draft.copy(currency = it)) } },
            { PriceField("服务档位", draft.tier, "standard") { update(draft.copy(tier = it)) } },
        )
        LedgerSection("每百万 token 单价")
        LedgerNote("留空表示未知，免费填 0。请使用小数点，不加千位分隔符。")
        val decimal = KeyboardType.Decimal
        PricePair(
            { PriceField("输入", draft.input, "未设置", decimal) { update(draft.copy(input = it)) } },
            { PriceField("输出", draft.output, "未设置", decimal) { update(draft.copy(output = it)) } },
        )
        PricePair(
            { PriceField("缓存读取", draft.read, "未设置", decimal) { update(draft.copy(read = it)) } },
            { PriceField("缓存写入", draft.write, "含 5 分钟", decimal) { update(draft.copy(write = it)) } },
        )
        PriceField("缓存写入 · 1 小时", draft.longWrite, "未设置", decimal) { update(draft.copy(longWrite = it)) }
        LedgerRow("匹配和有效期", if (extra) "收起" else "别名、正则、生效日期和多模态") { extra = !extra }
        if (extra) {
            PriceField("模型别名", draft.aliases, "每行一个，忽略大小写", multiline = true) { update(draft.copy(aliases = it)) }
            PriceField("正则别名", draft.regex, "每行一条 RE2 表达式", multiline = true) { update(draft.copy(regex = it)) }
            PricePair(
                { PriceField("开始日期", draft.from, "年-月-日") { update(draft.copy(from = it)) } },
                { PriceField("结束日期", draft.until, "年-月-日") { update(draft.copy(until = it)) } },
            )
            LedgerNote("日期按 UTC 计算，包含结束日。可留空，或输入含时区的精确时间，届时结束时刻不计入。")
            LedgerRow("混合模态沿用相同单价", if (draft.mixed) "已开启" else "关闭 · 单价不明时不估算", draft.mixed) {
                update(draft.copy(mixed = !draft.mixed))
            }
            LedgerRow("启用此规则", if (draft.enabled) "已开启" else "已停用", draft.enabled) {
                update(draft.copy(enabled = !draft.enabled))
            }
        }
    }
}
