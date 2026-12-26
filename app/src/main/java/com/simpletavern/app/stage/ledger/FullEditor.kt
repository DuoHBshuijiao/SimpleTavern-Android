package com.simpletavern.app.stage.ledger

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp

@Composable
private fun EditorAction(label: String, onClick: () -> Unit) {
    Box(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).clickable(role = Role.Button, onClick = onClick)
        .padding(horizontal = 7.dp), contentAlignment = Alignment.Center) {
        BasicText(label, style = Ledger.action, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * Writing long text with room (feature S39, rikkahub R-11): the whole screen is the page, the text scrolls inside
 * its own field so the keyboard coming up never shifts the page under the cursor, and 「查找」 jumps from match to
 * match. [onDone] gets the text when saved; closing with changes asks first, as every ledger page does.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FullEditor(title: String, initial: String, onDone: (String) -> Unit, onClose: () -> Unit, saveLabel: String = "保存",
    sendLabel: String? = null, sendConfirm: String? = null, onSend: (String) -> Unit = {},
    restored: TextFieldValue? = null, onField: (TextFieldValue) -> Unit = {}) {
    var confirming by remember { mutableStateOf(false) }
    var value by remember { mutableStateOf(restored ?: TextFieldValue(initial, TextRange(initial.length))) }
    var finding by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var asking by remember { mutableStateOf(false) }
    val field = remember { FocusRequester() }
    val dirty = value.text != initial
    fun close() { if (dirty) asking = true else onClose() }
    BackHandler { when { asking -> asking = false; finding -> finding = false; else -> close() } }
    LaunchedEffect(Unit) { field.requestFocus() }

    val matches = remember(value.text, query) { FullEditorSearch.matches(value.text, query) }
    val at = matches.indexOfFirst { it == value.selection.min && value.selection.length == query.length }
    fun jump(step: Int) {
        if (matches.isEmpty()) return
        val next = FullEditorSearch.next(matches, value.selection.min, at, step)
        value = value.copy(selection = TextRange(next, next + query.length))
        onField(value)
        field.requestFocus()
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Ledger.paper)
            .clickable(remember { MutableInteractionSource() }, indication = null) { },
    ) {
        Column(Modifier.align(Alignment.TopCenter).widthIn(max = 800.dp).fillMaxSize()
            .statusBarsPadding().navigationBarsPadding().imePadding().pageEntrance()
            .padding(start = 16.dp, end = 12.dp, top = 8.dp)) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Column(Modifier.weight(1f).widthIn(min = 80.dp).heightIn(min = 48.dp), verticalArrangement = Arrangement.Center) {
                    BasicText(title, style = Ledger.section, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    BasicText("${value.text.length} 字", style = Ledger.note, maxLines = 1)
                }
                EditorAction("查找") { finding = !finding }
                sendLabel?.let { label ->
                    EditorAction(label) { if (sendConfirm != null) confirming = true else onSend(value.text) }
                }
                EditorAction(saveLabel) { onDone(value.text) }
                EditorAction("关闭") { close() }
            }
            if (confirming) {
                LedgerNote(sendConfirm.orEmpty())
                LedgerButtons {
                    LedgerButton(sendLabel.orEmpty(), danger = true) { confirming = false; onSend(value.text) }
                    LedgerButton("接着写") { confirming = false }
                }
            }
            if (asking) {
                LedgerNote("还没保存。")
                LedgerButtons {
                    LedgerButton(saveLabel) { asking = false; onDone(value.text) }
                    LedgerButton("不保存", danger = true) { asking = false; onClose() }
                    LedgerButton("接着写") { asking = false }
                }
            }
            if (finding) {
                Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        if (query.isEmpty()) BasicText("要找的字", style = Ledger.body.copy(color = Ledger.muted.copy(alpha = 0.6f)))
                        BasicTextField(query, { query = it }, singleLine = true, textStyle = Ledger.body, cursorBrush = SolidColor(Ledger.ink), modifier = Modifier.fillMaxWidth())
                    }
                    BasicText(
                        when {
                            query.isEmpty() -> ""
                            matches.isEmpty() -> "没找到"
                            else -> "${if (at >= 0) at + 1 else "–"} / ${matches.size}"
                        },
                        style = Ledger.note, modifier = Modifier.padding(horizontal = 8.dp),
                    )
                    EditorAction("上一个") { jump(-1) }
                    EditorAction("下一个") { jump(1) }
                }
            }
            Box(Modifier.padding(top = 8.dp, bottom = 8.dp).fillMaxWidth().height(1.dp).background(Ledger.rule))
            BasicTextField(
                value = value,
                onValueChange = { value = it; onField(it) },
                textStyle = Ledger.body.copy(fontSize = Ledger.body.fontSize * 1.05f, lineHeight = Ledger.body.lineHeight * 1.12f),
                cursorBrush = SolidColor(Ledger.ink),
                modifier = Modifier.fillMaxWidth().weight(1f).focusRequester(field).padding(bottom = 12.dp),
            )
        }
    }
}

/** Where the full editor's search lands, kept apart so it can be tested without a screen. */
object FullEditorSearch {
    /** Start of every match of [query] in [text], case-insensitive and not overlapping; none for a blank query. */
    fun matches(text: String, query: String): List<Int> {
        if (query.isEmpty()) return emptyList()
        val out = ArrayList<Int>()
        var i = text.indexOf(query, ignoreCase = true)
        while (i >= 0) { out += i; i = text.indexOf(query, i + query.length, ignoreCase = true) }
        return out
    }

    /**
     * The match [step] (±1) from the one selected at index [at] in [matches], wrapping around; with none selected,
     * the first one after the cursor at [cursor] (or the last one before it, going back).
     */
    fun next(matches: List<Int>, cursor: Int, at: Int, step: Int): Int {
        if (at >= 0) return matches[((at + step) % matches.size + matches.size) % matches.size]
        return if (step > 0) matches.firstOrNull { it >= cursor } ?: matches.first()
        else matches.lastOrNull { it < cursor } ?: matches.last()
    }
}
