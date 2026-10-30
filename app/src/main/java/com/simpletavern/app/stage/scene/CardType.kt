package com.simpletavern.app.stage.scene

import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.fonts.FontStyle
import android.graphics.fonts.SystemFonts
import android.os.Build
import android.util.Log
import java.util.Locale

/**
 * Typefaces for card printing: a serif for Latin and a serif for Chinese (scene-spec §21).
 *
 * `Typeface.SERIF` alone is not enough: Chinese falls back by locale, and depending on the ROM that lands on
 * the system sans (HyperOS's MiSans, say). So the Chinese serif that AOSP ships (Noto Serif CJK, the same
 * design as Source Han Serif) is looked up among the system fonts and chained explicitly after the Latin serif.
 * Without it (or before Android 10) printing falls back to `Typeface.SERIF`.
 */
object CardType {
    val regular: Typeface by lazy { build(bold = false) }
    val bold: Typeface by lazy { build(bold = true) }

    /** What [regular] resolved to, for the log. */
    var description = "serif"
        private set

    private fun build(bold: Boolean): Typeface {
        val fallback = Typeface.create(Typeface.SERIF, if (bold) Typeface.BOLD else Typeface.NORMAL)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return fallback
        return try {
            val fonts = SystemFonts.getAvailableFonts()
            val cjk = fonts.filter { f -> CJK_SERIF.any { f.file?.name?.contains(it, ignoreCase = true) == true } }
            // A .ttc holds Japanese, Korean, Simplified and Traditional; take the Simplified Chinese face.
            val han = cjk.firstOrNull { f -> f.localeList.let { l -> (0 until l.size()).any { l[it].matchesHans() } } }
                ?: cjk.firstOrNull { it.ttcIndex == 2 } ?: cjk.firstOrNull()
            val latin = fonts.firstOrNull { it.file?.name == if (bold) "NotoSerif-Bold.ttf" else "NotoSerif-Regular.ttf" }
            if (han == null) return fallback
            val families = listOfNotNull(latin, han).map { f ->
                FontFamily.Builder(Font.Builder(f.file!!).setTtcIndex(f.ttcIndex).build()).build()
            }
            val builder = Typeface.CustomFallbackBuilder(families[0])
            families.drop(1).forEach(builder::addCustomFallback)
            if (!bold) description = listOfNotNull(latin?.file?.name, "${han.file?.name}#${han.ttcIndex}").joinToString(" + ")
            // AOSP ships the CJK serif in one weight; asking for bold lets the text stack embolden it
            // (it fakes bold when the matched face is two weights lighter), while Latin uses its real bold.
            if (bold) builder.setStyle(FontStyle(FontStyle.FONT_WEIGHT_BOLD, FontStyle.FONT_SLANT_UPRIGHT))
            builder.setSystemFallback("serif").build()
        } catch (e: Exception) {
            Log.w("Stage", "serif lookup failed", e)
            fallback
        }
    }

    private fun Locale.matchesHans() = language == "zh" && (script == "Hans" || country == "CN")

    private val CJK_SERIF = listOf("NotoSerifCJK", "SourceHanSerif", "NotoSerifSC", "NotoSerifHans")
}
