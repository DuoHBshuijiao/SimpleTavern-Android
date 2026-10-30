package com.simpletavern.app.stage.layers

import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.ui.graphics.Color

/** The character's theme colour and two neighbours; drives the backdrop glow and the edge glow. */
data class StagePalette(val c0: Color, val c1: Color, val c2: Color) {
    /** sRGB components flattened for the backdrop material: r0 g0 b0 r1 g1 b1 r2 g2 b2. */
    fun toRgb() = floatArrayOf(c0.red, c0.green, c0.blue, c1.red, c1.green, c1.blue, c2.red, c2.green, c2.blue)

    companion object {
        val Default = StagePalette(Color(0xFFD0607E), Color(0xFF8A5AC8), Color(0xFFE8A070))
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun RuntimeShader.setPalette(p: StagePalette) {
    setFloatUniform("uC0", p.c0.red, p.c0.green, p.c0.blue)
    setFloatUniform("uC1", p.c1.red, p.c1.green, p.c1.blue)
    setFloatUniform("uC2", p.c2.red, p.c2.green, p.c2.blue)
}
