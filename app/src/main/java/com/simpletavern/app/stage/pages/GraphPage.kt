package com.simpletavern.app.stage.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.window.Dialog
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.ui.Glyph
import com.simpletavern.app.ui.IconAction
import com.simpletavern.app.ui.Line
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.math.roundToInt

@Composable
internal fun GraphEntry(
    core: SimpleTavernCore, chatId: String, reserveSpace: Boolean = false, onOpen: () -> Unit,
) {
    key(core, chatId) { GraphEntryBody(core, chatId, reserveSpace, onOpen) }
}

@Composable
private fun GraphEntryBody(core: SimpleTavernCore, chatId: String, reserveSpace: Boolean, onOpen: () -> Unit) {
    val summary = remember { core.observeGraphSummary(chatId).catch { emit(null) } }
    val data by summary.collectAsStateWithLifecycle(initialValue = null)
    val s = data
    if (!reserveSpace && (s == null || !s.roleEnabled && !s.readOnly && s.entities == 0)) return
    var confirming by remember { mutableStateOf<Boolean?>(null) }
    val status = when {
        s == null -> "查看实体与关系"
        s.readOnly -> "只读 · ${s.entities} 个实体"
        !s.roleEnabled -> "状态未启用 · ${s.entities} 个实体"
        !s.enabled -> "已关闭 · ${s.entities} 个实体"
        s.entities == 0 -> "已开启 · 暂无实体"
        else -> "${s.entities} 个实体 · ${s.relations} 条关系"
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button, onClick = onOpen)
            .heightIn(min = 64.dp).padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Glyph(R.drawable.ic_graph, Ledger.accent, 19)
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BasicText("知识图谱", style = Ledger.body)
                    Glyph(R.drawable.ic_chevron_right, size = 16)
                }
                BasicText(status, style = Ledger.note)
            }
        }
        if (s != null && s.roleEnabled && !s.readOnly) {
            Box(Modifier.clip(RoundedCornerShape(14.dp))
                .toggleable(s.enabled, role = Role.Switch) { confirming = it }
                .semantics { contentDescription = "本会话知识图谱" }
                .heightIn(min = 48.dp).padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
                SettingSwitch(s.enabled)
            }
        }
    }
    confirming?.let { next -> GraphSwitchDialog(core, chatId, next) { confirming = null } }
}

