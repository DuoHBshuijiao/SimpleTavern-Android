package com.simpletavern.app.stage.pages

import androidx.compose.runtime.*
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

internal data class PanelRead(val data: MvuPanelSnapshot? = null, val message: String? = null)
internal data class StateCell(val version: Int, val table: Int, val row: Int, val column: Int)

internal class StatePanels : ViewModel() {
    var active by mutableStateOf<StatePanelDraft?>(null)
        private set
    var revision by mutableIntStateOf(0)
        private set

    var graph by mutableStateOf<GraphDraft?>(null)
        private set

    fun openGraph(core: SimpleTavernCore, chatId: String, fromSettings: Boolean) {
        if (graph != null || active?.let { it.chatId != chatId || it.dirty || it.busy } == true) return
        graph = GraphDraft(core, chatId, fromSettings, viewModelScope, { revision++ }, { graph = null })
    }

    fun open(core: SimpleTavernCore, chatId: String, title: String, target: StateCell? = null, fromSettings: Boolean = false) {
        if (active != null || graph != null) return
        active = StatePanelDraft(core, chatId, title, target, fromSettings, viewModelScope,
            onChange = { revision++ }, onClose = { active = null })
    }
}

internal enum class StateScreen { PANEL, TABLES, CELL, OPTIONS, ACTIVITY, UPDATE }

internal data class StateOptions(
    val mode: String?,
    val directive: String?,
) {
    constructor(snapshot: MvuPanelSnapshot) : this(snapshot.modeOverride, snapshot.directiveOverride)
    val normalized get() = copy(directive = directive?.takeUnless { it.isBlank() })
}

/**
 * Hold on to the exact version that the person started editing. A task may finish while
 * the editor is open. The live read can advance without ever rebasing unsaved state.
 */
internal class StatePanelDraft(
    val core: SimpleTavernCore,
    val chatId: String,
    val title: String,
    target: StateCell?,
    val fromSettings: Boolean,
    private val jobs: CoroutineScope,
    private val onChange: () -> Unit,
    private val onClose: () -> Unit,
) {
    var screen by mutableStateOf(StateScreen.PANEL)
        private set
    var focus by mutableStateOf(target)
        private set
    var table by mutableIntStateOf(target?.table ?: 0)
    var attempt by mutableIntStateOf(0)
        private set
    var query by mutableStateOf("")
    var searching by mutableStateOf(false)
    var busy by mutableStateOf(false)
        private set
    var problem by mutableStateOf<String?>(null)
        private set
    var latest by mutableStateOf(PanelRead())
        private set
    var editing by mutableStateOf<MvuPanelSnapshot?>(null)
        private set
    var staged by mutableStateOf<List<StatusTableDef>?>(null)
        private set
    var options by mutableStateOf<StateOptions?>(null)
    var cell by mutableStateOf<StateCell?>(null)
        private set
    var text by mutableStateOf<TextFieldValue?>(null)
    var editingDirective by mutableStateOf(false)

    val dirty get() = staged != null
    val optionsDirty get() = editing?.let { options != null && StateOptions(it) != options } == true

    fun close() { if (!busy) onClose() }

    fun locate(match: StateCell) {
        table = match.table
        focus = match
        searching = false
    }
    fun clearTarget() { focus = null }
    fun retry() { if (!busy) { attempt++; latest = PanelRead() } }

    // Room may have emitted a read of the old version before the save returned.
    // Give the commit and each replacement observer a distinct generation.
    suspend fun observe(generation: Int) {
        core.observeMvuPanel(chatId).map {
            if (it == null) PanelRead(message = "会话已删除或不支持状态表。") else PanelRead(it)
        }.catch { emit(PanelRead(message = "暂时无法读取会话状态。")) }
            .collect { if (generation == attempt) latest = it }
    }

    fun open(next: StateScreen, current: MvuPanelSnapshot, address: StateCell? = null) {
        if (busy || current.chatId != chatId || screen != StateScreen.PANEL) return
        if (current.readOnly && next != StateScreen.CELL && next != StateScreen.ACTIVITY) return
        if (dirty && next != StateScreen.TABLES && next != StateScreen.CELL) return
        when (next) {
            StateScreen.OPTIONS -> {
                editing = current
                options = StateOptions(current)
                editingDirective = false
            }
            StateScreen.TABLES, StateScreen.CELL -> {
                if (next == StateScreen.CELL && address == null) return
                if (editing == null) editing = current
                cell = address
                text = null
            }
            else -> Unit
        }
        screen = next
    }

    fun back() {
        if (busy) return
        if (screen == StateScreen.ACTIVITY || screen == StateScreen.UPDATE) onChange()
        if (staged == null) {
            editing = null
            problem = null
        }
        options = null
        cell = null
        editingDirective = false
        text = null
        screen = StateScreen.PANEL
    }

    fun apply(tables: List<StatusTableDef>) {
        val initial = editing ?: return
        staged = tables.takeUnless { it == initial.tables }
        table = table.coerceIn(0, tables.lastIndex.coerceAtLeast(0))
        problem = null
        back()
    }

    fun discard() {
        if (busy) return
        staged = null
        back()
        retry()
    }

    fun save() {
        if (busy) return
        val initial = editing ?: return
        val tables = staged
        val config = options?.normalized
        if (tables == null && config == null) return
        busy = true
        problem = null
        jobs.launch {
            try {
                val updated = if (config != null) core.saveMvuOverrides(initial, config.mode, config.directive)
                else core.saveMvuTables(initial, checkNotNull(tables))
                attempt++
                latest = PanelRead(updated)
                staged = null
                busy = false
                back()
                onChange()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = when (e) {
                    is StError.Conflict -> "状态或配置已在别处更新。已保留你的草稿，请核对后重新读取。"
                    is StError.Validation -> e.message
                    else -> DataWords.readable(e)
                }
            } finally { busy = false }
        }
    }
}

/** Project one cell at a time so large tables never need a second, flattened copy in the UI. */
internal fun StatusTableDef.replaceCell(row: Int, column: Int, value: String): StatusTableDef {
    val name = columns[column]
    val before = rows[row]
    if (before.cells[name].orEmpty() == value) return this
    val updated = rows.toMutableList()
    updated[row] = before.copy(cells = before.cells + (name to value))
    return copy(rows = updated)
}

internal fun List<StatusTableDef>.change(address: StateCell, value: String): List<StatusTableDef> =
    toMutableList().also { it[address.table] = it[address.table].replaceCell(address.row, address.column, value) }
