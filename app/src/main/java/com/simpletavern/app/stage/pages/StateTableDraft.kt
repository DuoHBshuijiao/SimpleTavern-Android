package com.simpletavern.app.stage.pages

import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import com.simpletavern.core.model.MvuValidation
import com.simpletavern.core.model.StatusTableDef
import com.simpletavern.core.model.StatusTableRow
import kotlinx.serialization.json.*

private fun <T> List<T>.without(index: Int) = toMutableList().apply { removeAt(index) }
private fun <T> List<T>.change(index: Int, value: T) = toMutableList().apply { set(index, value) }
private fun nextName(base: String, used: List<String>): String {
    val names = used.map(String::trim).toSet()
    var suffix = names.size + 1
    while ("$base$suffix" in names) suffix++
    return "$base$suffix"
}

/** Null denotes a missing key. Until apply, columns are addressed by position, never by a partially typed name. */
internal data class StateRowDraft(
    val field: String,
    val values: List<String?>,
    val extra: Map<String, JsonElement> = emptyMap(),
) {
    fun value(index: Int, text: String) = copy(values = values.change(index, text))
}

internal data class StateTableDraft(
    val name: String,
    val columns: List<String>,
    val rows: List<StateRowDraft> = emptyList(),
    val extra: Map<String, JsonElement> = emptyMap(),
) {
    fun rename(index: Int, text: String) = copy(columns = columns.change(index, text))
    fun addColumn() = copy(columns = columns + nextName("列", columns), rows = rows.map { it.copy(values = it.values + "") })
    fun removeColumn(index: Int) = copy(columns = columns.without(index), rows = rows.map { it.copy(values = it.values.without(index)) })
    fun addRow() = copy(rows = rows + StateRowDraft(nextName("行", rows.map { it.field }), List(columns.size) { "" }))
    fun removeRow(index: Int) = copy(rows = rows.without(index))
    fun updateRow(index: Int, value: StateRowDraft) = copy(rows = rows.change(index, value))

    fun definition() = StatusTableDef(name, columns, rows.map { row ->
        StatusTableRow(row.field, buildMap {
            columns.forEachIndexed { i, label -> row.values[i]?.let { put(label, it) } }
        })
    })

    companion object {
        fun read(tables: List<StatusTableDef>, initialJson: String? = null): List<StateTableDraft> {
            MvuValidation.tables(tables)
            val originals = initialJson?.let { Json.parseToJsonElement(it) as? JsonArray }
            return tables.mapIndexed { t, table ->
                val raw = originals?.get(t)?.jsonObject
                val rows = raw?.get("rows")?.jsonArray
                StateTableDraft(table.name, table.columns, table.rows.mapIndexed { r, row ->
                    StateRowDraft(row.field, table.columns.map { row.cells[it] },
                        rows?.get(r)?.jsonObject.orEmpty() - "field" - "cells")
                }, raw.orEmpty() - "name" - "columns" - "rows")
            }
        }

        fun fresh(others: List<StateTableDraft>) = StateTableDraft(nextName("状态表", others.map { it.name }), listOf("值"))
    }
}

internal fun List<StateTableDraft>.definitions() = map { it.definition() }.also(MvuValidation::tables)

/** Desktop extensions travel with the row or table, even if an earlier sibling was deleted. */
internal fun List<StateTableDraft>.initialJson(): String? {
    if (isEmpty()) return null
    val result = definitions().mapIndexed { t, table ->
        val draft = this[t]
        val rows = table.rows.mapIndexed { r, row ->
            JsonObject(draft.rows[r].extra + Json.encodeToJsonElement(row).jsonObject)
        }
        JsonObject(draft.extra + Json.encodeToJsonElement(table).jsonObject + ("rows" to JsonArray(rows)))
    }
    return JsonArray(result).toString().also { MvuValidation.initial(it) }
}

/** Retain large edits in memory across configuration changes. No table data or callbacks enter saved state. */
internal class StateTableEdits : ViewModel() {
    private var current: TablesDraft? = null

    fun open(key: String, initial: List<StatusTableDef>, raw: String?): TablesDraft {
        current?.takeIf { it.key == key && it.initial == initial && it.raw == raw }?.let { return it }
        return TablesDraft(key, initial, raw).also { current = it }
    }

    fun close(editor: TablesDraft) {
        if (current === editor) current = null
    }
}

internal class TablesDraft(val key: String, val initial: List<StatusTableDef>, val raw: String?) {
    private val original = StateTableDraft.read(initial, raw)
    var tables by mutableStateOf(original)
        private set
    var selected by mutableIntStateOf(0)
        private set
    var editingColumns by mutableStateOf(false)
    var choosing by mutableStateOf(false)
    var expanded by mutableIntStateOf(-1)
    var error by mutableStateOf<String?>(null)
    val dirty get() = original != tables
    val gridSize get() = tables.sumOf { it.columns.size * it.rows.size }

    fun select(index: Int) {
        selected = index
        choosing = false
        editingColumns = false
        expanded = -1
    }

    fun add() {
        tables = tables + StateTableDraft.fresh(tables)
        select(tables.lastIndex)
        editingColumns = true
        error = null
    }

    fun remove() {
        tables = tables.without(selected)
        select(selected.coerceAtMost(tables.lastIndex).coerceAtLeast(0))
        error = null
    }

    fun replace(table: StateTableDraft) {
        tables = tables.change(selected, table)
        error = null
    }
}
