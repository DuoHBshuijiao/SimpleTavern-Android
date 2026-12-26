package com.simpletavern.app.stage.pages

import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.ui.IconAction
import com.simpletavern.app.ui.Line
import com.simpletavern.core.model.*
import kotlinx.coroutines.launch

private val actions = linkedMapOf(
    "remove" to "移除", "replace" to "替换", "extract" to "提取", "extract_and_replace" to "提取并替换",
)

private val ContentRegexRule.label get() = name?.takeIf { it.isNotBlank() } ?: pattern.ifBlank { "未命名规则" }
private val ContentRegexRule.appliesTo get() = when {
    ChatRole.assistant in roles && ChatRole.user in roles -> "双方"
    ChatRole.assistant in roles -> "助手"
    ChatRole.user in roles -> "用户"
    else -> "未选择来源"
}

@Composable
internal fun ContentRulesPage(d: ContentRuleDraft) {
    val state = rememberLazyListState()
    var sorting by rememberSaveable { mutableStateOf(false) }
    var confirm by rememberSaveable { mutableStateOf<String?>(null) }
    val focus = LocalFocusManager.current
    val jobs = rememberCoroutineScope()
    LaunchedEffect(d.fields?.rule?.id, d.trial) { focus.clearFocus() }
    val form = d.fields
    val editorScroll = key(form?.rule?.id) { rememberScrollState() }
    when {
        d.trial -> RuleTrial(d)
        form != null -> RuleEditor(d, form, editorScroll)
        else -> {
            val rows = d.rows
            val active = rows.count { it.enabled }
            val title = when (d.scope) {
                ContentRegexScope.SESSION -> "正文正则"
                ContentRegexScope.CHARACTER -> "角色正文正则"
                ContentRegexScope.GLOBAL -> "全局正文正则"
            }
            val status = when {
                d.busy -> "处理中…"
                d.snapshot == null -> "暂时无法读取"
                else -> "已启用 $active / ${rows.size}" + if (d.dirty) " · 未保存" else ""
            }
            LedgerPage(title, status, d::close, dirty = d.dirty && !d.busy, onSave = d::save, scrollContent = false) {
                d.problem?.let {
                    Problem(it)
                    LedgerButton("重新读取", enabled = !d.busy) { if (d.dirty) confirm = "load" else d.load() }
                }
                confirm?.let { action ->
                    val message = when (action) {
                        "load" -> "丢弃本次更改，重新读取已保存的规则？"
                        "reset" -> "清除本会话的启用和排序设置？"
                        else -> "移除本会话的规则副本和开关、排序设置，恢复跟随${d.inheritedLabel}？"
                    }
                    LedgerConfirm(message, if (action == "load") "丢弃更改" else "确认恢复", onYes = {
                        if (action == "load") d.load() else d.reset(action == "inherit")
                        confirm = null
                    }, onNo = { confirm = null })
                }
                if (d.snapshot == null) return@LedgerPage
                BookRows(Modifier.weight(1f), state, gap = 0) {
                    item {
                        d.owner.takeIf { it.isNotBlank() }?.let { Line(it, Ledger.section, Modifier.padding(4.dp)) }
                        LedgerButtons {
                            LedgerButton("新建规则", enabled = !d.busy && rows.size < 100, selected = true) { d.openRule() }
                            if (rows.isNotEmpty()) LedgerButton("试运行") { d.showTrial(true) }
                            if (rows.size > 1) LedgerButton(if (sorting) "完成排序" else "排序", selected = sorting) {
                                sorting = !sorting
                            }
                        }
                        if (rows.isEmpty()) {
                            LedgerSection("还没有正文规则")
                            LedgerNote("可以移除回复中的标记、替换称呼，或把匹配片段提取给状态更新。保存前可用样例试运行。")
                        } else {
                            if (rows.size >= 100) LedgerNote("最多可使用 100 条规则。")
                            if (sorting && rows.size > 1) LedgerNote("按从上到下的顺序执行。点箭头移动规则。")
                            else Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                                BasicText("执行顺序", Modifier.weight(1f).padding(start = 4.dp), style = Ledger.label)
                                TextAction("全部启用", active < rows.size) { d.toggle(true) }
                                TextAction("全部关闭", active > 0) { d.toggle(false) }
                            }
                        }
                    }
                    itemsIndexed(rows, key = { _, r -> r.id }) { index, row ->
                        RuleRow(d, row, index, sorting && rows.size > 1,
                            Modifier.animateItem(placementSpec = tween(175))) { to ->
                            d.move(row.id, to)
                            val visible = state.layoutInfo.visibleItemsInfo
                            val target = to + 1
                            if (visible.none { it.index == target && it.offset >= 0 &&
                                    it.offset + it.size <= state.layoutInfo.viewportEndOffset }) {
                                jobs.launch { state.scrollToItem(target) }
                            }
                        }
                    }
                    item {
                        if (d.session) {
                            LedgerSection("作用范围")
                            LedgerNote(when {
                                d.snapshot?.inheritedFrom == "none" -> "新建的规则仅用于本会话。"
                                d.edit.inherit -> "跟随${d.inheritedLabel}。修改规则内容或增删时会创建会话副本。"
                                else -> "已使用会话副本，${d.inheritedLabel}规则的改动不会自动同步。"
                            })
                            LedgerNote(when {
                                d.snapshot?.sourceNamespace != null -> "开关和顺序只影响本会话。导入来源的规则与本机全局设置分开。"
                                else -> "开关和顺序只影响本会话。全局规则的内容可在设置中修改。"
                            })
                            val overridden = d.edit.enabledByRuleId.isNotEmpty() || d.edit.orderByRuleId.isNotEmpty()
                            if (overridden || !d.edit.inherit && d.snapshot?.inheritedFrom != "none") LedgerButtons {
                                if (overridden) LedgerButton("重置开关和顺序") { confirm = "reset" }
                                if (!d.edit.inherit && d.snapshot?.inheritedFrom != "none") {
                                    LedgerButton("恢复跟随${d.inheritedLabel}") { confirm = "inherit" }
                                }
                            }
                            LedgerField("默认扫描深度", d.depth, { if (!d.busy) d.depth = it },
                                "1–500", singleLine = true, numeric = true)
                            LedgerNote("从最新消息向前计数，用于模型上下文和状态扫描。阅读时处理所有可见消息。")
                        } else {
                            LedgerSection("作用范围")
                            LedgerNote(if (d.scope == ContentRegexScope.GLOBAL)
                                "用于本机创建的普通会话。导入会话和绑定助手沿用各自来源的规则。"
                                else "适用于跟随该角色的会话。已有独立规则副本的会话保持原样。")
                        }
                        if (rows.any { it.visualOnly && it.engine == "kotlin" }) LedgerNote("导入的 Kotlin 仅显示规则在最后执行。")
                        LedgerNote("规则不会改写消息原文。")
                    }
                }
            }
        }
    }
}

