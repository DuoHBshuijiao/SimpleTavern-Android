package com.simpletavern.app.stage.pages

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.ui.Glyph
import com.simpletavern.app.ui.IconAction
import com.simpletavern.app.ui.Line
import com.simpletavern.core.model.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*

private val stateTime = DateTimeFormatter.ofPattern("MM-dd HH:mm")
private fun String?.asStateTime() = runCatching {
    stateTime.format(Instant.parse(this).atZone(ZoneId.systemDefault()))
}.getOrNull()

private fun modeName(mode: String) = when (mode) {
    "regex" -> "正则提取"
    "directive" -> "指令更新"
    else -> "未知模式"
}

@Composable
internal fun StatePanel(d: StatePanelDraft, onGraph: () -> Unit, onRules: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val generation = d.attempt
    LaunchedEffect(d, lifecycle, generation) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { d.observe(generation) }
    }
    val position = rememberLazyListState()
    val focus = LocalFocusManager.current
    LaunchedEffect(d.screen, d.editingDirective) {
        if (!d.editingDirective && d.screen == StateScreen.PANEL) focus.clearFocus()
    }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterEnd) {
        // Leave the conversation visible on tablets, without making the form too narrow for large type.
        val wide = maxWidth >= 850.dp && maxHeight >= 480.dp && LocalDensity.current.fontScale < 1.5f
        if (wide) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .28f)).clickable(
                remember { MutableInteractionSource() }, indication = null,
            ) { if (d.screen == StateScreen.PANEL && !d.dirty) d.close() }.clearAndSetSemantics { })
        }
        Box(if (wide) Modifier.width(510.dp).fillMaxHeight() else Modifier.fillMaxSize()) {
            val latest = d.latest
            val active = d.editing ?: latest.data
            when {
                d.screen == StateScreen.ACTIVITY || d.screen == StateScreen.UPDATE ->
                    StateActivityPage(d.core, d.chatId, requestUpdate = d.screen == StateScreen.UPDATE, onClose = d::back)
                active == null -> LedgerPage("会话状态", d.title, d::close) {
                    LedgerNote(latest.message ?: "正在读取…")
                    if (latest.message != null) LedgerButton("重新读取", onClick = d::retry)
                }
                d.screen == StateScreen.OPTIONS -> UpdateOptions(d, active, onRules)
                d.screen == StateScreen.TABLES -> StateTablesEditor(
                    "编辑会话状态", d.staged ?: active.tables, d::back, d::apply,
                    subtitle = "仅此会话 · 应用后在列表保存", draftKey = "session:${d.chatId}",
                )
                d.screen == StateScreen.CELL -> CellDetail(d, active)
                else -> StateOverview(d, active, latest.data, position, onGraph)
            }
        }
    }
}

