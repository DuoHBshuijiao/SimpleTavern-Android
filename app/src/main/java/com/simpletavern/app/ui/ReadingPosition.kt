package com.simpletavern.app.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.Ledger
import com.simpletavern.app.stage.pages.SearchHit
import com.simpletavern.app.stage.session.StageCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import kotlin.math.abs

internal data class HitLine(val top: Float, val height: Float)

internal class HitAnchor {
    var text by mutableStateOf<LayoutCoordinates?>(null)
    var line by mutableStateOf<HitLine?>(null)
    var released by mutableStateOf(false)
}

internal class ReadingViewport {
    var coordinates by mutableStateOf<LayoutCoordinates?>(null)
    var highlightedKey by mutableStateOf<String?>(null)
    val flash = Animatable(0f)

    @Composable
    fun highlight(key: String): Modifier {
        if (highlightedKey != key) return Modifier
        val color = Ledger.accent
        return Modifier.drawWithContent {
            drawContent()
            drawRoundRect(color, cornerRadius = CornerRadius(16.dp.toPx()), alpha = flash.value * .16f)
        }
    }
}

internal suspend fun LazyListState.revealCard(index: Int) {
    scrollToItem(index)
    val layout = layoutInfo
    val height = layout.visibleItemsInfo.find { it.index == index }?.size ?: return
    val available = layout.viewportSize.height - layout.beforeContentPadding - layout.afterContentPadding
    if (height > available && available > 0) scrollToItem(index, height - available)
}

internal fun List<StageCard>.indexOfNode(id: String) = indexOfLast { it.nodeId == id || id in it.runNodes }

// Reverse layout moves the text down for a positive scroll. Keep a little preceding context.
internal fun lineCorrection(top: Float, lineHeight: Float, viewportHeight: Int) =
    (viewportHeight - lineHeight).coerceAtLeast(0f) * .25f - top

private fun LazyListLayoutInfo.topOf(key: Any): Int? {
    val item = visibleItemsInfo.firstOrNull { it.key == key } ?: return null
    return viewportEndOffset - item.offset - item.size
}

/**
 * First mount the selected row, then position its actual text line. A version preview and the
 * selected bubble need not have the same width, header, tools or font. Never use clipped bounds.
 */
@Composable
internal fun TrackReading(
    state: LazyListState, viewport: ReadingViewport, cards: List<StageCard>, hit: SearchHit?,
    anchor: HitAnchor?, jumpNodeId: String?, pendingHistory: Boolean, onJumped: (Boolean) -> Unit,
) {
    val latestJumped by rememberUpdatedState(onJumped)
    val latestAnchor by rememberUpdatedState(anchor)
    val jumping by rememberUpdatedState(jumpNodeId != null)
    LaunchedEffect(state) {
        state.interactionSource.interactions.collect {
            if (it is DragInteraction.Start) latestAnchor?.released = true
        }
    }
    LaunchedEffect(state, jumpNodeId, pendingHistory) {
        if (jumpNodeId == null || pendingHistory) return@LaunchedEffect
        val index = withContext(Dispatchers.Default) { cards.indexOfNode(jumpNodeId) }
        if (index >= 0) {
            state.revealCard(cards.lastIndex - index)
            viewport.highlightedKey = cards[index].key
        }
        latestJumped(index >= 0)
    }
    LaunchedEffect(viewport.highlightedKey) {
        if (viewport.highlightedKey == null) return@LaunchedEffect
        viewport.flash.snapTo(1f)
        delay(650)
        viewport.flash.animateTo(0f, tween(420))
        viewport.highlightedKey = null
    }

    LaunchedEffect(state, anchor) {
        if (anchor == null || hit == null) return@LaunchedEffect
        val place = cards.lastIndex - hit.card
        if (state.layoutInfo.visibleItemsInfo.none { it.key == cards[hit.card].key }) state.scrollToItem(place)
        // Re-evaluate on IME resize and text reflow. Manual scroll always wins until another hit.
        snapshotFlow {
            if (anchor.released || anchor.text == null || viewport.coordinates == null) null
            else anchor.line?.let { it to state.layoutInfo.viewportSize }
        }.collectLatest { target ->
            val (line, size) = target ?: return@collectLatest
            if (size.height <= 0) return@collectLatest
            repeat(3) {
                withFrameNanos { }
                val list = viewport.coordinates ?: return@collectLatest
                val text = anchor.text ?: return@collectLatest
                if (!list.isAttached || !text.isAttached || anchor.released) return@collectLatest
                val top = list.localPositionOf(text, Offset(0f, line.top)).y
                val delta = lineCorrection(top, line.height, list.size.height)
                if (!delta.isFinite() || abs(delta) < 1f || abs(state.scrollBy(delta)) < 1f) return@collectLatest
            }
        }
    }

    LaunchedEffect(state) {
        // Away from the latest message, preserve the top line during IME/composer height changes.
        // At the bottom retain the default reverse-layout end anchoring, including while streaming.
        var previous = state.layoutInfo
        snapshotFlow { state.layoutInfo }.collect { current ->
            val old = previous
            previous = current
            val before = old.viewportSize
            val after = current.viewportSize
            if (before == after || before.width != after.width || before.height == 0 || after.height == 0 ||
                latestAnchor?.released == false || jumping || state.isScrollInProgress || !state.canScrollBackward
            ) return@collect
            // At the beginning of history the list may already have clamped the new position.
            // Compare a shared visible row to avoid applying the viewport delta twice.
            val key = old.visibleItemsInfo.firstOrNull()?.key ?: return@collect
            val from = old.topOf(key) ?: return@collect
            val to = current.topOf(key) ?: return@collect
            if (from != to) state.scrollBy((from - to).toFloat())
        }
    }
}