@Composable
private fun TextAction(label: String, enabled: Boolean, click: () -> Unit) {
    Box(Modifier.clip(RoundedCornerShape(10.dp)).clickable(enabled = enabled, role = Role.Button, onClick = click)
        .heightIn(min = 48.dp).padding(horizontal = 9.dp), contentAlignment = Alignment.Center) {
        BasicText(label, style = Ledger.action.copy(color = if (enabled) Ledger.accent else Ledger.muted.copy(alpha = .65f)))
    }
}

@Composable
private fun RuleRow(d: ContentRuleDraft, row: ContentRegexRule, index: Int, sorting: Boolean,
                    modifier: Modifier, move: (Int) -> Unit) {
    val title = row.label
    val effect = if (row.visualOnly) "仅显示" else row.appliesTo
    Column(modifier) {
        Spacer(Modifier.fillMaxWidth().height(1.dp).background(Ledger.rule))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).clip(RoundedCornerShape(10.dp))
                .clickable(role = Role.Button) { d.openRule(row) }.padding(horizontal = 4.dp, vertical = 12.dp)) {
                Line("${index + 1}. $title", Ledger.body.copy(color = if (row.enabled) Ledger.ink else Ledger.muted))
                if (!row.name.isNullOrBlank()) Line(row.pattern, Ledger.note.copy(fontFamily = FontFamily.Monospace))
                val origin = if (d.session) "${d.origin(row.id)} · " else ""
                val mode = if (row.matchMode == "first") "首个" else "全部"
                BasicText("$origin${actions[row.action] ?: row.action} · $mode · $effect",
                    Modifier.padding(top = 3.dp), style = Ledger.label.copy(color = if (row.enabled) Ledger.accent else Ledger.muted))
            }
            if (sorting) {
                if (index > 0) Box(Modifier.rotate(180f)) {
                    IconAction(R.drawable.ic_arrow_down, "上移$title") { move(index - 1) }
                } else Spacer(Modifier.width(48.dp))
                if (index < d.rows.lastIndex) IconAction(R.drawable.ic_arrow_down, "下移$title") { move(index + 1) }
                else Spacer(Modifier.width(48.dp))
            } else {
                Box(Modifier.semantics { contentDescription = "启用$title" }
                    .toggleable(row.enabled, role = Role.Switch) { d.toggle(it, row.id) }
                    .size(60.dp, 56.dp), contentAlignment = Alignment.Center) { SettingSwitch(row.enabled) }
            }
        }
    }
}

