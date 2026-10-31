package com.simpletavern.app.stage.session

import android.graphics.Paint
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.Typeface
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.simpletavern.app.stage.scene.CardType
import com.simpletavern.app.stage.scene.SessionScene
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The finger on a session (scene-spec §9–12). A drag is decided by its first movement: sideways on the card
 * being read slides it to another version; up and down scrolls that card's text when it starts on its text
 * window, and otherwise moves the column (and, past the newest card, draws the input card or sends it).
 * [onSwipe] asks for the version a swipe brought on top (one past the last: a new one) and says whether it can.
 */
suspend fun PointerInputScope.sessionDrags(scene: () -> SessionScene?, onSwipe: (index: Int, to: Int) -> Boolean) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val s = scene() ?: return@awaitEachGesture
        val tracker = VelocityTracker()
        tracker.addPosition(down.uptimeMillis, down.position)
        var mode = Mode.UNDECIDED
        var total = Offset.Zero
        val slop = viewConfiguration.touchSlop
        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (!change.pressed) break
            // The text field over the input card keeps its own drags (selecting, scrolling).
            if (mode == Mode.UNDECIDED && change.isConsumed) return@awaitEachGesture
            val d = change.positionChange()
            tracker.addPosition(change.uptimeMillis, change.position)
            if (mode == Mode.UNDECIDED) {
                total += d
                mode = when {
                    abs(total.x) > slop && abs(total.x) > abs(total.y) * 1.2f && s.swingStart(down.position.x, down.position.y) -> {
                        s.swingBy(total.x); Mode.SWING
                    }
                    abs(total.y) > slop && abs(total.y) >= abs(total.x) -> {
                        if (s.textHit(down.position.x, down.position.y)) { s.textDragStart(); s.textDragBy(total.y); Mode.TEXT }
                        else { s.dragStart(); s.dragBy(total.y); Mode.COLUMN }
                    }
                    else -> Mode.UNDECIDED
                }
            } else when (mode) {
                Mode.TEXT -> s.textDragBy(d.y)
                Mode.COLUMN -> s.dragBy(d.y)
                Mode.SWING -> s.swingBy(d.x)
                Mode.UNDECIDED -> {}
            }
            if (mode != Mode.UNDECIDED) change.consume()
        }
        val v = tracker.calculateVelocity()
        when (mode) {
            Mode.TEXT -> s.textRelease(v.y)
            Mode.COLUMN -> s.release(v.y)
            Mode.SWING -> {
                val index = s.swingIndex
                val to = s.swingRelease(v.x)
                if (to >= 0 && !onSwipe(index, to)) s.swingBack()
            }
            Mode.UNDECIDED -> {}
        }
    }
}

private enum class Mode { UNDECIDED, TEXT, COLUMN, SWING }

/**
 * The one control pinned to the screen (scene-spec §2): the text field laid over the input card's text window
 * while that card stands at rest, in the card's own type at the card's own size, so typing looks like writing
 * on the card. The scene prints the draft on the card whenever the field is not over it.
 */
@Composable
fun InputField(scene: SessionScene, value: TextFieldValue, onValue: (TextFieldValue) -> Unit, focus: FocusRequester) {
    val r by scene.inputWindow.collectAsState()
    val density = LocalDensity.current
    val unit = r[4]
    if (unit <= 0f || r[3] <= r[1]) return
    // The card prints at 33 units with 19 units added between lines (CardPrint.bodyLayout).
    val spacing = remember { Paint().apply { typeface = CardType.regular; textSize = 33f }.fontSpacing }
    val style = with(density) {
        TextStyle(
            fontFamily = cardFamily,
            fontSize = (33f * unit).toSp(),
            lineHeight = ((spacing + 19f) * unit).toSp(),
            lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
            color = Color(0xFF2A241D),
        )
    }
    LaunchedEffect(Unit) { focus.requestFocus() }
    BasicTextField(
        value = value,
        onValueChange = onValue,
        textStyle = style,
        cursorBrush = SolidColor(Color(0xFFB08A3E)),
        modifier = Modifier
            .offset { IntOffset(r[0].roundToInt(), r[1].roundToInt()) }
            .size(with(density) { (r[2] - r[0]).toDp() }, with(density) { (r[3] - r[1]).toDp() })
            .focusRequester(focus),
    )
}

private val cardFamily by lazy { FontFamily(Typeface(CardType.regular)) }

/** A short line at the top of the screen for things the player should know (errors, mostly), for a few seconds. */
@Composable
fun Notice(text: String) {
    Box(Modifier.fillMaxWidth().statusBarsPadding().padding(top = 52.dp), contentAlignment = Alignment.TopCenter) {
        BasicText(
            text,
            style = TextStyle(fontFamily = FontFamily.Serif, fontSize = 13.sp, color = Color(0xE6E9E1CF)),
            maxLines = 3,
            modifier = Modifier
                .padding(horizontal = 24.dp)
                .background(Color(0xB3201A16), RoundedCornerShape(12.dp))
                .padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}
