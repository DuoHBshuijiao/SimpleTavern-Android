package com.simpletavern.app.stage.ledger

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * The ledger-paper page (dev-plan M1, scene-spec §15's management style): a full-screen sheet of ruled paper
 * with serif type, for everything that has no table performance yet. It slides up from below and goes back
 * down on back or 「合上」.
 *
 * With [onSave], the page edits something: while it is [dirty], closing first asks whether to save, so a back
 * gesture never throws away what was written.
 */
@Composable
fun LedgerPage(
    title: String,
    subtitle: String?,
    onClose: () -> Unit,
    dirty: Boolean = false,
    onSave: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val rise = remember { Animatable(1f) }
    val scope = rememberCoroutineScope()
    var asking by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { rise.animateTo(0f, tween(320, easing = FastOutSlowInEasing)) }
    fun leave() = scope.launch { rise.animateTo(1f, tween(220, easing = FastOutSlowInEasing)); onClose() }
    fun close() { if (dirty && onSave != null) asking = true else leave() }
    BackHandler { if (asking) asking = false else close() }
    Box(
        Modifier
            .fillMaxSize()
            .graphicsLayer { translationY = rise.value * size.height * 0.6f; alpha = 1f - rise.value }
            // The paper takes every touch, so nothing reaches the stage under it.
            .clickable(remember { MutableInteractionSource() }, indication = null) { }
            .drawBehind {
                drawRect(Ledger.paper)
                val step = 30.dp.toPx()
                var y = 96.dp.toPx()
                while (y < size.height) {
                    drawLine(Ledger.rule, Offset(0f, y), Offset(size.width, y), 1f)
                    y += step
                }
                val margin = 34.dp.toPx()
                drawLine(Ledger.margin, Offset(margin, 0f), Offset(margin, size.height), 1.5f)
                drawLine(Ledger.margin, Offset(margin + 4.dp.toPx(), 0f), Offset(margin + 4.dp.toPx(), size.height), 1f)
            },
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .padding(start = 52.dp, end = 20.dp, top = 18.dp, bottom = 40.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                Column(Modifier.weight(1f)) {
                    BasicText(title, style = Ledger.title)
                    subtitle?.let { BasicText(it, style = Ledger.note, modifier = Modifier.padding(top = 4.dp)) }
                }
                if (dirty) onSave?.let { save -> BasicText("保存", style = Ledger.action.copy(color = Ledger.ink), modifier = Modifier.clickable { save() }.padding(8.dp)) }
                BasicText("合上", style = Ledger.action, modifier = Modifier.clickable { close() }.padding(8.dp))
            }
            if (asking) {
                LedgerNote("还没保存。")
                LedgerButtons {
                    LedgerButton("保存") { asking = false; onSave?.invoke() }
                    LedgerButton("不保存", danger = true) { asking = false; leave() }
                    LedgerButton("接着写") { asking = false }
                }
            }
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

/**
 * A field of the ledger: [label] over the text, written on the ruled line. Long fields grow with their text;
 * [onExpand] adds 「全屏写」 for writing long text with room and search ([FullEditor]).
 */
@Composable
fun LedgerField(
    label: String,
    value: String,
    onValue: (String) -> Unit,
    hint: String? = null,
    singleLine: Boolean = false,
    onExpand: (() -> Unit)? = null,
) {
    Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        Row(verticalAlignment = Alignment.Bottom) {
            BasicText(label, style = Ledger.label, modifier = Modifier.weight(1f))
            onExpand?.let { BasicText("全屏写", style = Ledger.note, modifier = Modifier.clickable(onClick = it).padding(horizontal = 6.dp, vertical = 2.dp)) }
        }
        Box(Modifier.fillMaxWidth().padding(top = 4.dp)) {
            if (value.isEmpty() && hint != null) BasicText(hint, style = Ledger.body.copy(color = Ledger.muted.copy(alpha = 0.6f)))
            BasicTextField(
                value = value,
                onValueChange = onValue,
                textStyle = Ledger.body,
                singleLine = singleLine,
                maxLines = if (singleLine) 1 else 14,
                cursorBrush = SolidColor(Ledger.ink),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Box(Modifier.padding(top = 3.dp).fillMaxWidth().height(1.dp).background(Ledger.ink.copy(alpha = 0.35f)))
    }
}

/** A question in the page's own words, answered by its buttons: [yes] (red when [danger]) or 「算了」. */
@Composable
fun LedgerConfirm(text: String, yes: String, danger: Boolean = true, onYes: () -> Unit, onNo: () -> Unit) {
    LedgerNote(text)
    LedgerButtons {
        LedgerButton(yes, danger = danger, onClick = onYes)
        LedgerButton("算了", onClick = onNo)
    }
}

/** A section heading, with a rule under it. */
@Composable
fun LedgerSection(title: String) {
    Column(Modifier.fillMaxWidth().padding(top = 22.dp, bottom = 6.dp)) {
        BasicText(title, style = Ledger.section)
        Box(Modifier.padding(top = 4.dp).fillMaxWidth().height(1.dp).background(Ledger.ink.copy(alpha = 0.55f)))
    }
}

/** One line of the ledger: [text] and a smaller [detail] after it; tappable when [onClick] is given. */
@Composable
fun LedgerRow(text: String, detail: String? = null, picked: Boolean = false, onClick: (() -> Unit)? = null) {
    Column(
        Modifier
            .fillMaxWidth()
            .then(if (picked) Modifier.background(Ledger.highlight) else Modifier)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(vertical = 7.dp, horizontal = 4.dp),
    ) {
        BasicText(text, style = Ledger.body)
        detail?.let { BasicText(it, style = Ledger.note, modifier = Modifier.padding(top = 2.dp)) }
    }
}

/** Plain explanatory text. */
@Composable
fun LedgerNote(text: String, modifier: Modifier = Modifier) {
    BasicText(text, style = Ledger.note, modifier = modifier.padding(vertical = 4.dp, horizontal = 4.dp))
}

/** An inked button; [danger] in red for what cannot be undone, [enabled] false greys it out. */
@Composable
fun LedgerButton(label: String, danger: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val ink = if (danger) Ledger.red else Ledger.ink
    BasicText(
        label,
        style = Ledger.body.copy(color = ink.copy(alpha = if (enabled) 1f else 0.35f)),
        modifier = Modifier
            .border(1.dp, ink.copy(alpha = if (enabled) 0.7f else 0.25f), RoundedCornerShape(3.dp))
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 14.dp, vertical = 7.dp),
    )
}

/** Buttons side by side, wrapping onto the next line when they run out of room. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LedgerButtons(content: @Composable () -> Unit) {
    FlowRow(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
}

object Ledger {
    val paper = Color(0xFFECE4D2)
    val ink = Color(0xFF2A241D)
    val muted = Color(0xFF6E5B47)
    val red = Color(0xFF8E2B2B)
    val rule = Color(0x2E4A5F7A)
    val margin = Color(0x66A33A3A)
    val highlight = Color(0x22C9A354)
    private val serif = FontFamily.Serif
    val title = TextStyle(fontFamily = serif, fontSize = 24.sp, color = ink, letterSpacing = 2.sp)
    val section = TextStyle(fontFamily = serif, fontSize = 16.sp, color = ink, letterSpacing = 3.sp)
    val body = TextStyle(fontFamily = serif, fontSize = 15.sp, lineHeight = 21.sp, color = ink)
    val note = TextStyle(fontFamily = serif, fontSize = 12.5.sp, lineHeight = 18.sp, color = muted, fontStyle = FontStyle.Normal)
    val action = TextStyle(fontFamily = serif, fontSize = 15.sp, color = muted, letterSpacing = 2.sp)
    val label = TextStyle(fontFamily = serif, fontSize = 13.sp, color = muted, letterSpacing = 1.sp)
    val error = note.copy(color = red)
}