@Composable
private fun Problem(problem: String) {
    BasicText(problem, Modifier.fillMaxWidth().padding(4.dp).semantics { liveRegion = LiveRegionMode.Polite },
        style = Ledger.error)
}

@Composable
private fun RuleEditor(d: ContentRuleDraft, form: RuleFields, scroll: ScrollState) {
    val r = form.rule
    val readOnly = d.readOnly
    val adding = d.adding
    val dirty = !readOnly && (form != d.original || adding && r.pattern.isNotEmpty())
    val title = when {
        readOnly -> "全局规则"
        adding -> "新建规则"
        else -> "编辑规则"
    }
    val subtitle = when {
        d.busy -> "正在校验…"
        readOnly -> if (d.snapshot?.sourceNamespace == null) "在设置中修改" else "来自导入档案"
        d.session && d.edit.inherit && d.snapshot?.inheritedFrom != "none" -> "将创建会话副本"
        else -> "返回列表后保存"
    }
    val jobs = rememberCoroutineScope()
    var expanded by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    fun change(next: RuleFields) {
        if (d.busy) return
        d.problem = null
        d.fields = next
    }
    fun update(rule: ContentRegexRule) = change(form.copy(rule = rule))
    fun setText(label: String, text: String) = update(when (label) {
        "表达式" -> r.copy(pattern = text)
        else -> r.copy(replacement = text)
    })
    expanded?.let { label ->
        FullEditor(label, if (label == "表达式") r.pattern else r.replacement.orEmpty(),
            onDone = { setText(label, it); expanded = null }, onClose = { expanded = null }, saveLabel = "写好了")
        return
    }
    LaunchedEffect(d.problem) { if (d.problem != null) scroll.scrollTo(0) }
    LedgerPage(title, subtitle, d::closeRule, dirty = dirty && !d.busy,
        onSave = if (readOnly) null else d::applyRule, saveLabel = if (adding) "添加" else "应用", scrollContent = false) {
        Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(bottom = 36.dp)) {
            d.problem?.let { Problem(it) }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (readOnly) BasicText(if (r.enabled) "本会话已启用" else "本会话已关闭",
                    Modifier.weight(1f), style = Ledger.body)
                else Box(Modifier.weight(1f).padding(end = 16.dp)) {
                    SwitchLine("启用规则", r.enabled) { update(r.copy(enabled = it)) }
                }
                LedgerButton("试运行") { d.showTrial(true) }
            }
            if (readOnly) {
                LedgerNote(if (d.snapshot?.sourceNamespace == null) "开关和顺序可在本会话单独调整。编辑内容请前往设置中的「全局正文正则」。"
                    else "这条规则来自导入档案。可以单独调整开关和顺序。")
                ReadRule(r)
                return@Column
            }
            LedgerField("名称", r.name.orEmpty(), { update(r.copy(name = it)) }, "选填，留空时显示表达式", singleLine = true)
            LedgerField("表达式", r.pattern, { setText("表达式", it) }, """例如 \[注释\](.*?)\[/注释\]""",
                onExpand = { expanded = "表达式" })
            if (r.engine == "kotlin") {
                LedgerNote("导入的 Kotlin 规则，使用原生语法替换全部匹配。")
            } else {
                LedgerNote("使用 RE2，可直接输入或写成 /表达式/i。默认跨行匹配，不支持前后查。")
                LedgerSection("匹配后")
                Choices(actions, r.action) { update(r.copy(action = it, visualOnly = r.visualOnly && !it.startsWith("extract"))) }
            }
            if (r.replaces) {
                LedgerField("替换为", r.replacement.orEmpty(), { setText("替换为", it) }, "留空会移除匹配内容",
                    onExpand = { expanded = "替换为" })
                LedgerNote("$0 表示整段匹配，$1 表示第一组。")
            }
            if (r.extracts) {
                LedgerNote(if (r.replaces) "提取内容供状态更新，替换阅读显示，模型仍收到匹配前的内容。"
                    else "提取内容供状态更新，保留阅读和模型上下文中的文字。")
                Choices(linkedMapOf("whole_match" to "提取整段", "capture_group" to "提取分组"), r.extractSource) {
                    update(r.copy(extractSource = it))
                }
                if (r.extractSource == "capture_group") LedgerField("分组编号", form.group,
                    { change(form.copy(group = it)) }, "从 1 开始，0 表示整段", singleLine = true, numeric = true)
            } else {
                SwitchLine("仅改变阅读显示", r.visualOnly) { update(r.copy(visualOnly = it)) }
                if (!r.visualOnly) LedgerNote("也会改变后续请求中的模型上下文。")
            }
            if (r.engine != "kotlin") Choices(linkedMapOf("global" to "全部匹配", "first" to "仅首个"), r.matchMode) {
                update(r.copy(matchMode = it))
            }
            LedgerSection("消息来源")
            LedgerButtons {
                for ((role, name) in listOf(ChatRole.assistant to "助手", ChatRole.user to "用户")) {
                    val selected = role in r.roles
                    LedgerButton(name, selected = selected) {
                        update(r.copy(roles = if (selected) r.roles - role else r.roles + role))
                    }
                }
            }
            if (ChatRole.assistant in r.roles) SwitchLine("同时处理思考", r.applyToReasoning) {
                update(r.copy(applyToReasoning = it))
            }
            LedgerSection("上下文与状态扫描")
            SwitchLine("跳过开场白", r.skipOpeningMessage) { update(r.copy(skipOpeningMessage = it)) }
            SwitchLine("扫描全部历史", r.scanAllHistory) { update(r.copy(scanAllHistory = it)) }
            if (r.scanAllHistory) LedgerNote("模型处理本次请求内的全部历史。状态扫描最多回看 500 条有效正文。")
            else LedgerField("单条扫描深度", form.depth, { change(form.copy(depth = it)) },
                "1–500，留空沿用会话设置", singleLine = true, numeric = true)
            if (!adding) {
                Spacer(Modifier.height(14.dp))
                if (deleting) LedgerConfirm("从规则列表中移除「${r.label.take(44)}」？保存列表后生效。", "确认删除",
                    onYes = { d.remove(r.id) }, onNo = { deleting = false })
                else LedgerButton("删除规则", danger = true) {
                    deleting = true
                    jobs.launch { withFrameNanos { }; scroll.scrollTo(scroll.maxValue) }
                }
            }
        }
    }
}

