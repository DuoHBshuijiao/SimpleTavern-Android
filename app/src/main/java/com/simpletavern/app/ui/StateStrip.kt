package com.simpletavern.app.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.Ledger
import com.simpletavern.app.stage.pages.StateCell
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import kotlinx.coroutines.flow.catch

/** Like the desktop capsule bar, only the first table contributes summaries. */
internal fun StatusTableDef.cellLabel(row: Int, column: Int): String =
    if (rows.size > 1) "${rows[row].field} · ${columns[column]}" else columns[column]

@Composable
internal fun StateStrip(core: SimpleTavernCore, chatId: String, open: (StateCell?) -> Unit) {
    val changes = remember(core, chatId) {
        core.observeMvuStrip(chatId).catch { emit(null) }
    }
    val snapshot by changes.collectAsStateWithLifecycle(initialValue = null)
    val current = snapshot?.takeIf { it.chatId == chatId && it.enabled }
    val keyboard = WindowInsets.ime.getBottom(LocalDensity.current) > 0
    AnimatedVisibility(current != null && !keyboard,
        enter = expandVertically(tween(185), expandFrom = Alignment.Top) + fadeIn(tween(145)),
        exit = shrinkVertically(tween(125), shrinkTowards = Alignment.Top) + fadeOut(tween(90))) {
        val data = current ?: return@AnimatedVisibility
        val table = data.tables.firstOrNull()
        val count = table?.let { it.rows.size * it.columns.size } ?: 0
        val label = if (data.running) "更新中" else if (count > 0) "状态" else "会话状态"
        Row(Modifier.fillMaxWidth().padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button) { open(null) }
                .semantics { contentDescription = "查看会话状态" }
                .heightIn(min = 48.dp).padding(horizontal = 5.dp).captionSurface(),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Glyph(R.drawable.ic_state_table, Ledger.accent, 18)
                BasicText(label, style = Ledger.action)
            }
            if (table != null && count > 0) {
                LazyRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp),
                    contentPadding = PaddingValues(horizontal = 3.dp)) {
                    items(count) { i ->
                        val row = i / table.columns.size
                        val col = i % table.columns.size
                        val value = table.rows[row].cells[table.columns[col]].orEmpty()
                        StateValue(table.cellLabel(row, col), value) {
                            open(StateCell(data.version, 0, row, col))
                        }
                    }
                }
            } else {
                val hint = if (data.tables.isEmpty()) "暂无记录" else "查看全部表格"
                Line(hint, Ledger.note, Modifier.weight(1f).clickable(role = Role.Button) { open(null) }
                    .heightIn(min = 48.dp).padding(start = 6.dp, top = 14.dp).captionSurface())
            }
        }
    }
}

@Composable
private fun StateValue(label: String, value: String, open: () -> Unit) {
    val flash = remember { Animatable(0f) }
    var previous by remember { mutableStateOf(value) }
    LaunchedEffect(value) {
        if (value != previous) {
            previous = value
            flash.snapTo(1f)
        }
        if (flash.value > 0f) flash.animateTo(0f, tween(640))
    }
    val shape = RoundedCornerShape(24.dp)
    Box(Modifier.heightIn(min = 48.dp).widthIn(max = 254.dp).clip(shape)
        .clickable(role = Role.Button, onClickLabel = "定位到状态值", onClick = open),
        contentAlignment = Alignment.Center) {
        Row(Modifier.background(lerp(Ledger.panel, Ledger.actionFill.copy(alpha = .24f), flash.value), shape)
            .border(1.dp, lerp(Ledger.rule, Ledger.accent, flash.value), shape)
            .padding(horizontal = 11.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            BasicText(label, Modifier.widthIn(max = 114.dp), style = Ledger.note, maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicText(value.ifBlank { "—" }.take(96), style = Ledger.label.copy(color = Ledger.ink),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
