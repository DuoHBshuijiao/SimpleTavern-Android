package com.simpletavern.app.stage.pages

import android.app.Activity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.viewmodel.compose.viewModel
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.core.model.StatusTableDef
import kotlinx.coroutines.launch

/** Apply hands a draft back to the calling page. Only the caller's Save writes to storage. */
@Composable
internal fun StateTablesEditor(
    title: String,
    initial: List<StatusTableDef>,
    onClose: () -> Unit,
    onDone: (List<StatusTableDef>) -> Unit,
    subtitle: String? = null,
    saveLabel: String = "应用",
    draftKey: String = title,
) {
    TableEditor(title, initial, null, draftKey, subtitle, saveLabel, onClose) { onDone(it.definitions()) }
}

@Composable
internal fun InitialTablesEditor(
    initial: List<StatusTableDef>,
    raw: String?,
    draftKey: String,
    onClose: () -> Unit,
    onDone: (String?) -> Unit,
) {
    TableEditor("初始状态栏", initial, raw, draftKey, "应用后需保存角色卡", "应用", onClose) {
        onDone(it.initialJson())
    }
}

private class Removal(val message: String, val apply: () -> Unit)

@Composable
private fun TableEditor(
    title: String,
    initial: List<StatusTableDef>,
    raw: String?,
    draftKey: String,
    subtitle: String?,
    saveLabel: String,
    onClose: () -> Unit,
    onDone: (List<StateTableDraft>) -> Unit,
) {
    val sessions: StateTableEdits = viewModel()
    val opened = remember(draftKey, initial, raw) { runCatching { sessions.open(draftKey, initial, raw) } }
    val draft = opened.getOrNull()
    if (draft == null) {
        LedgerPage(title, null, onClose) {
            BasicText(opened.exceptionOrNull()?.message ?: "无法读取表格", style = Ledger.error)
            LedgerNote("原表格已保留，请检查数据后再编辑。")
        }
        return
    }

    val activity = LocalContext.current as? Activity
    DisposableEffect(draft) {
        onDispose { if (activity?.isChangingConfigurations != true) sessions.close(draft) }
    }
    val list = rememberLazyListState()
    val jobs = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var removal by remember(draft) { mutableStateOf<Removal?>(null) }
    fun jump(index: Int = 0) {
        focus.clearFocus()
        jobs.launch { list.scrollToItem(index) }
    }
    fun addTable() {
        draft.add()
        jump()
    }
    fun applyDraft() {
        try {
            onDone(draft.tables)
        } catch (problem: Exception) {
            draft.error = problem.message ?: "请检查表格内容"
            jump()
        }
    }
    LedgerPage(title, subtitle, onClose, dirty = draft.dirty, onSave = ::applyDraft, saveLabel = saveLabel, scrollContent = false) {
        val selected = draft.selected
        val table = draft.tables.getOrNull(selected)
        val canAdd = draft.tables.size < 32
        LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = 36.dp)) {
            item("head") {
                draft.error?.let { BasicText(it, style = Ledger.error) }
                when {
                    table == null -> {
                        LedgerNote("还没有状态表。新建一张表，给每列命名，再逐行填写内容。")
                        LedgerButtons { LedgerButton("新建表格", selected = true, onClick = ::addTable) }
                    }
                    draft.choosing -> {
                        LedgerButtons {
                            LedgerButton("新建表格", selected = true, enabled = canAdd, onClick = ::addTable)
                            LedgerButton("取消") { draft.choosing = false; jump() }
                        }
                        LedgerSection("全部表格 · ${draft.tables.size}")
                    }
                    draft.editingColumns -> {
                        LedgerButtons {
                            LedgerButton("查看数据行") { draft.editingColumns = false; jump() }
                            LedgerButton("添加列", enabled = table.columns.size < 32 && draft.gridSize + table.rows.size <= 5000) {
                                draft.replace(table.addColumn())
                                jump(1 + table.columns.size)
                            }
                        }
                        when {
                            table.columns.size >= 32 -> LedgerNote("每张表最多 32 列。")
                            draft.gridSize + table.rows.size > 5000 -> LedgerNote("添加列后将超过 5000 个单元格。")
                        }
                        StateField("表格名称", table.name) { draft.replace(table.copy(name = it)) }
                        LedgerSection("列名 · ${table.columns.size}")
                        LedgerNote("重命名会同步更新每行的列名，保留原值。")
                    }
                    else -> {
                        LedgerButtons {
                            if (draft.tables.size > 1) LedgerButton("切换表格") { draft.choosing = true; jump() }
                            LedgerButton("新建表格", enabled = canAdd, onClick = ::addTable)
                        }
                        if (!canAdd) LedgerNote("最多创建 32 张表。")
                        LedgerSection(table.name.ifBlank { "未命名表格" })
                        LedgerNote("第 ${selected + 1} / ${draft.tables.size} 张表 · ${table.columns.size} 列 · ${table.rows.size} 行")
                        LedgerButtons {
                            LedgerButton("表名与列") { draft.editingColumns = true; draft.expanded = -1; jump() }
                            LedgerButton("添加行", selected = true, enabled = table.rows.size < 500 && draft.gridSize + table.columns.size <= 5000) {
                                draft.replace(table.addRow())
                                draft.expanded = table.rows.size
                                jump(1 + table.rows.size)
                            }
                        }
                        when {
                            table.rows.size >= 500 -> LedgerNote("每张表最多 500 行。")
                            draft.gridSize + table.columns.size > 5000 -> LedgerNote("添加行后将超过 5000 个单元格。")
                            table.rows.isEmpty() -> LedgerNote("添加第一行，填写行名和各列的值。")
                            else -> Unit
                        }
                    }
                }
            }
            if (table == null) return@LazyColumn
            when {
                draft.choosing -> itemsIndexed(draft.tables) { i, other ->
                    LedgerRow(other.name.ifBlank { "未命名表格" }, "${other.columns.size} 列 · ${other.rows.size} 行", picked = i == selected) {
                        draft.select(i)
                        jump()
                    }
                }
                draft.editingColumns -> {
                    itemsIndexed(table.columns) { i, name ->
                        StateField("第 ${i + 1} 列", name) { draft.replace(table.rename(i, it)) }
                        if (table.columns.size > 1) LedgerButtons {
                            LedgerButton("删除列", danger = true) {
                                removal = Removal("删除第 ${i + 1} 列「$name」？这列在 ${table.rows.size} 行中的值也会删除。") {
                                    draft.replace(table.removeColumn(i))
                                }
                            }
                        } else LedgerNote("每张表至少保留一列。")
                    }
                    item("remove") {
                        LedgerSection("删除表格")
                        LedgerButtons {
                            LedgerButton("删除这张表", danger = true) {
                                removal = Removal("删除「${table.name}」及其全部 ${table.rows.size} 行数据？") {
                                    draft.remove()
                                    jump()
                                }
                            }
                        }
                    }
                }
                else -> itemsIndexed(table.rows) { i, row ->
                    val open = draft.expanded == i
                    val summary = if (open) "收起" else remember(row, table.columns) { row.summary(table.columns) }
                    LedgerRow(row.field.ifBlank { "第 ${i + 1} 行" }, summary, picked = open) {
                        draft.expanded = if (open) -1 else i
                        jump(1 + i)
                    }
                    if (open) {
                        StateField("行名", row.field) { draft.replace(table.updateRow(i, row.copy(field = it))) }
                        table.columns.forEachIndexed { c, label ->
                            StateField(label.ifBlank { "第 ${c + 1} 列" }, row.values[c].orEmpty(), singleLine = false) {
                                draft.replace(table.updateRow(i, row.value(c, it)))
                            }
                        }
                        LedgerButtons {
                            LedgerButton("收起这一行") { draft.expanded = -1; jump(1 + i) }
                            LedgerButton("删除行", danger = true) {
                                removal = Removal("删除第 ${i + 1} 行「${row.field}」和该行的全部值？") {
                                    draft.replace(table.removeRow(i))
                                    draft.expanded = -1
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    removal?.let { action ->
        Dialog(onDismissRequest = { removal = null }) {
            Column(Modifier.fillMaxWidth().background(Ledger.panel, RoundedCornerShape(12.dp))
                .verticalScroll(rememberScrollState()).padding(18.dp)) {
                LedgerConfirm(action.message, "确认删除", onYes = {
                    focus.clearFocus()
                    removal = null
                    action.apply()
                }, onNo = { removal = null })
            }
        }
    }
}

private fun StateRowDraft.summary(columns: List<String>): String {
    val preview = values.indices.filter { !values[it].isNullOrBlank() }.take(3)
    if (preview.isEmpty()) return "点按填写"
    return preview.take(2).joinToString("　") { i ->
        val value = values[i].orEmpty()
        columns[i].take(16) + " " + value.take(32).replace('\n', ' ') + if (value.length > 32) "…" else ""
    } + if (preview.size > 2) " …" else ""
}

@Composable
private fun StateField(label: String, value: String, singleLine: Boolean = true, onValue: (String) -> Unit) {
    BasicText(label, Modifier.padding(top = 10.dp, bottom = 6.dp), style = Ledger.label)
    BasicTextField(value, onValue, Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .background(Ledger.field, RoundedCornerShape(10.dp)).padding(12.dp)
        .semantics { contentDescription = label },
        textStyle = Ledger.body, cursorBrush = SolidColor(Ledger.ink),
        singleLine = singleLine, maxLines = if (singleLine) 1 else 8)
}