@Composable
private fun Choices(options: Map<String, String>, selected: String, choose: (String) -> Unit) {
    LedgerButtons {
        for ((value, label) in options) LedgerButton(label, selected = selected == value) { choose(value) }
    }
}

@Composable
private fun SwitchLine(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = change)
        .heightIn(min = 52.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        BasicText(label, Modifier.weight(1f).padding(end = 8.dp), style = Ledger.body)
        SettingSwitch(checked)
    }
}

@Composable
private fun ReadRule(r: ContentRegexRule) {
    LedgerSection(r.name?.ifBlank { null } ?: "匹配内容")
    ReadText(r.pattern)
    LedgerRow(actions[r.action] ?: r.action, if (r.matchMode == "first") "仅首个" else "全部匹配")
    if (r.replaces) ReadText(r.replacement.orEmpty())
    if (r.extracts) LedgerNote(if (r.extractSource == "capture_group") "提取分组 ${r.extractGroupIndex}" else "提取整段")
    val reasoning = if (r.applyToReasoning) " · 含思考" else ""
    val opening = if (r.skipOpeningMessage) " · 跳过开场白" else ""
    val depth = if (r.scanAllHistory) "全部历史" else r.scanDepthOverride?.let { "最近 $it 条" } ?: "会话深度"
    LedgerNote("${r.appliesTo}$reasoning · $depth$opening")
    if (r.visualOnly) LedgerNote("仅改变阅读显示")
}

@Composable
private fun ReadText(text: String) {
    SelectionContainer {
        BasicText(text.ifEmpty { "（空）" }, Modifier.fillMaxWidth().background(Ledger.field, RoundedCornerShape(10.dp))
            .padding(12.dp), style = Ledger.body)
    }
}