@Composable
private fun GraphSwitchDialog(core: SimpleTavernCore, chatId: String, next: Boolean, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var expected by remember { mutableStateOf<GraphSnapshot?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(chatId, next) {
        try {
            val data = core.loadGraph(chatId)
            if (!data.panel.enabled || data.panel.readOnly || data.enabled == next) problem = "开关已变化，请关闭后核对。"
            else expected = data
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { problem = "无法读取此会话的图谱设置。" }
    }
    Dialog(onDismissRequest = { if (!busy) close() }) {
        Column(Modifier.fillMaxWidth().background(Ledger.panel, RoundedCornerShape(16.dp))
            .verticalScroll(rememberScrollState()).padding(20.dp)) {
            BasicText(if (next) "开启知识图谱？" else "关闭知识图谱？", style = Ledger.title)
            LedgerNote(if (next) "发送消息时会使用本会话的图谱。回复后可能自动调用模型维护图谱，产生额外费用。"
                else "保留本会话的实体和关系。发送消息时不再使用图谱，也不再自动维护图谱。")
            problem?.let { BasicText(it, style = Ledger.error) }
            val initial = expected
            LedgerButtons {
                LedgerButton(if (next) "确认开启" else "确认关闭", selected = true, enabled = !busy && initial != null && problem == null) {
                    if (initial != null && !busy) {
                        busy = true
                        scope.launch {
                            try {
                                core.saveGraphSettings(initial, initial.settings.copy(enabled = next))
                                close()
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { problem = "未能更改图谱开关，请关闭后核对最新设置。" }
                            finally { busy = false }
                        }
                    }
                }
                LedgerButton("取消", enabled = !busy, onClick = close)
            }
        }
    }
}

@Composable
internal fun GraphPage(d: GraphDraft) {
    val owner = LocalLifecycleOwner.current
    val generation = d.generation
    LaunchedEffect(d, generation, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { d.observe(generation) }
    }
    val focus = LocalFocusManager.current
    LaunchedEffect(d.mode, d.tab, d.trail) { focus.clearFocus() }
    val entities = rememberLazyListState()
    val links = rememberLazyListState()
    val current = d.read
    if (current == null || (d.failure != null && d.mode == GraphPageMode.BROWSE)) {
        LedgerPage("知识图谱", null, d::close) {
            LedgerNote(d.failure ?: "正在读取图谱…")
            if (d.failure != null) LedgerButton("重新读取", onClick = d::retry)
        }
        return
    }
    when (d.mode) {
        GraphPageMode.EDIT -> GraphEditor(checkNotNull(d.origin).graph, checkNotNull(d.edit), d.busy,
            if (d.stale) "会话或配置已变化，已保留草稿，请核对后重新打开。" else d.problem,
            d::back, d::saveGraph, blocked = d.stale)
        GraphPageMode.BROWSE -> when (val destination = d.trail.lastOrNull()) {
            null -> GraphHome(d, current, entities, links)
            is GraphLocation.Node -> key(destination) { EntityDetails(d, current, destination.id) }
            is GraphLocation.Link -> key(destination) { RelationDetails(d, current, destination.edge) }
        }
        GraphPageMode.SETTINGS, GraphPageMode.PREVIEW, GraphPageMode.CLEAR -> GraphPreferences(d, current)
        else -> GraphActivity(d, current)
    }
}

@Composable
private fun GraphHome(d: GraphDraft, data: GraphRead, entities: LazyListState, links: LazyListState) {
    val index = data.index
    val map = d.tab == GraphTab.MAP
    val edges = d.tab == GraphTab.RELATIONS
    val canAdd = data.editable && (!edges || index.entities.isNotEmpty())
    LedgerPage("知识图谱", data.subtitle, d::close, scrollContent = false, pageWidth = if (map) 1280.dp else 720.dp) {
        Row(Modifier.fillMaxWidth().selectableGroup(), verticalAlignment = Alignment.CenterVertically) {
            GraphTab.entries.forEach { tab ->
                val selected = tab == d.tab
                Box(Modifier.weight(1f).selectable(selected, role = Role.Tab) { d.tab = tab }.heightIn(min = 48.dp),
                    contentAlignment = Alignment.Center) {
                    BasicText(tab.label, style = if (selected) Ledger.section else Ledger.body.copy(color = Ledger.muted))
                    Spacer(Modifier.align(Alignment.BottomCenter).width(28.dp).height(2.dp)
                        .background(if (selected) Ledger.accent else Color.Transparent))
                }
            }
            if (canAdd) IconAction(R.drawable.ic_plus, if (edges) "新增关系" else "新增实体", Ledger.accent) {
                d.startEdit(if (edges) GraphEdit.Relation() else GraphEdit.Entity())
            }
            IconAction(R.drawable.ic_settings, "图谱设置", Ledger.accent, d::settings)
        }
        GraphRule()
        Spacer(Modifier.height(8.dp))
        if (data.result.panel.running) {
            LedgerRow("正在维护 · 查看进度", onClick = d::tasks)
        }
        when {
            index.entities.isEmpty() -> {
                LazyColumn(Modifier.fillMaxSize()) {
                    item {
                        LedgerSection("还没有实体")
                        if (data.editable) {
                            LedgerNote("先添加人物、地点或物品，再用关系把它们连起来。也可以从会话消息生成图谱。")
                            LedgerButtons {
                                LedgerButton("添加实体", selected = true) { d.startEdit(GraphEdit.Entity()) }
                                if (data.result.enabled) LedgerButton("更新图谱", onClick = d::tasks)
                            }
                        } else LedgerNote(if (data.result.panel.readOnly) "这份导入会话仅供查看。" else "请先启用会话状态。")
                    }
                }
            }
            map -> NetworkPanel(d, data)
            else -> GraphDirectory(d, data, if (edges) links else entities, edges)
        }
    }
}

@Composable
private fun GraphDirectory(d: GraphDraft, data: GraphRead, scroll: LazyListState, edges: Boolean) {
    val index = data.index
    val query = if (edges) d.relationQuery else d.query
    val type = if (edges) null else d.filter
    val scope = rememberCoroutineScope()
    fun first() { if (scroll.canScrollBackward) scope.launch { scroll.scrollToItem(0) } }
    BookSearch(query, if (edges) "搜索实体、谓语或文字客体" else "搜索名称、类型或属性") {
        if (edges) d.relationQuery = it else d.query = it
        first()
    }
    val term = query.trim()
    val results = key(index, type, term, edges) {
        val cached = remember { index.cached(term, type, edges) }
        produceState<List<Int>?>(cached) {
            if (cached == null) {
                if (term.isNotEmpty()) delay(120)
                value = index.search(term, type, edges)
            }
        }
    }.value
    BookRows(Modifier.fillMaxSize(), scroll, gap = 0) {
        if (!edges && index.types.size > 1) item(key = "types") {
            LazyRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                val types = listOf(null) + index.types
                items(types) { value ->
                    val picked = type == value
                    Box(Modifier.selectable(picked, role = Role.RadioButton) { d.filter = value; first() }
                        .heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                        BasicText(value ?: "全部", style = if (picked) Ledger.action else Ledger.label,
                            modifier = Modifier.background(if (picked) Ledger.highlight else Color.Transparent,
                                RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 6.dp))
                    }
                }
            }
        }
        if (results == null) {
            if (term.isNotEmpty()) item { LedgerNote("正在查找…") }
        } else if (results.isEmpty()) item {
            if (edges && index.edges.isEmpty()) {
                LedgerSection("还没有关系")
                LedgerNote("选择一个主体，说明它与另一实体或一段文字的关系。")
                if (data.editable) LedgerButton("添加关系", selected = true) { d.startEdit(GraphEdit.Relation()) }
            } else LedgerNote("没有匹配的内容")
        } else {
            if (type != null || term.isNotEmpty()) item { LedgerNote("找到 ${results.size} 项") }
            if (edges) items(results, key = { "edge:$it" }) { i ->
                LinkLine(index, index.graph.relations[i], null, d)
            } else items(results, key = { "node:$it:${index.entities[it].id}" }) { i ->
                val entity = index.entities[i]
                EntityLine(entity, index.count(entity.id), { d.visit(GraphLocation.Node(entity.id)) }, { d.locate(entity.id) })
                GraphRule()
            }
        }
    }
}

@Composable
private fun GraphRule() = Spacer(Modifier.fillMaxWidth().height(1.dp).background(Ledger.rule))

@Composable
private fun EntityLine(entity: KgEntity, count: Int, open: () -> Unit, locate: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button, onClick = open)
            .heightIn(min = 66.dp).padding(vertical = 8.dp, horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            BasicText(entity.type, style = Ledger.label.copy(color = Ledger.accent),
                modifier = Modifier.background(Ledger.highlight, RoundedCornerShape(8.dp)).padding(8.dp, 6.dp))
            Column(Modifier.weight(1f)) {
                Line(entity.name, Ledger.body.copy(fontWeight = FontWeight.Medium))
                val info = entity.properties.entries.firstOrNull()?.let { " · ${it.key} ${it.value.take(64)}" }.orEmpty()
                Line("$count 条关系$info", Ledger.note)
            }
            if (locate == null) Glyph(R.drawable.ic_chevron_right, size = 16)
        }
        if (locate != null) IconAction(R.drawable.ic_graph, "在图谱中定位${entity.name}（${entity.type}）", action = locate)
    }
}

