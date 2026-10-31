package com.simpletavern.app.stage.scene

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Full-screen text as the foreground draws it (see [SessionScene]): the strip's layout, the full-screen window
 * on screen ([left]..[right], [top]..[bottom], px), screen pixels per preview unit, and the scroll and height in
 * preview units. Snapshot state, set by the scene each frame, read only while drawing, so scrolling redraws
 * the text without recomposing anything.
 */
class FullOverlay {
    var on by mutableStateOf(false)
        private set
    var strip by mutableStateOf<CardPrint.Strip?>(null)
        private set
    var left by mutableFloatStateOf(0f); private set
    var top by mutableFloatStateOf(0f); private set
    var right by mutableFloatStateOf(0f); private set
    var bottom by mutableFloatStateOf(0f); private set
    var px by mutableFloatStateOf(1f); private set
    var scroll by mutableFloatStateOf(0f); private set
    var height by mutableFloatStateOf(0f); private set

    fun update(on: Boolean, strip: CardPrint.Strip?, left: Float, top: Float, right: Float, bottom: Float, px: Float, scroll: Float, height: Float) {
        if (this.on != on) this.on = on
        if (!on) return
        if (this.strip !== strip) this.strip = strip
        this.left = left; this.top = top; this.right = right; this.bottom = bottom
        this.px = px; this.scroll = scroll; this.height = height
    }
}