@Composable
private fun StateOverview(
    d: StatePanelDraft, snapshot: MvuPanelSnapshot, latest: MvuPanelSnapshot?, position: LazyListState, onGraph: () -> Unit,
) {
    val tables = d.staged ?: snapshot.tables
    val index = d.table.coerceIn(0, tables.lastIndex.coerceAtLeast(0))
    val table = tables.getOrNull(index)
    val changed = latest != null && (latest.version != snapshot.version || latest.revision != snapshot.revision)
    val status = when {
        d.busy -> "正在保存…"
        d.dirty -> "未保存 · 基于版本 ${snapshot.version}"
        else -> d.title.ifBlank { snapshot.ownerName }
    }
    val jobs = rememberCoroutineScope()
    var highlight by remember { mutableStateOf<StateCell?>(null) }
    var moved by remember { mutableStateOf(false) }
    LaunchedEffect(d.focus, table, d.searching) {
        val target = d.focus ?: return@LaunchedEffect
        if (d.searching) return@LaunchedEffect
        if (table != null && snapshot.version == target.version && target.row in table.rows.indices &&
            target.column in table.columns.indices) {
            val offset = target.row * table.columns.size + target.column
            // The first item is always the table switcher. Skip long stretches without composing intervening rows.
            if (position.layoutInfo.visibleItemsInfo.none { it.index == offset + 1 &&
                    it.offset >= 0 && it.offset + it.size <= position.layoutInfo.viewportEndOffset }) {
                position.scrollToItem(offset + 1)
            }
            highlight = target
        } else moved = true
        d.clearTarget()
    }
    val awayFromStart by remember(position) { derivedStateOf { position.firstVisibleItemIndex > 0 } }
    LedgerPage(if (d.searching) "搜索状态" else "会话状态", status,
        onClose = { if (d.searching) d.searching = false else d.close() }, dirty = d.dirty && !d.busy,
        onSave = if (d.dirty && !d.searching) d::save else null, scrollContent = false) {
        if (d.searching) {
            StateLookup(d, tables, snapshot.version)
            return@LedgerPage
        }
        val problem = d.problem ?: if (changed && d.dirty) "已有新版本，当前仍显示你的草稿。" else null
        if (problem != null) ProblemWithReload(d, problem)
        if (moved) LedgerNote("状态已变化，请在新版本中查找。")
        if (table == null) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 32.dp)) {
                OverviewActions(d, snapshot, latest?.running == true, onGraph)
                LedgerSection(if (d.dirty) "将清空所有会话表格" else "暂无状态表")
                if (snapshot.branched && !d.dirty && snapshot.state == null) {
                    LedgerNote("从指定消息分叉时，不会带入来源会话的当前状态。")
                }
                LedgerNote(when {
                    d.dirty -> "保存后仅清空这个会话的状态表。角色初始表和情景记忆不会改变。"
                    snapshot.readOnly -> "此导入会话以只读方式保留状态。"
                    snapshot.enabled -> "可以手动创建表格，或在工作日志中查看更新进度。"
                    snapshot.isGroup -> "可在「群聊成员与设置」中启用状态维护，并选择锚点与模板成员。"
                    else -> "可在角色卡中启用状态维护并配置初始表。初始表只在新建会话时写入。"
                })
                if (!snapshot.readOnly) LedgerButton("新建状态表", selected = true, enabled = !d.busy) {
                    d.open(StateScreen.TABLES, snapshot)
                }
            }
        } else {
            val columns = table.columns.size.coerceAtLeast(1)
            if (awayFromStart) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).clickable(role = Role.Button, onClickLabel = "回到表格顶部") {
                        jobs.launch { position.scrollToItem(0) }
                    }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.rotate(180f)) { Glyph(R.drawable.ic_arrow_down, Ledger.accent, 18) }
                        Line(table.name, Ledger.action, Modifier.weight(1f).padding(horizontal = 8.dp))
                    }
                    IconAction(R.drawable.ic_search, "搜索全部状态表") { d.searching = true }
                }
                Spacer(Modifier.fillMaxWidth().height(1.dp).background(Ledger.rule))
            }
            LazyColumn(Modifier.fillMaxWidth().weight(1f), position, contentPadding = PaddingValues(bottom = 32.dp)) {
                item {
                    OverviewActions(d, snapshot, latest?.running == true, onGraph)
                    StateTableTabs(tables, index, snapshot.readOnly, onSelect = { selected ->
                        d.table = selected
                        highlight = null
                        jobs.launch { position.scrollToItem(0) }
                    }, onEdit = { d.open(StateScreen.TABLES, snapshot) })
                    if (table.rows.isEmpty()) LedgerNote(if (snapshot.readOnly) "这张表还没有记录。" else "这张表还没有记录，点「编辑表格」添加。")
                    else if (table.columns.isEmpty()) LedgerNote("这张表还没有列。")
                }
                items(table.rows.size * columns) { i ->
                    val row = i / columns
                    val col = i % columns
                    val entry = table.rows[row]
                    if (col == 0) Row(Modifier.fillMaxWidth().padding(start = 5.dp, end = 5.dp, top = 18.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        BasicText(entry.field, Modifier.weight(1f).semantics { heading() },
                            style = Ledger.section, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        BasicText("${row + 1} / ${table.rows.size}", style = Ledger.note)
                    }
                    if (table.columns.isNotEmpty()) {
                        val key = table.columns[col]
                        val address = StateCell(snapshot.version, index, row, col)
                        StateEntry(key, entry.cells[key].orEmpty(), address == highlight) {
                            d.open(StateScreen.CELL, snapshot, address)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OverviewActions(d: StatePanelDraft, snapshot: MvuPanelSnapshot, running: Boolean, onGraph: () -> Unit) {
    val time = snapshot.state?.updatedAt.asStateTime()
    val mode = when {
        running -> "正在更新"
        snapshot.readOnly -> "只读"
        !snapshot.enabled -> "自动更新已关闭"
        else -> modeName(snapshot.mode)
    }
    val description = listOfNotNull(mode, "版本 ${snapshot.version}".takeIf { snapshot.state != null }, time)
        .joinToString(" · ")
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(
        enabled = !d.dirty && !d.busy && !snapshot.readOnly, role = Role.Button, onClickLabel = "设置更新方式",
    ) { d.open(StateScreen.OPTIONS, snapshot) }.heightIn(min = 54.dp).padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            val origin = if (snapshot.readOnly) "导入会话" else if (snapshot.isGroup) "群聊模板 · ${snapshot.templateName}" else "角色 · ${snapshot.ownerName}"
            BasicText(origin, style = Ledger.body.copy(fontWeight = FontWeight.Medium), maxLines = 2, overflow = TextOverflow.Ellipsis)
            BasicText(description, Modifier.padding(top = 2.dp), style = Ledger.note)
        }
        if (!d.dirty && !snapshot.readOnly) {
            BasicText("更新设置", style = Ledger.action)
            Glyph(R.drawable.ic_chevron_right, Ledger.accent, 16)
        }
    }
    if (d.dirty) {
        LedgerNote("保存后只修改本会话，不会改动角色初始表。")
    } else {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                LedgerButtons {
                    if (snapshot.enabled && !running) LedgerButton("更新状态", selected = true) {
                        d.open(StateScreen.UPDATE, snapshot)
                    }
                    LedgerButton(if (running) "查看进度" else "工作日志") { d.open(StateScreen.ACTIVITY, snapshot) }
                }
            }
            if (snapshot.tables.isNotEmpty()) {
                IconAction(R.drawable.ic_search, "搜索全部状态表") { d.searching = true }
            }
        }
        if (snapshot.enabled || snapshot.readOnly) GraphEntry(d.core, d.chatId, reserveSpace = true, onOpen = onGraph)
    }
}

@Composable
private fun StateTableTabs(tables: List<StatusTableDef>, selected: Int, readOnly: Boolean, onSelect: (Int) -> Unit, onEdit: () -> Unit) {
    val position = rememberLazyListState(selected)
    LaunchedEffect(selected) {
        val layout = position.layoutInfo
        val chosen = layout.visibleItemsInfo.find { it.index == selected }
        if (chosen == null || chosen.offset < 0 || chosen.offset + chosen.size > layout.viewportEndOffset) {
            position.scrollToItem(selected)
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        LazyRow(Modifier.weight(1f), state = position) {
            items(tables.size) { i ->
                val active = i == selected
                Column(Modifier.widthIn(max = 204.dp).clickable(role = Role.Tab) { onSelect(i) }
                    .semantics { this.selected = active }, horizontalAlignment = Alignment.Start) {
                    Box(Modifier.heightIn(min = 48.dp).padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                        Line(tables[i].name, if (active) Ledger.section else Ledger.body.copy(color = Ledger.muted))
                    }
                    Box(Modifier.width(36.dp).height(2.dp).padding(start = 10.dp)
                        .background(if (active) Ledger.accent else Color.Transparent))
                }
            }
        }
        if (!readOnly) Box(Modifier.clickable(role = Role.Button, onClick = onEdit).heightIn(min = 48.dp)
            .padding(horizontal = 5.dp), contentAlignment = Alignment.Center) {
            BasicText("编辑表格", style = Ledger.action)
        }
    }
    Spacer(Modifier.fillMaxWidth().height(1.dp).background(Ledger.rule))
}

@Composable
private fun StateEntry(label: String, value: String, focus: Boolean, onClick: () -> Unit) {
    val glow = remember { Animatable(if (focus) 1f else 0f) }
    LaunchedEffect(focus) {
        if (focus) {
            glow.snapTo(1f)
            delay(850)
            glow.animateTo(0f, tween(320))
        } else glow.snapTo(0f)
    }
    val accent = Ledger.highlight
    val large = LocalDensity.current.fontScale >= 1.3f
    val text = value.ifBlank { "（空）" }
    val shape = RoundedCornerShape(9.dp)
    Row(Modifier.fillMaxWidth().background(accent.copy(alpha = accent.alpha * glow.value), shape)
        .clip(shape).clickable(role = Role.Button, onClickLabel = "查看状态值", onClick = onClick)
        .heightIn(min = 50.dp).padding(start = 6.dp, end = 2.dp, top = 9.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically) {
        val valueStyle = if (value.isBlank()) Ledger.note else Ledger.body
        if (large) Column(Modifier.weight(1f)) {
            BasicText(label, style = Ledger.label, maxLines = 2, overflow = TextOverflow.Ellipsis)
            BasicText(text, style = valueStyle, maxLines = 4, overflow = TextOverflow.Ellipsis)
        } else Row(Modifier.weight(1f), verticalAlignment = Alignment.Top) {
            BasicText(label, Modifier.weight(.33f).padding(top = 2.dp, end = 8.dp), style = Ledger.note,
                maxLines = 3, overflow = TextOverflow.Ellipsis)
            BasicText(text, Modifier.weight(.67f), style = valueStyle, maxLines = 4, overflow = TextOverflow.Ellipsis)
        }
        Glyph(R.drawable.ic_chevron_right, size = 16)
    }
    Spacer(Modifier.fillMaxWidth().height(1.dp).background(Ledger.rule))
}

@Composable
private fun CellDetail(d: StatePanelDraft, snapshot: MvuPanelSnapshot) {
    val address = checkNotNull(d.cell)
    val tables = d.staged ?: snapshot.tables
    val table = tables[address.table]
    val row = table.rows[address.row]
    val column = table.columns[address.column]
    val value = row.cells[column].orEmpty()
    var edit by rememberSaveable { mutableStateOf(false) }
    if (edit) {
        FullEditor(column, value, onDone = {
            if (it == value) d.back() else d.apply(tables.change(address, it))
        }, onClose = { edit = false; d.text = null }, saveLabel = "应用", restored = d.text, onField = { d.text = it })
        return
    }
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    LedgerPage("状态值", table.name, d::back) {
        SelectionContainer {
            Column {
                BasicText(row.field, style = Ledger.label, modifier = Modifier.padding(4.dp))
                LedgerSection(column)
                BasicText(value.ifEmpty { "（空）" }, style = Ledger.body, modifier = Modifier.padding(4.dp))
            }
        }
        LedgerButtons {
            if (!snapshot.readOnly) LedgerButton("编辑值") { edit = true }
            if (value.isNotEmpty()) LedgerButton(if (copied) "已复制" else "复制值") {
                clipboard.setText(AnnotatedString(value))
                copied = true
            }
        }
    }
}

@Composable
private fun ProblemWithReload(d: StatePanelDraft, problem: String) {
    var ask by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        BasicText(problem, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, style = Ledger.error)
        LedgerButton("重新读取", enabled = !d.busy) { ask = true }
    }
    if (ask) LedgerConfirm("放弃当前草稿并重新读取？", "放弃草稿", onYes = d::discard, onNo = { ask = false })
}

internal data class StateMatch(val address: StateCell, val path: String, val example: String)

internal suspend fun findStateValues(tables: List<StatusTableDef>, version: Int, query: String): List<StateMatch> =
    withContext(Dispatchers.Default) {
        val term = query.trim()
        if (term.isEmpty()) return@withContext emptyList()
        buildList {
            tables.forEachIndexed { t, table ->
                val inTitle = table.name.contains(term, ignoreCase = true)
                table.rows.forEachIndexed { r, entry ->
                    ensureActive()
                    val inRow = inTitle || entry.field.contains(term, ignoreCase = true)
                    table.columns.forEachIndexed { c, column ->
                        val value = entry.cells[column].orEmpty()
                        if (inRow || column.contains(term, ignoreCase = true) || value.contains(term, ignoreCase = true)) {
                            add(StateMatch(StateCell(version, t, r, c), "${table.name} · ${entry.field} · $column",
                                if (value.isBlank()) "（空）" else SessionSearch.snippet(value, term)))
                        }
                    }
                }
            }
        }
    }

@Composable
private fun ColumnScope.StateLookup(d: StatePanelDraft, tables: List<StatusTableDef>, version: Int) {
    val term = d.query.trim()
    val hits by key(term, version) {
        produceState<List<StateMatch>?>(null, tables) {
            if (term.isNotEmpty()) {
                delay(135)
                value = findStateValues(tables, version, term)
            }
        }
    }
    val result = hits
    BookSearch(d.query, "搜索表名、字段和内容") { d.query = it }
    LedgerNote(when {
        term.isEmpty() -> "查找此会话全部表格中的状态值"
        result == null -> "正在查找…"
        result.isEmpty() -> "没有匹配的状态值"
        else -> "找到 ${result.size} 个状态值"
    })
    if (!result.isNullOrEmpty()) {
        BookRows(Modifier.weight(1f), gap = 0) {
            items(result.size) { index ->
                val match = result[index]
                LedgerRow(match.path, match.example) { d.locate(match.address) }
            }
        }
    }
}

@Composable
private fun UpdateOptions(d: StatePanelDraft, current: MvuPanelSnapshot, onRules: () -> Unit) {
    val options = checkNotNull(d.options)
    if (d.editingDirective) {
        FullEditor("状态更新指令", options.directive.orEmpty(), onDone = {
            d.options = options.copy(directive = it.takeUnless(String::isBlank))
            d.text = null
            d.editingDirective = false
        }, onClose = { d.text = null; d.editingDirective = false },
            restored = d.text, onField = { d.text = it }, saveLabel = "应用")
        return
    }
    val active = options.mode ?: current.inheritedMode
    LedgerPage("更新设置", "仅此会话", d::back, dirty = d.optionsDirty && !d.busy, onSave = d::save) {
        d.problem?.let { ProblemWithReload(d, it) }
        LedgerSection("状态来源")
        if (current.isGroup) {
            LedgerRow("群聊模板 · ${current.templateName}",
                "锚点 · ${current.anchorName ?: "未指定"}\n群主 · ${current.ownerName}")
        } else LedgerRow("角色 · ${current.ownerName}")
        LedgerNote(when {
            !current.enabled && current.isGroup -> "自动更新已关闭。可在群聊成员与设置中开启。"
            !current.enabled -> "自动更新已关闭。可在角色卡中开启。"
            current.mode == "regex" -> "有待处理的正文提取结果时，自动请求模型维护状态。"
            else -> "自动更新已开启，会使用模型维护状态。"
        })
        LedgerSection("更新方式")
        val from = if (current.isGroup) "群聊模板" else "角色"
        listOf(null to "跟随$from", "regex" to "正则提取", "directive" to "指令更新").forEach { (key, label) ->
            val detail = when (key) {
                null -> "当前为${modeName(current.inheritedMode)}"
                "regex" -> "从正文提取指定片段，再交给模型处理"
                else -> "由模型根据消息和指令维护状态"
            }
            LedgerRow(if (key == options.mode) "$label · 已选" else label, detail, picked = key == options.mode) {
                if (!d.busy) d.options = options.copy(mode = key)
            }
        }
        if (active == "regex") {
            LedgerSection("正文正则")
            LedgerRow("管理规则", "独立保存 · 可试运行提取结果", onClick = onRules)
        }
        LedgerSection("状态更新指令")
        LedgerField("会话指令", options.directive.orEmpty(),
            { if (!d.busy) d.options = options.copy(directive = it.takeUnless(String::isBlank)) },
            "留空跟随$from", onExpand = { d.editingDirective = true })
        if (options.directive.isNullOrBlank()) {
            val inherited = current.inheritedDirective
            LedgerNote(if (inherited.isNullOrBlank()) "$from 未设置额外指令" else "沿用$from 的指令")
            if (!inherited.isNullOrBlank()) SelectionContainer {
                BasicText(inherited, Modifier.padding(4.dp), style = Ledger.body)
            }
        } else {
            LedgerButtons {
                LedgerButton("恢复继承指令", enabled = !d.busy) { d.options = options.copy(directive = null) }
            }
        }
        LedgerSection("状态模型")
        LedgerRow(current.model ?: "尚未选择模型",
            listOfNotNull(current.presetName, "在工作日志中查看模型设置").joinToString(" · "))
    }
}