@Composable
private fun NetworkPanel(d: GraphDraft, data: GraphRead) {
    val index = data.index
    val selected = d.selection?.let(index.byId::get)
    BoxWithConstraints(Modifier.fillMaxSize().padding(bottom = 8.dp)) {
        val sideWidth = if (maxWidth >= 780.dp) 276.dp else 208.dp
        val wide = maxWidth >= 780.dp || (maxWidth >= 570.dp && maxHeight < 290.dp)
        val diagram: @Composable (Modifier) -> Unit = {
            GraphNetwork(index.graph, selected?.id, d::select, it.clip(RoundedCornerShape(14.dp)))
        }
        val details: @Composable () -> Unit = {
            if (selected == null) LedgerNote("轻点实体查看关联，双指缩放图谱。")
            else EntityLine(selected, index.count(selected.id), { d.visit(GraphLocation.Node(selected.id)) })
        }
        if (wide) Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            diagram(Modifier.weight(1f))
            LazyColumn(Modifier.width(sideWidth)) {
                item { details() }
                if (selected != null) {
                    val related = (index.outgoing[selected.id].orEmpty() + index.incoming[selected.id].orEmpty()).distinct()
                    items(related) { LinkLine(index, index.graph.relations[it], selected.id, d) }
                }
            }
        } else Column(Modifier.fillMaxSize()) {
            diagram(Modifier.weight(1f))
            details()
        }
    }
}

