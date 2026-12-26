package com.simpletavern.app.stage.pages

import android.app.Activity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.viewmodel.compose.viewModel
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.core.model.GraphValidation
import com.simpletavern.core.model.KnowledgeGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun GraphEditor(
    graph: KnowledgeGraph,
    edit: GraphEdit,
    busy: Boolean,
    problem: String?,
    onClose: () -> Unit,
    onSave: (KnowledgeGraph, String?) -> Unit,
    blocked: Boolean = false,
) {
    val sessions: GraphEditSessions = viewModel()
    val draft = remember(graph.chatId, edit) { sessions.open(graph, edit) }
    val activity = LocalContext.current as? Activity
    DisposableEffect(draft) {
        onDispose { if (activity?.isChangingConfigurations != true) sessions.release(draft) }
    }
    key(draft) {
        GraphForm(graph, draft, busy, problem, onClose, onSave, blocked)
    }
}

@Composable
private fun GraphForm(
    graph: KnowledgeGraph,
    draft: GraphEditDraft,
    busy: Boolean,
    problem: String?,
    onClose: () -> Unit,
    onSave: (KnowledgeGraph, String?) -> Unit,
    blocked: Boolean,
) {
    if (draft.missing || draft.ambiguous) {
        LedgerPage(draft.title, null, onClose) {
            LedgerNote(if (draft.ambiguous) "图谱实体 ID 缺失或重复，无法安全修改。" else "这项内容已不存在，请返回图谱重新选择。")
        }
        return
    }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val list = rememberLazyListState()
    val locked by rememberUpdatedState(busy || blocked || draft.graph != graph)
    val commit by rememberUpdatedState(onSave)
    var checking by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf(false) }
    val inProgress = busy || checking
    val stale = blocked || draft.graph != graph
    val issue = when {
        stale && problem != null -> problem
        draft.graph != graph -> "图谱已更新。草稿仍在此页，请核对后关闭并重新打开。"
        stale -> "会话或任务已变化，草稿仍在此页。请核对后关闭并重新打开。"
        else -> draft.issue ?: problem
    }

    fun save(delete: Boolean) {
        if (locked || checking) return
        focus.clearFocus()
        val input = draft.fields
        checking = true
        draft.issue = null
        scope.launch {
            try {
                // The shared validator checks every edge and the encoded size, up to 1 MiB.
                val (next, target) = withContext(Dispatchers.Default) { draft.change(delete, input) }
                if (!locked) commit(next, target)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (error: Exception) {
                draft.issue = error.message ?: "请检查图谱内容。"
            } finally {
                checking = false
            }
        }
    }
    if (draft.deleting) {
        GraphRemoval(draft, inProgress, stale, issue, confirm = { save(true) }, cancel = {
            if (!busy && !checking) { draft.deleting = false; draft.issue = null }
        })
        return
    }
    draft.picker?.let {
        GraphChoice(draft, it, !inProgress && !stale)
        return
    }
    LaunchedEffect(issue) {
        if (issue != null) {
            focus.clearFocus()
            list.scrollToItem(0)
        }
    }
    LedgerPage(draft.title, when {
        inProgress -> "正在保存…"
        draft.graph.version == 0 -> "当前会话"
        else -> "第 ${draft.graph.version} 版"
    },
        onClose = {
            if (!busy && !checking) {
                if (draft.dirty && stale) discard = true else onClose()
            }
        },
        dirty = draft.dirty && !inProgress && !stale, onSave = { save(false) }, scrollContent = false,
    ) {
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 36.dp)) {
            item("issue") { if (issue != null) BasicText(issue, style = Ledger.error) }
            if (draft.edit is GraphEdit.Entity) {
                entityForm(draft, !inProgress && !stale) { index ->
                    focus.clearFocus()
                    scope.launch { list.scrollToItem(index) }
                }
            } else item("relation") {
                RelationForm(draft, !inProgress && !stale)
            }
            if (draft.entity != null || draft.relation != null) item("delete") {
                LedgerSection("删除")
                LedgerButtons {
                    LedgerButton(if (draft.entity != null) "删除实体" else "删除关系",
                        danger = true, enabled = !inProgress && !stale) {
                        focus.clearFocus()
                        draft.issue = null
                        draft.deleting = true
                    }
                }
            }
        }
    }
    if (discard) GraphQuestion("关闭后会丢失当前草稿。", "放弃草稿", onClose) { discard = false }
    draft.removeProperty?.let { property ->
        GraphQuestion("从草稿移除「${property.key.ifBlank { "未命名属性" }}」和它的值？", "确认移除", {
            if (!stale && !inProgress) draft.update(draft.fields.copy(
                properties = draft.fields.properties.filterNot { it.token == property.token }))
            draft.removeProperty = null
        }) { draft.removeProperty = null }
    }
}

