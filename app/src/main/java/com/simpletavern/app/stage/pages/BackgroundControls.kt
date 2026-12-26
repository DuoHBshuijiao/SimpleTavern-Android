package com.simpletavern.app.stage.pages

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.Ledger
import kotlin.math.abs
import kotlin.math.roundToInt

private val thumbInset = 12.dp

/** Integer values throughout. Only a horizontal drag requests the inexpensive live preview. */
@Composable
internal fun BackgroundSlider(
    label: String,
    value: Int,
    maximum: Int,
    suffix: String,
    enabled: Boolean,
    onChange: (Int) -> Unit,
    onAdjusting: (Boolean) -> Unit = {},
) {
    val limit = maximum.coerceAtLeast(1)
    val available = enabled && maximum > 0
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val current by rememberUpdatedState(value.coerceIn(0, limit))
    val change by rememberUpdatedState(onChange)
    val adjusting by rememberUpdatedState(onAdjusting)
    var preview by remember(limit) { mutableStateOf<Int?>(null) }
    var focused by remember { mutableStateOf(false) }
    val shown = if (available) preview ?: current else current
    val dragging = preview != null && available
    val accent = Ledger.accent
    val muted = Ledger.muted
    val paper = Ledger.paper
    val ink by animateColorAsState(if (available) accent else muted.copy(alpha = .5f), tween(130), label = "调节状态")
    val fraction = shown.toFloat() / limit
    val progress by animateFloatAsState(fraction, if (dragging) snap() else tween(130), label = "调节进度")
    val touch by animateFloatAsState(if (dragging) 1f else 0f, tween(110), label = "滑块按压")
    fun update(next: Int): Boolean {
        val bounded = next.coerceIn(0, limit)
        if (!available || bounded == current) return false
        change(bounded)
        return true
    }

    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        // The control announces its own label and value. Keep the visual readout out of the focus order.
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp).clearAndSetSemantics {},
            verticalAlignment = Alignment.CenterVertically) {
            BasicText(label, Modifier.weight(1f).padding(end = 8.dp),
                style = Ledger.body.copy(color = if (available) Ledger.ink else muted))
            BasicText("$shown$suffix", style = Ledger.action.copy(color = if (available) accent else muted,
                textDirection = TextDirection.Ltr, fontFeatureSettings = "tnum"))
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            StepButton("减小$label", false, available && shown > 0) { update(current - 1) }
            Canvas(Modifier.weight(1f).height(48.dp)
                // Keep the slider separate from LedgerPage's clickable backdrop.
                .semantics(mergeDescendants = true) {
                    contentDescription = label
                    stateDescription = if (suffix.trim() == "px") "$shown 像素" else "$shown$suffix"
                    progressBarRangeInfo = ProgressBarRangeInfo(shown.toFloat(), 0f..limit.toFloat(), limit - 1)
                    if (available) setProgress { target -> target.isFinite() && update(target.roundToInt()) }
                    else disabled()
                }
                .onFocusChanged { focused = it.isFocused }
                .onKeyEvent { event ->
                    if (!available || event.type != KeyEventType.KeyDown) return@onKeyEvent false
                    val page = (limit / 10).coerceAtLeast(1)
                    val next = when (event.key) {
                        Key.DirectionRight -> current + if (rtl) -1 else 1
                        Key.DirectionLeft -> current + if (rtl) 1 else -1
                        Key.DirectionUp -> current + 1
                        Key.DirectionDown -> current - 1
                        Key.PageUp -> current + page
                        Key.PageDown -> current - page
                        Key.MoveHome -> 0
                        Key.MoveEnd -> limit
                        else -> return@onKeyEvent false
                    }
                    update(next)
                    true
                }
                .focusable(available)
                .pointerInput(available, rtl, limit) {
                    if (!available) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val inset = thumbInset.toPx()
                        val width = size.width - inset * 2
                        if (width <= 0f) return@awaitEachGesture
                        val slop = viewConfiguration.touchSlop
                        var last = current
                        val start = last.toFloat() / limit
                        val thumb = inset + width * if (rtl) 1f - start else start
                        // Preserve the grab point on the thumb. A press elsewhere seeks to the finger.
                        val grab = (down.position.x - thumb).takeIf { abs(it) <= inset } ?: 0f
                        var claimed = false
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val finger = event.changes.singleOrNull() ?: break
                                if (finger.id != down.id || finger.isConsumed) break
                                if (!claimed) {
                                    val movement = finger.position - down.position
                                    val dx = abs(movement.x)
                                    val dy = abs(movement.y)
                                    // Never seek on down. Let the enclosing page own a vertical scroll.
                                    if (dy >= slop && dy >= dx) break
                                    if (dx >= slop) {
                                        claimed = true
                                        preview = last
                                        adjusting(true)
                                    } else if (finger.pressed) continue
                                }
                                finger.consume()
                                val x = finger.position.x - if (claimed) grab else 0f
                                val ratio = ((x - inset) / width).coerceIn(0f, 1f)
                                val next = ((if (rtl) 1f - ratio else ratio) * limit).roundToInt()
                                if (last != next) {
                                    last = next
                                    if (claimed) preview = next
                                    change(next)
                                }
                                if (!finger.pressed) break
                            }
                        } finally {
                            if (claimed) {
                                preview = null
                                adjusting(false)
                            }
                        }
                    }
                }) {
                val inset = thumbInset.toPx()
                val width = size.width - inset * 2
                if (width <= 0f) return@Canvas
                val begin = Offset(if (rtl) size.width - inset else inset, center.y)
                val end = Offset(size.width - begin.x, center.y)
                val thumb = begin + (end - begin) * if (dragging) fraction else progress
                val stroke = 4.dp.toPx()
                drawLine(muted.copy(alpha = if (available) .40f else .20f), begin, end, stroke, StrokeCap.Round)
                drawLine(ink, begin, thumb, stroke, StrokeCap.Round)
                if (touch > 0f) drawCircle(ink.copy(alpha = .14f * touch), 17.dp.toPx(), thumb)
                if (focused && available) drawCircle(ink, 11.dp.toPx(), thumb, style = Stroke(1.5.dp.toPx()))
                val radius = (7.5f + 1.5f * touch).dp.toPx()
                drawCircle(paper, radius + 1.5.dp.toPx(), thumb)
                drawCircle(ink, radius, thumb)
            }
            StepButton("增大$label", true, available && shown < limit) { update(current + 1) }
        }
    }
}

/** A compact glyph inside a 48 dp touch target, independent of the user's text scale. */
@Composable
private fun StepButton(description: String, increase: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val fill by animateColorAsState(if (enabled) Ledger.highlight else Ledger.field, tween(120), label = "微调按钮")
    val color = if (enabled) Ledger.accent else Ledger.muted.copy(alpha = .5f)
    Canvas(Modifier.size(48.dp).semantics { contentDescription = description }
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick)) {
        val side = 34.dp.toPx()
        val pad = (size.width - side) / 2f
        drawRoundRect(fill, Offset(pad, pad), Size(side, side), CornerRadius(10.dp.toPx()))
        val half = 6.dp.toPx()
        val stroke = 2.dp.toPx()
        drawLine(color, center.copy(x = center.x - half), center.copy(x = center.x + half), stroke, StrokeCap.Round)
        if (increase) drawLine(color, center.copy(y = center.y - half), center.copy(y = center.y + half), stroke, StrokeCap.Round)
    }
}
