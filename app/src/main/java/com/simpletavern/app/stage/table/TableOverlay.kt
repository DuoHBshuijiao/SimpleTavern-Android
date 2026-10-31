package com.simpletavern.app.stage.table

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import com.simpletavern.app.stage.scene.TableScene
import kotlin.math.abs

/**
 * The finger on the floor (scene-spec §3): a drag slides it and a fling carries it on, settling with a deck
 * at the centre; a tap on a deck asks [onTap] about that slot.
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