private fun LazyListScope.entityForm(draft: GraphEditDraft, enabled: Boolean, jump: (Int) -> Unit) {
    val fields = draft.fields
    item("entity") {
        GraphInput("实体名称", fields.name, enabled) { draft.update(fields.copy(name = it)) }
        LedgerSection("类型")
        val choices = GraphValidation.types + listOfNotNull(draft.entity?.type)
        LedgerButtons {
            for (type in choices) LedgerButton(type.ifBlank { "原类型" }, enabled = enabled, selected = fields.type == type) {
                draft.update(fields.copy(type = type))
            }
        }
        LedgerSection("属性 · ${fields.properties.size}")
        LedgerButtons {
            LedgerButton("添加属性", enabled = enabled && fields.properties.size < 64) {
                draft.update(fields.copy(properties = fields.properties + GraphProperty()))
                jump(2 + fields.properties.size)
            }
        }
        if (fields.properties.isEmpty()) LedgerNote("可添加身份、外观等细节。")
        if (fields.properties.size >= 64) LedgerNote("每个实体最多 64 项属性。")
    }
    itemsIndexed(fields.properties, key = { _, property -> property.token }) { i, property ->
        GraphInput("属性名 ${i + 1}", property.key, enabled) { draft.update(fields.change(property.copy(key = it))) }
        GraphInput("属性值 ${i + 1}", property.value, enabled, multiline = true) { draft.update(fields.change(property.copy(value = it))) }
        LedgerButtons {
            LedgerButton("移除属性 ${i + 1}", danger = true, enabled = enabled) { draft.removeProperty = property }
        }
    }
}

@Composable
private fun RelationForm(draft: GraphEditDraft, enabled: Boolean) {
    val fields = draft.fields
    val focus = LocalFocusManager.current
    fun choose(picker: GraphPicker) {
        if (enabled) {
            focus.clearFocus()
            draft.pick(picker)
        }
    }
    if (draft.available.isEmpty()) LedgerNote("请先新建实体，再从该实体出发建立关系。")
    LedgerRow("选择主体", draft.label(fields.subject) ?: "关系从哪个实体出发？",
        onClick = if (enabled && draft.available.isNotEmpty()) ({ choose(GraphPicker.SUBJECT) }) else null)
    GraphInput("谓语", fields.predicate, enabled, hint = "例如信任、位于") { draft.update(fields.copy(predicate = it)) }
    LedgerSection("客体")
    LedgerButtons {
        LedgerButton("现有实体", selected = !fields.useText, enabled = enabled) { draft.update(fields.copy(useText = false)) }
        LedgerButton("文字", selected = fields.useText, enabled = enabled) { draft.update(fields.copy(useText = true)) }
    }
    if (fields.useText) {
        GraphInput("文字客体", fields.text, enabled, multiline = true, hint = "例如每逢周末") {
            draft.update(fields.copy(text = it))
        }
    } else {
        LedgerRow("选择客体", draft.label(fields.target) ?: "关系指向哪个实体？",
            onClick = if (enabled && draft.available.isNotEmpty()) ({ choose(GraphPicker.OBJECT) }) else null)
    }
    GraphInput("置信度", fields.confidence, enabled, decimal = true) { draft.update(fields.copy(confidence = it)) }
    LedgerNote("填入 0 到 1 之间的数字，越接近 1 越确定。")
}

