package com.simpletavern.app.stage.session

import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Shader
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import com.simpletavern.app.stage.scene.CardPrint
import com.simpletavern.app.stage.scene.FullOverlay

/**
 * Full-screen reading's text, drawn by Android straight onto the screen over the card's paper (see
 * [FullOverlay]): the same layout the card's strip has, in the same place, so it takes over from the strip
 * without a jump, only sharper, in the ink as the lit card shows it ([CardPrint.FULL_INK]). It fades at the
 * window's ends as card.mat fades the strip.
 */
@Composable
fun FullText(overlay: FullOverlay) {
    val fade = remember { Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) } }
    Canvas(Modifier.fillMaxSize()) {
        if (!overlay.on) return@Canvas
        val strip = overlay.strip ?: return@Canvas
        val l = overlay.left; val t = overlay.top; val r = overlay.right; val b = overlay.bottom
        if (b <= t || r <= l) return@Canvas
        val px = overlay.px
        val scroll = overlay.scroll
        val band = CardPrint.FADE_BAND * px
        val topFade = (scroll / CardPrint.FADE_BAND).coerceIn(0f, 1f)
        val bottomFade = ((overlay.height - scroll - (b - t) / px) / CardPrint.FADE_BAND).coerceIn(0f, 1f)
        drawIntoCanvas { c ->
            val n = c.nativeCanvas
            val fades = topFade > 0f || bottomFade > 0f
            n.save()
            n.clipRect(l, t, r, b)
            if (fades) n.saveLayer(l, t, r, b, null)
            n.save()
            n.translate(l, t - scroll * px)
            strip.draw(n, px, CardPrint.FULL_INK)
            n.restore()
            fun fadeOut(from: Float, to: Float, strength: Float) {
                if (strength <= 0f) return
                fade.shader = LinearGradient(0f, from, 0f, to, 0xFF000000.toInt(), ((1f - strength) * 255).toInt() shl 24, Shader.TileMode.CLAMP)
                n.drawRect(l, minOf(from, to), r, maxOf(from, to), fade)
            }
            fadeOut(b - band, b, bottomFade)
            fadeOut(t + band, t, topFade)
            if (fades) n.restore()
            n.restore()
        }
    }
}
