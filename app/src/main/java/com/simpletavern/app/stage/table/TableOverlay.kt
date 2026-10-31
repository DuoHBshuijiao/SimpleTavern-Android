package com.simpletavern.app.stage.table

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.simpletavern.app.stage.scene.TableScene
import kotlin.math.abs

/**
 * The finger on the floor (scene-spec §3): a drag slides it and a fling carries it on, settling with a deck
 * under the crosshair; a tap on a deck asks [onTap] about that slot.
 */
suspend fun PointerInputScope.floorDrags(table: () -> TableScene?, onTap: (TableScene.Slot) -> Unit) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val t = table() ?: return@awaitEachGesture
        val tracker = VelocityTracker()
        tracker.addPosition(down.uptimeMillis, down.position)
        var total = Offset.Zero
        var dragging = false
        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (!change.pressed) break
            val d = change.positionChange()
            tracker.addPosition(change.uptimeMillis, change.position)
            total += d
            if (!dragging && (abs(total.x) > viewConfiguration.touchSlop || abs(total.y) > viewConfiguration.touchSlop)) {
                dragging = true
                t.dragStart()
                t.dragBy(total.x, total.y)
            } else if (dragging) t.dragBy(d.x, d.y)
            if (dragging) change.consume()
        }
        if (dragging) {
            val v = tracker.calculateVelocity()
            t.release(v.x, v.y)
        } else t.pick(down.position.x, down.position.y)?.let(onTap)
    }
}

/**
 * The crosshair and the indicator (scene-spec §3): a faint cross at the centre of the screen, where a deck
 * always comes to rest, and at the bottom one line naming the deck under it, with a hairline leading up to that
 * deck wherever it is on screen while the floor moves.
 */
@Composable
fun FloorIndicator(table: TableScene, title: String, detail: String) {
    val at by table.focusAt.collectAsState()
    val textTop = remember { mutableFloatStateOf(0f) }
    val ink = Color(0xB3E9E1CF)
    Box(Modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize()) {
            // Crosshair: four short strokes around an empty centre.
            val c = center
            val gap = 7.dp.toPx(); val len = 9.dp.toPx(); val w = 1.dp.toPx()
            val faint = Color(0x40E9E1CF)
            drawLine(faint, Offset(c.x - gap - len, c.y), Offset(c.x - gap, c.y), w)
            drawLine(faint, Offset(c.x + gap, c.y), Offset(c.x + gap + len, c.y), w)
            drawLine(faint, Offset(c.x, c.y - gap - len), Offset(c.x, c.y - gap), w)
            drawLine(faint, Offset(c.x, c.y + gap), Offset(c.x, c.y + gap + len), w)
            // Leader: from above the indicator up to the deck's near edge, with a dot where it ends.
            if (at[0] >= 0f && textTop.floatValue > 0f) {
                val from = Offset(size.width / 2, textTop.floatValue - 6.dp.toPx())
                val to = Offset(at[0], at[1])
                drawLine(Color(0x55E9E1CF), from, to, 1.dp.toPx())
                drawCircle(Color(0x99E9E1CF), 2.5f.dp.toPx(), to)
            }
        }
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 32.dp, end = 32.dp, bottom = 36.dp)
                .onGloballyPositioned { textTop.floatValue = it.positionInRoot().y },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            BasicText(
                title,
                style = TextStyle(fontFamily = FontFamily.Serif, fontSize = 17.sp, color = Color(0xE6E9E1CF), letterSpacing = 2.sp, textAlign = TextAlign.Center),
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            BasicText(
                detail,
                style = TextStyle(fontFamily = FontFamily.Serif, fontSize = 12.sp, color = ink, textAlign = TextAlign.Center),
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}