@Composable
private fun RuleTrial(d: ContentRuleDraft) {
    val sample = d.sample
    val form = d.fields
    val rules = form?.let { listOf(it.rule) } ?: d.rows
    val output = d.result
    val scroll = rememberLazyListState()
    val focus = LocalFocusManager.current
    var full by rememberSaveable { mutableStateOf(false) }
    if (full) {
        FullEditor("样例原文", sample.text, onDone = { d.updateSample(sample.copy(text = it)); full = false },
            onClose = { full = false }, saveLabel = "写好了")
        return
    }
    LaunchedEffect(output, d.problem) {
        if (output != null || d.problem != null) {
            val layout = scroll.layoutInfo
            val button = layout.visibleItemsInfo.firstOrNull { it.index == 1 }
            if (button == null || button.offset + button.size > layout.viewportEndOffset / 2) scroll.scrollToItem(1)
        }
    }
    val subtitle = if (form == null) "列表草稿 · 已启用的规则" else "单条草稿 · 临时启用"
    LedgerPage("试运行", subtitle, { d.showTrial(false) }, scrollContent = false) {
        BookRows(Modifier.weight(1f), scroll, gap = 0) {
            item {
                LedgerNote("仅在本机预览，不会保存、发送或写入提取队列。")
                LedgerButtons {
                    for ((role, title) in listOf(ChatRole.assistant to "助手", ChatRole.user to "用户")) {
                        LedgerButton(title, selected = sample.role == role) {
                            d.updateSample(sample.copy(role = role, reasoning = false, opening = false))
                        }
                    }
                    if (d.session) LedgerButton("取最近一条", enabled = !d.busy, onClick = d::latest)
                }
                if (sample.role == ChatRole.assistant) {
                    Choices(linkedMapOf("body" to "正文", "reasoning" to "思考", "opening" to "开场白"),
                        when { sample.reasoning -> "reasoning"; sample.opening -> "opening"; else -> "body" }) {
                        d.updateSample(sample.copy(reasoning = it == "reasoning", opening = it == "opening"))
                    }
                }
                LedgerField("样例原文", sample.text, { d.updateSample(sample.copy(text = it)) },
                    "输入试运行文本，最多 10000 个字符", onExpand = { full = true })
            }
            item {
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    LedgerButton(if (d.busy) "处理中…" else "运行", selected = true, enabled = !d.busy) {
                        focus.clearFocus()
                        d.preview()
                    }
                    Spacer(Modifier.weight(1f))
                    BasicText("${sample.text.length} / 10000", style = if (sample.text.length > 10000) Ledger.error else Ledger.note)
                }
                d.problem?.let { Problem(it) }
            }
            if (output != null) {
                val hits = output.matchCounts
                val names = rules.associate { it.id to it.label.take(60) }
                item {
                    LedgerSection(when {
                        sample.opening -> "开场白上下文 · 命中 ${hits.values.sum()} 次"
                        hits.isEmpty() && output.errors.isEmpty() -> "没有适用的规则"
                        hits.isEmpty() -> "未能完成匹配"
                        else -> "执行 ${hits.size} 条 · 命中 ${hits.values.sum()} 次"
                    })
                    if (sample.opening) LedgerNote("命中次数按模型上下文统计。跳过开场白的规则仍影响阅读显示。")
                    else if (hits.isEmpty() && output.errors.isEmpty()) LedgerNote("请检查开关、消息来源和开场白设置。")
                    output.errors.forEach { error ->
                        Problem(listOfNotNull(names[error.ruleId], error.message).joinToString(" · "))
                    }
                    LedgerSection("阅读显示")
                    ReadText(output.displayText)
                    LedgerSection("模型上下文")
                    if (output.persistedText == output.displayText) LedgerNote("与阅读显示相同")
                    else ReadText(output.persistedText)
                    if (output.extractedItems.isNotEmpty()) LedgerSection("提取结果 · ${output.extractedItems.size}")
                }
                itemsIndexed(output.extractedItems) { i, entry ->
                    LedgerNote("${i + 1}. ${entry.ruleName}")
                    ReadText(entry.value)
                }
                if (hits.isNotEmpty()) {
                    item { LedgerSection("逐条匹配") }
                    itemsIndexed(hits.entries.toList()) { index, hit ->
                        LedgerRow("${index + 1}. ${names[hit.key].orEmpty()}", if (hit.value > 0) "命中 ${hit.value} 次" else "未匹配")
                    }
                }
            }
        }
    }
}