@Composable
private fun LinkLine(index: GraphIndex, link: KgRelation, anchor: String?, d: GraphDraft) {
    val from = index.byId[link.subject] ?: return
    val to = index.byId[link.`object`]
    val literal = if (to == null) "文字" else to.type
    val direction = when (anchor) {
        link.subject -> "出边"
        to?.id -> if (anchor == null) null else "入边"
        else -> null
    }
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
        .clickable(role = Role.Button) { d.visit(GraphLocation.Link(link)) }
        .heightIn(min = 64.dp).padding(horizontal = 6.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            BasicText("${from.name}  →  ${to?.name ?: link.`object`}", style = Ledger.body,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            val prefix = direction?.let { "$it · " }.orEmpty()
            BasicText("$prefix${from.type} · ${link.predicate} · $literal", style = Ledger.action,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Glyph(R.drawable.ic_chevron_right, size = 16)
    }
    GraphRule()
}

@Composable
private fun EntityDetails(d: GraphDraft, data: GraphRead, id: String) {
    val index = data.index
    val entity = index.byId[id]
    LedgerPage("实体详情", entity?.type, d::back, scrollContent = false) {
        if (entity == null) {
            LedgerNote("实体已移除，请返回重新选择。")
            return@LedgerPage
        }
        BookRows(Modifier.fillMaxSize(), gap = 0) {
            item {
                SelectionContainer { BasicText(entity.name, style = Ledger.title) }
                LedgerButtons {
                    LedgerButton("图谱定位", selected = true) { d.locate(id) }
                    if (data.editable) {
                        LedgerButton("编辑实体") { d.startEdit(GraphEdit.Entity(id)) }
                        LedgerButton("新增关系") { d.startEdit(GraphEdit.Relation(subjectId = id)) }
                    }
                }
            }
            if (entity.properties.isNotEmpty()) {
                item { LedgerSection("属性 · ${entity.properties.size}") }
                items(entity.properties.toList()) { (name, value) ->
                    SelectionContainer {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 5.dp, vertical = 9.dp)) {
                            BasicText(name, style = Ledger.label)
                            BasicText(value.ifBlank { "（空）" }, style = Ledger.body)
                        }
                    }
                    GraphRule()
                }
            }
            val outbound = index.outgoing[id].orEmpty()
            val inbound = index.incoming[id].orEmpty()
            if (outbound.isEmpty() && inbound.isEmpty()) item { LedgerNote("这个实体还没有关系。") }
            if (outbound.isNotEmpty()) {
                item { LedgerSection("从这里出发 · ${outbound.size}") }
                items(outbound) { LinkLine(index, index.graph.relations[it], id, d) }
            }
            if (inbound.isNotEmpty()) {
                item { LedgerSection("指向这里 · ${inbound.size}") }
                items(inbound) { LinkLine(index, index.graph.relations[it], id, d) }
            }
        }
    }
}

@Composable
private fun RelationDetails(d: GraphDraft, data: GraphRead, link: KgRelation) {
    val index = data.index
    val at = remember(index, link) { index.graph.relations.indexOf(link) }
    val from = index.byId[link.subject]
    val to = index.byId[link.`object`]
    LedgerPage("关系详情", null, d::back) {
        if (at < 0 || from == null || at !in index.edges) {
            LedgerNote("这条关系已变化，请返回重新选择。")
            return@LedgerPage
        }
        LedgerSection("主体")
        EntityLine(from, index.count(from.id), { d.visit(GraphLocation.Node(from.id)) })
        LedgerSection("谓语")
        SelectionContainer { BasicText(link.predicate, Modifier.padding(6.dp), style = Ledger.body) }
        LedgerSection(if (to != null) "客体" else "文字客体")
        if (to != null) EntityLine(to, index.count(to.id), { d.visit(GraphLocation.Node(to.id)) })
        else SelectionContainer { BasicText(link.`object`, Modifier.padding(6.dp), style = Ledger.body) }
        if (link.confidence.isFinite()) LedgerNote("置信度 ${(link.confidence * 100).roundToInt()}%")
        LedgerButtons {
            LedgerButton("图谱定位") { d.locate(from.id) }
            if (data.editable) LedgerButton("编辑关系", selected = true) { d.startEdit(GraphEdit.Relation(index = at)) }
        }
    }
}
