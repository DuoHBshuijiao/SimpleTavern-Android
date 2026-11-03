package com.simpletavern.app.stage.table

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import com.simpletavern.app.stage.scene.TableScene
import kotlin.math.abs
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The finger on the floor (scene-spec §3): a drag slides it and a fling carries it on, settling with a deck
 * at the centre; a tap on a deck asks [onTap] about that slot, holding still on one [onLongPress] (dev-plan M1:
 * the options for that deck).
 */
suspend fun PointerInputScope.floorDrags(table: () -> TableScene?, onLongPress: (TableScene.Slot) -> Unit = {}, onTap: (TableScene.Slot) -> Unit) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val t = table() ?: return@awaitEachGesture
        val tracker = VelocityTracker()
        tracker.addPosition(down.uptimeMillis, down.position)
        var total = Offset.Zero
        var dragging = false
        var held = false
        val holdAt = down.uptimeMillis + viewConfiguration.longPressTimeoutMillis
        while (true) {
            // Until it moves, the finger is timed: held long enough, it is a long press, and the rest of it is spent.
            val wait = holdAt - (currentEvent.changes.firstOrNull()?.uptimeMillis ?: down.uptimeMillis)
            val event = if (dragging || held) awaitPointerEvent() else withTimeoutOrNull(wait.coerceAtLeast(1)) { awaitPointerEvent() }
            if (event == null) {
                held = true
                t.pick(down.position.x, down.position.y)?.let(onLongPress)
                continue
            }
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (held) { change.consume(); if (!change.pressed) return@awaitEachGesture else continue }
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