@Composable
private fun GraphChoice(draft: GraphEditDraft, picker: GraphPicker, enabled: Boolean) {
    val selected = if (picker == GraphPicker.SUBJECT) draft.fields.subject else draft.fields.target
    val found = remember(draft.query) {
        val query = draft.query.trim()
        draft.available.filter { it.name.contains(query, true) || it.type.contains(query, true) || it.id == query }
    }
    LedgerPage(if (picker == GraphPicker.SUBJECT) "选择主体" else "选择客体", "${found.size} 个实体",
        onClose = { draft.pick(null) }, scrollContent = false) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 32.dp)) {
            item {
                if (!enabled) LedgerNote("图谱或设置已变化，请关闭选择并核对草稿。")
                GraphInput("搜索实体", draft.query, enabled, last = true, hint = "输入名称或类型") { draft.query = it }
                Spacer(Modifier.height(10.dp))
            }
            if (found.isEmpty()) item { LedgerNote("没有匹配的实体。") }
            items(found, key = { it.id }) { item ->
                LedgerRow("${item.name} · ${item.type}", picked = item.id == selected,
                    onClick = if (enabled) ({ draft.choose(item.id) }) else null)
            }
        }
    }
}

@Composable
private fun GraphRemoval(draft: GraphEditDraft, busy: Boolean, stale: Boolean, issue: String?,
                         confirm: () -> Unit, cancel: () -> Unit) {
    val entity = draft.entity
    val list = rememberLazyListState()
    LaunchedEffect(issue) { if (issue != null) list.scrollToItem(0) }
    LedgerPage(if (entity == null) "删除关系" else "删除实体", "核对删除范围", cancel, scrollContent = false) {
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 32.dp)) {
            item {
                if (issue != null) BasicText(issue, style = Ledger.error)
                if (entity != null) {
                    BasicText("${entity.name} · ${entity.type}", style = Ledger.body)
                    LedgerNote("将移除该实体和 ${draft.affected.size} 条关联关系，包括它作为主体或客体的关系。")
                } else BasicText(draft.preview(checkNotNull(draft.relation)), style = Ledger.body)
                if (draft.dirty) LedgerNote("删除后本页未保存的修改也会丢失。")
                LedgerNote("确认后立即保存，无法撤销。")
                LedgerButtons {
                    LedgerButton(if (busy) "正在删除…" else "确认删除", danger = true, enabled = !stale && !busy, onClick = confirm)
                    LedgerButton("取消", enabled = !busy, onClick = cancel)
                }
                if (entity != null && draft.affected.isNotEmpty()) LedgerSection("关联关系")
            }
            if (entity != null) items(draft.affected) { edge ->
                LedgerRow(draft.preview(edge), when {
                    edge.subject == entity.id && edge.`object` == entity.id -> "主体和客体"
                    edge.subject == entity.id -> "作为主体"
                    else -> "作为客体"
                })
            }
        }
    }
}

@Composable
private fun GraphQuestion(message: String, yes: String, confirm: () -> Unit, cancel: () -> Unit) {
    Dialog(onDismissRequest = cancel) {
        Column(Modifier.fillMaxWidth().background(Ledger.panel, RoundedCornerShape(12.dp))
            .verticalScroll(rememberScrollState()).padding(18.dp)) {
            LedgerConfirm(message, yes, onYes = confirm, onNo = cancel)
        }
    }
}

@Composable
private fun GraphInput(
    label: String, value: String, enabled: Boolean, multiline: Boolean = false,
    decimal: Boolean = false, last: Boolean = false, hint: String? = null, onChange: (String) -> Unit,
) {
    BasicText(label, Modifier.padding(top = 10.dp, bottom = 6.dp), style = Ledger.label)
    BasicTextField(value, onChange, Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .background(Ledger.field, RoundedCornerShape(10.dp)).padding(12.dp)
        .semantics { contentDescription = label },
        enabled = enabled, textStyle = Ledger.body, cursorBrush = SolidColor(Ledger.ink),
        keyboardOptions = KeyboardOptions(
            keyboardType = if (decimal) KeyboardType.Decimal else KeyboardType.Text,
            imeAction = if (multiline) ImeAction.Default else if (decimal || last) ImeAction.Done else ImeAction.Next,
        ), singleLine = !multiline, maxLines = if (multiline) 8 else 1,
        decorationBox = { inner ->
            Box {
                if (value.isEmpty() && hint != null) BasicText(hint, style = Ledger.body.copy(color = Ledger.muted))
                inner()
            }
        })
}
