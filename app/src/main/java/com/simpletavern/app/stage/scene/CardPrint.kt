package com.simpletavern.app.stage.scene

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Printing for card faces and backs, on any thread (it only draws into bitmaps; uploading is the caller's).
 * Each side is two bitmaps of the same size:
 * the art (sRGB colour) and the finish (linear: R metallic, G roughness, B clear coat),
 * drawn with the same strokes so foil lines up exactly with its metal mask.
 *
 * Coordinates follow the three.js preview (768 × 1072) and are scaled to the bitmap.
 */
object CardPrint {
    const val PX_W = 1024
    const val PX_H = 1430

    private const val GOLD = 0xFFC9A354.toInt()
    private const val INK = 0xFF2A241D.toInt()
    private const val RED = 0xFF8E2B2B.toInt()
    private const val PAPER = 0xFFECE4D2.toInt()

    // Finish values (0..255): what the shader reads as metallic / roughness / clear coat.
    private val FOIL = Color.rgb(255, 92, 0)
    private val PAPER_FINISH = Color.rgb(0, 200, 90)
    // Matte back: rough, no clear coat, so it never glares when it faces the light; only its foil shines.
    private val MATTE_BACK = Color.rgb(0, 205, 0)

    class Side(val art: Bitmap, val finish: Bitmap) {
        fun recycle() { art.recycle(); finish.recycle() }
    }

    private const val S = PX_W / 768f

    /** Art and finish bitmaps with canvases scaled to preview units; a side not asked for is a 1×1 stand-in. */
    private fun pair(art: Boolean = true, finish: Boolean = true): Triple<Bitmap, Bitmap, Pair<Canvas, Canvas>> {
        fun bitmap(full: Boolean) = Bitmap.createBitmap(if (full) PX_W else 1, if (full) PX_H else 1, Bitmap.Config.ARGB_8888)
        val a = bitmap(art)
        val f = bitmap(finish)
        return Triple(a, f, Canvas(a).apply { scale(S, S) } to Canvas(f).apply { scale(S, S) })
    }

    private val serif: Typeface get() = CardType.regular
    private val serifBold: Typeface get() = CardType.bold

    /** Who a message card speaks for, printed as the suit under its number: red for the user, black for the rest. */
    enum class Suit(val glyph: String, val red: Boolean) { CHARACTER("♠", false), USER("♥", true), SYSTEM("♣", false) }

    /** A text window on the face, in preview units (768 × 1072). */
    class Window(val x: Float, val y: Float, val w: Int, val h: Float) {
        val u0 get() = x / 768f
        val v0 get() = y / 1072f
        val u1 get() = (x + w) / 768f
        val v1 get() = (y + h) / 1072f
    }

    /** The body's window on the face: below the top-left index, above the bottom-right one. */
    val BODY = Window(90f, 184f, 588, 712f)

    /**
     * The window for full-screen reading (scene-spec §12): the card then fills the screen's height and runs off
     * both sides, so the text goes in the middle of the card that shows (the corners and their indices are off
     * screen), from just under the top frame (over where the head rule was; see card.mat) down to just above
     * the bottom rule. It is set smaller than on the card, in lines [FULL_LINE] wide (see [bodyStrip]).
     */
    val FULL = Window(180f, 80f, 408, 926f)
    /** Full-screen lines run this much wider than the card's (in card type), so their type is a size smaller. */
    val FULL_LINE = (588 * 1.15f).toInt()

    private val BODY_X = BODY.x
    private val BODY_W = BODY.w
    private val BODY_H = BODY.h
    /** The small print under the body stops short of the index in the bottom-right corner. */
    private const val HINT_W = 530f
    /** Height of the band at the bottom (and, once scrolled, the top) of the window over which text fades out. */
    const val FADE_BAND = 64f
    /**
     * The reader's body type size (feature G06), 1 being the card's own 33 units; the settings page sets it.
     * Faces ordered after a change print at the new size.
     */
    @Volatile var textScale = 1f
    /** Body type size and the space added between its lines, in card units. */
    val bodySize get() = 33f * textScale
    private val bodyLeading get() = 19f * textScale
    /** Tallest strip a texture may be; longer bodies are printed at a smaller scale. */
    private const val MAX_STRIP_PX = 16384

    private const val MUTED = 0xFF6E5B47.toInt()
    private const val CODE = 0xFF4A3B2A.toInt()
    private val ART_INK = CardMarkdown.Ink(body = INK, muted = MUTED, code = CODE, foil = GOLD)

    /**
     * How the scene lights the card in full-screen reading, per channel (linear): what the ink printed on the strip
     * is multiplied by before tone mapping. Measured on the emulator (2026-11-02) from the paper on screen,
     * (120, 111, 94) for paper ECE4D2, and checked against the italic ink: predicted (47, 31, 5), measured
     * (48, 31, 5). Re-measure if the full-screen pose or the lights change: tools/stage-shots/lit-ink.py.
     */
    private val FULL_LIGHT = floatArrayOf(0.271f, 0.256f, 0.235f)

    /**
     * The ink full-screen reading draws straight on the screen ([FullOverlay]): each colour as it comes out of the
     * scene on the lit card, so the text keeps its colour when the screen takes over from the card's strip (it
     * used to be the raw ink, and the mid-tone italic jumped lighter at the handoff).
     */
    val FULL_INK = CardMarkdown.Ink(body = lit(INK), muted = lit(MUTED), code = lit(CODE), foil = lit(GOLD))

    /** [argb] lit by [FULL_LIGHT] and tone mapped as the scene's colour grading does (PBR Neutral). */
    private fun lit(argb: Int): Int {
        fun decode(c: Int): Float = (c / 255f).let { if (it <= 0.04045f) it / 12.92f else ((it + 0.055f) / 1.055f).pow(2.4f) }
        fun encode(l: Float): Int = l.coerceIn(0f, 1f).let { if (it <= 0.0031308f) it * 12.92f else 1.055f * it.pow(1f / 2.4f) - 0.055f }
            .let { (it * 255f).roundToInt() }
        val c = floatArrayOf(decode(Color.red(argb)), decode(Color.green(argb)), decode(Color.blue(argb)))
        for (i in 0..2) c[i] *= FULL_LIGHT[i]
        // Khronos PBR Neutral, as Filament's PBRNeutralToneMapper.
        val x = minOf(c[0], c[1], c[2])
        val offset = if (x < 0.08f) x - 6.25f * x * x else 0.04f
        for (i in 0..2) c[i] -= offset
        val peak = maxOf(c[0], c[1], c[2])
        val start = 0.8f - 0.04f
        if (peak >= start) {
            val d = 1f - start
            val newPeak = 1f - d * d / (peak + d - start)
            val g = 1f - 1f / (0.15f * (peak - newPeak) + 1f)
            for (i in 0..2) c[i] = c[i] * newPeak / peak * (1f - g) + newPeak * g
        }
        return Color.argb(Color.alpha(argb), encode(c[0]), encode(c[1]), encode(c[2]))
    }

    /**
     * A message card: [index] (the message's number) and [suit] in two corners, [markdown] in the window between.
     * Text that does not fit is cut at the bottom of the window, fading out over the last band as the cue to
     * scroll (scrolling itself shows a [Strip] of the body instead, see [bodyStrip]).
     */
    fun face(index: Int, suit: Suit, markdown: String) = Side(faceArt(index, suit, markdown), faceFinish())

    /**
     * The finish shared by every face: paper, and foil where the frame is. Ink is left at the paper's finish,
     * so one map serves all cards and only the art differs from card to card.
     */
    fun faceFinish(): Bitmap {
        val (_, finish, cs) = pair(art = false)
        val k = cs.second
        k.drawColor(PAPER_FINISH)
        faceFrame(k, FOIL)
        return finish
    }

    /**
     * The art of a face, its body scrolled down [scroll] preview units (where it was last read to); without an
     * [index] it is a blank face, paper and frame only, without the head rule: the paper that card.mat lays
     * under scrolling text (the rule's foil still shows from the finish wherever there is no text window).
     * [hint] is a line of small print under the window (how to use the card).
     */
    fun faceArt(index: Int?, suit: Suit?, markdown: String?, scroll: Float = 0f, hint: String? = null): Bitmap {
        val (art, _, cs) = pair(finish = false)
        val g = cs.first
        paper(art)
        faceFrame(g, GOLD, rule = index != null)
        if (index == null || suit == null) return art

        val number = index.toString()
        for (flip in listOf(false, true)) {
            g.save()
            if (flip) g.rotate(180f, 384f, 536f)
            val p = text(if (suit.red) RED else INK, 44f, serifBold).apply { textAlign = Paint.Align.CENTER }
            // Long numbers narrow to stay inside the frame.
            p.measureText(number).let { w -> if (w > 62f) p.textSize *= 62f / w }
            g.drawText(number, 80f, 112f, p)
            p.textSize = 34f; p.typeface = serif
            g.drawText(suit.glyph, 80f, 154f, p)
            g.restore()
        }
        if (hint != null) {
            // A long line (a reply's figures) is set smaller, and smaller still if that does not fit.
            val p = text(ART_INK.of(CardMarkdown.Role.MUTED), if (hint.length > 16) 18f else 22f, serif).apply { textAlign = Paint.Align.CENTER; letterSpacing = 0.4f }
            val wide = p.measureText(hint)
            if (wide > HINT_W) p.textSize *= HINT_W / wide
            g.drawText(hint, 384f, 960f, p)
        }
        if (markdown.isNullOrEmpty()) return art

        val layout = bodyLayout(markdown, BODY_W)
        val height = layout.height.toFloat()
        val top = scroll.coerceIn(0f, (height - BODY_H).coerceAtLeast(0f))
        g.save()
        g.translate(BODY_X, BODY.y)
        g.clipRect(-BODY_X, 0f, BODY_W + 1f, BODY_H)
        // The bands fade as card.mat fades a scrolling strip, so the printed face and the strip match where one
        // takes over from the other: fully once a band's worth is hidden, less for text that only just overflows.
        val topFade = (top / FADE_BAND).coerceIn(0f, 1f)
        val bottomFade = ((height - top - BODY_H) / FADE_BAND).coerceIn(0f, 1f)
        val fades = topFade > 0f || bottomFade > 0f
        if (fades) g.saveLayer(-BODY_X, 0f, BODY_W + 1f, BODY_H, null)
        g.save()
        g.translate(0f, -top)
        CardMarkdown.Ink.with(ART_INK) { layout.draw(g) }
        g.restore()
        fun fade(from: Float, to: Float, strength: Float) {
            if (strength <= 0f) return
            g.drawRect(-BODY_X, minOf(from, to), BODY_W + 1f, maxOf(from, to), Paint().apply {
                shader = LinearGradient(0f, from, 0f, to, 0xFF000000.toInt(), alpha(1f - strength), Shader.TileMode.CLAMP)
                xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
            })
        }
        fade(BODY_H - FADE_BAND, BODY_H, bottomFade)
        fade(FADE_BAND, 0f, topFade)
        if (fades) g.restore()
        g.restore()
        return art
    }

    /**
     * The whole body of a message for [window] on a transparent strip, [height] tall in preview units, for
     * scrolling: laid out as on the card and set [size] times as large.
     */
    class Strip(val bitmap: Bitmap, val height: Float, val window: Window, private val size: Float, private val layout: StaticLayout) {
        val overflows get() = height > window.h

        /** The id of the box (a reply's reasoning or tool call) [y] preview units down the strip, if one is there. */
        fun processAt(y: Float): Int? = synchronized(layout) {
            val at = y / size
            if (at < 0f || at >= layout.height) return null
            val line = layout.getLineForVertical(at.toInt())
            CardMarkdown.processAt(layout.text, layout.getLineStart(line))?.id
        }
        private val maxScroll get() = (height - window.h).coerceAtLeast(0f)

        /** Draws the body on [c] (any thread) as the strip has it, at [pxPerUnit] screen pixels a preview unit, in [ink]. */
        fun draw(c: Canvas, pxPerUnit: Float, ink: CardMarkdown.Ink = ART_INK) {
            c.save()
            c.scale(pxPerUnit * size, pxPerUnit * size)
            // Plain runs print in the layout's own paint colour, not through a role: it changes with the ink.
            synchronized(layout) {
                val paint = layout.paint
                val before = paint.color
                paint.color = ink.of(CardMarkdown.Role.BODY)
                try { CardMarkdown.Ink.with(ink) { layout.draw(c) } } finally { paint.color = before }
            }
            c.restore()
        }

        /**
         * The scroll here that puts at the top of the window what [other] (the same body, maybe in other lines)
         * has there scrolled down [scroll]: the same character, as far into its line.
         */
        fun scrollLike(other: Strip, scroll: Float): Float {
            if (scroll >= other.maxScroll - 0.5f && other.maxScroll > 0f) return maxScroll
            val o = other.layout
            val y = scroll / other.size
            val line = o.getLineForVertical(y.toInt())
            val frac = ((y - o.getLineTop(line)) / (o.getLineBottom(line) - o.getLineTop(line)).coerceAtLeast(1)).coerceIn(0f, 1f)
            val mine = layout.getLineForOffset(o.getLineStart(line))
            val top = layout.getLineTop(mine) + frac * (layout.getLineBottom(mine) - layout.getLineTop(mine))
            return (top * size).coerceIn(0f, maxScroll)
        }
    }

    /**
     * The body for [window] as a [Strip], printed at [pxPerUnit] (less if it would be too tall). It is laid out
     * in card type in lines [line] wide and scaled to the window's width, so a narrower window (full screen)
     * still shows at least as many characters a line as the card, only smaller.
     */
    fun bodyStrip(markdown: String, window: Window = BODY, pxPerUnit: Float = S, line: Int = BODY_W): Strip {
        val layout = bodyLayout(markdown, line)
        val size = window.w.toFloat() / line
        val height = (layout.height * size).coerceAtLeast(1f)
        val scale = minOf(pxPerUnit, MAX_STRIP_PX / height)
        val bitmap = Bitmap.createBitmap((window.w * scale).toInt(), (height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val c = Canvas(bitmap).apply { scale(scale * size, scale * size) }
        CardMarkdown.Ink.with(ART_INK) { layout.draw(c) }
        return Strip(bitmap, height, window, size, layout)
    }

    private fun bodyLayout(markdown: String, width: Int): StaticLayout {
        val body = CardMarkdown.render(markdown, gap = bodySize * 0.55f)
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = bodySize; typeface = serif; color = ART_INK.of(CardMarkdown.Role.BODY) }
        return StaticLayout.Builder.obtain(body, 0, body.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(bodyLeading, 1f)
            .build()
    }

    private fun alpha(a: Float) = ((a * 255).toInt().coerceIn(0, 255)) shl 24

    /**
     * A card held in the hand at the bottom of the screen (scene-spec §1): only its top shows, so its [label]
     * is set large near the top edge, between two short rules.
     */
    fun handFace(label: String): Bitmap {
        val (art, _, cs) = pair(finish = false)
        val g = cs.first
        paper(art)
        faceFrame(g, GOLD)
        val p = text(INK, 86f, serifBold).apply { textAlign = Paint.Align.CENTER; letterSpacing = 0.3f }
        g.drawText(label, 384f, 300f, p)
        val rule = stroke(GOLD, 2f)
        g.drawLine(200f, 352f, 344f, 352f, rule); g.drawLine(424f, 352f, 568f, 352f, rule)
        diamond(g, 384f, 352f, 6f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = GOLD })
        return art
    }

    /**
     * What a back says (scene-spec §1): the deck's [title] down the middle, the line above it ([over]: whose deck
     * it is) and the small print at its foot ([footer]: how long, when last played, on which model).
     */
    data class BackInfo(val title: String, val over: String? = null, val footer: List<String> = emptyList())

    /**
     * Matte back: hue lattice and gold frames; [info]'s title set vertically in one or two columns between
     * hairlines, its line above and small print below. All the type is gold ink, not foil: the finish carries
     * only the frames, so every back can share one (the floor's backs do).
     */
    fun back(info: BackInfo, hue: Int): Side {
        val (art, finish, cs) = pair()
        drawBack(cs.first, cs.second, info, hue)
        return Side(art, finish)
    }

    /**
     * The art of a back only, [width] pixels wide: for decks lying on the floor, which show small, so many fit in
     * memory. Every back shares one finish, [back]'s.
     */
    fun backArt(info: BackInfo, hue: Int, width: Int): Bitmap {
        val art = Bitmap.createBitmap(width, width * PX_H / PX_W, Bitmap.Config.ARGB_8888)
        drawBack(Canvas(art).apply { scale(width / 768f, width / 768f) }, null, info, hue)
        return art
    }

    /** Draws a back on the art canvas [g] and, if given, the finish canvas [k], both in preview units. */
    private fun drawBack(g: Canvas, k: Canvas?, info: BackInfo, hue: Int) {
        g.drawRect(0f, 0f, 768f, 1072f, Paint().apply {
            shader = RadialGradient(384f, 536f, 750f, 0xFF1D1A22.toInt(), 0xFF0B0A0D.toInt(), Shader.TileMode.CLAMP)
        })
        k?.drawColor(MATTE_BACK)

        g.save()
        g.clipPath(Path().apply { addRoundRect(RectF(60f, 60f, 708f, 1012f), 9f, 9f, Path.Direction.CW) })
        val lattice = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.3f; color = withAlpha(hue, 0.22f) }
        val s = 52f
        var y = 60f - s
        while (y < 1072f) { var x = 384f - s * 8; while (x < 768f) { g.drawCircle(x + s / 2, y + s / 2, s * 0.72f, lattice); x += s }; y += s }
        // A dark field down the middle for the title, so the lattice never runs through the type.
        g.drawRect(RectF(150f, 214f, 618f, 842f), Paint().apply {
            shader = LinearGradient(150f, 0f, 618f, 0f, intArrayOf(0x000C0B0E, 0xF00C0B0E.toInt(), 0xF00C0B0E.toInt(), 0x000C0B0E), floatArrayOf(0f, 0.22f, 0.78f, 1f), Shader.TileMode.CLAMP)
        })
        g.restore()

        // Frames and rules: foil on the finish, gold on the art. The same on every back.
        for ((c, col) in listOfNotNull(g to GOLD, k?.let { it to FOIL })) {
            val st = stroke(col, 3.4f)
            c.drawRoundRect(RectF(30f, 30f, 738f, 1042f), 20f, 20f, st)
            st.strokeWidth = 1.2f; c.drawRoundRect(RectF(46f, 46f, 722f, 1026f), 12f, 12f, st)
            st.strokeWidth = 1f; c.drawRoundRect(RectF(60f, 60f, 708f, 1012f), 9f, 9f, st)
            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = col }
            // The head and foot rules, a diamond in the middle of each.
            st.strokeWidth = 1.4f
            for (ry in listOf(196f, 860f)) {
                c.drawLine(120f, ry, 360f, ry, st); c.drawLine(408f, ry, 648f, ry, st)
                diamond(c, 384f, ry, 7f, fill)
            }
            for ((x, yy) in listOf(96f to 96f, 672f to 96f, 96f to 976f, 672f to 976f)) diamond(c, x, yy, 6f, fill)
        }

        val ink = GOLD
        // Above: whose deck.
        info.over?.takeIf { it.isNotBlank() }?.let { over ->
            val p = text(withAlpha(ink, 0.85f), 40f, serif).apply { textAlign = Paint.Align.CENTER; letterSpacing = 0.18f }
            fitWidth(p, over, 520f)
            g.drawText(ellipsize(p, over, 520f), 384f, 160f, p)
        }

        // A title mostly in Latin letters is set across, in lines: letters stood one above the other read badly.
        val marks = info.title.codePoints().toArray().filter { !Character.isWhitespace(it) }
        val cjk = marks.isNotEmpty() && marks.count { Character.UnicodeScript.of(it) in CJK_SCRIPTS } >= marks.size * 0.6f
        if (!cjk && info.title.isNotBlank()) {
            val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; textSize = 58f; typeface = serifBold; letterSpacing = 0.04f }
            val lay = StaticLayout.Builder.obtain(info.title, 0, info.title.length, tp, 440)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setLineSpacing(8f, 1f)
                .setMaxLines(5)
                .setEllipsize(android.text.TextUtils.TruncateAt.END)
                .build()
            g.save()
            g.translate(384f - 220f, 528f - lay.height / 2f)
            lay.draw(g)
            g.restore()
        } else drawVerticalTitle(g, info.title, ink)

        // The foot: small print, a line each.
        val small = text(withAlpha(ink, 0.8f), 34f, serif).apply { textAlign = Paint.Align.CENTER; letterSpacing = 0.06f }
        info.footer.filter { it.isNotBlank() }.take(2).forEachIndexed { i, line ->
            if (i == 1) { small.textSize = 28f; small.color = withAlpha(ink, 0.6f) }
            g.drawText(ellipsize(small, line, 540f), 384f, 916f + i * 44f, small)
        }
    }

    private val CJK_SCRIPTS = setOf(Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL)

    /** [title] set vertically: one column, or two read right to left, between hairlines. */
    private fun drawVerticalTitle(g: Canvas, title: String, ink: Int) {
        val cps = title.codePoints().toArray().map { String(Character.toChars(it)) }.filter { it.isNotBlank() }
        val perCol = 8
        val cols = if (cps.size <= perCol) 1 else 2
        val chars = if (cps.size <= perCol * cols) cps else cps.take(perCol * cols - 1) + "︙"
        // A short title is set larger.
        val size = when { cols == 2 -> 58f; chars.size <= 5 -> 84f; else -> 66f }
        val pitch = when { cols == 2 -> 68f; chars.size <= 5 -> 94f; else -> 74f }
        val colGap = 96f
        val p = text(ink, size, serifBold).apply { textAlign = Paint.Align.CENTER }
        val fm = p.fontMetrics
        val columns = chars.chunked(if (cols == 1) perCol else (chars.size + 1) / 2)
        val centreY = 528f
        columns.forEachIndexed { ci, list ->
            val x = if (columns.size == 1) 384f else 384f + colGap / 2 - ci * colGap
            val top = centreY - (list.size - 1) * pitch / 2
            list.forEachIndexed { i, ch -> g.drawText(ch, x, top + i * pitch - (fm.ascent + fm.descent) / 2, p) }
        }
        if (columns.isNotEmpty()) {
            val span = (columns.maxOf { it.size } - 1) * pitch + size
            val hair = stroke(withAlpha(ink, 0.55f), 1.2f)
            val half = if (columns.size == 1) size * 0.5f + 38f else 70f + colGap / 2
            for (sx in listOf(-1f, 1f)) g.drawLine(384f + sx * half, centreY - span / 2, 384f + sx * half, centreY + span / 2, hair)
        }
    }

    /** Shrinks [p] until [s] fits [w], down to three quarters of its size. */
    private fun fitWidth(p: Paint, s: String, w: Float) {
        val m = p.measureText(s)
        if (m > w) p.textSize *= maxOf(0.75f, w / m)
    }

    /** [s] cut with an ellipsis to fit [w] in [p]. */
    private fun ellipsize(p: Paint, s: String, w: Float): String {
        if (p.measureText(s) <= w) return s
        var n = s.length
        while (n > 1 && p.measureText(s, 0, n) + p.measureText("…") > w) n--
        return s.take(n) + "…"
    }

    /** Floor tile of the home grid: dark slate, faint inset rule, gold corner ticks, and the card slot. */
    fun floorTile(): Bitmap {
        val w = 512; val h = 676
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val px = IntArray(w * h)
        val r = Random(11)
        for (i in px.indices) {
            val n = ((r.nextFloat() - 0.5f) * 9f).toInt()
            val v = 0x2A + n
            px[i] = Color.rgb(v, v - 1, v + 2)
        }
        b.setPixels(px, 0, w, 0, 0, w, h)
        val c = Canvas(b)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), stroke(0xFF050506.toInt(), 14f))
        c.drawRect(10f, 10f, w - 10f, h - 10f, stroke(0x09FFFFFF, 3f))
        c.drawRoundRect(RectF(40f, 40f, w - 40f, h - 40f), 10f, 10f, stroke(withAlpha(GOLD, 0.16f), 2f))
        val tick = stroke(withAlpha(GOLD, 0.36f), 2.8f)
        for ((x, y, sx, sy) in listOf(
            floatArrayOf(28f, 28f, 1f, 1f), floatArrayOf(w - 28f, 28f, -1f, 1f),
            floatArrayOf(28f, h - 28f, 1f, -1f), floatArrayOf(w - 28f, h - 28f, -1f, -1f),
        ).map { it.toList() }) {
            c.drawPath(Path().apply { moveTo(x + sx * 24f, y); lineTo(x, y); lineTo(x, y + sy * 24f) }, tick)
        }
        val cw = Card.W / 0.94f * w; val ch = Card.H / 1.24f * h
        c.drawRoundRect(RectF((w - cw) / 2 - 6, (h - ch) / 2 - 6, (w + cw) / 2 + 6, (h + ch) / 2 + 6), 16f, 16f, stroke(0x8C000000.toInt(), 6f))
        return b
    }

    private fun faceFrame(c: Canvas, col: Int, rule: Boolean = true) {
        val st = stroke(col, 3.4f)
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = col }
        c.drawRoundRect(RectF(30f, 30f, 738f, 1042f), 20f, 20f, st)
        st.strokeWidth = 1.2f; c.drawRoundRect(RectF(42f, 42f, 726f, 1030f), 12f, 12f, st)
        for ((x, y, sx, sy) in listOf(floatArrayOf(726f, 42f, -1f, 1f), floatArrayOf(42f, 1030f, 1f, -1f)).map { it.toList() }) {
            c.save(); c.translate(x, y); c.scale(sx, sy)
            st.strokeWidth = 1.4f
            c.drawArc(RectF(-60f, -60f, 60f, 60f), deg(0.05f), deg(PI.toFloat() / 2 - 0.1f), false, st)
            c.drawArc(RectF(-70f, -70f, 70f, 70f), deg(0.16f), deg(PI.toFloat() / 2 - 0.32f), false, st)
            diamond(c, 44f, 44f, 5f, fill)
            c.drawArc(RectF(-22f, -22f, 22f, 22f), 0f, 90f, false, st)
            c.restore()
        }
        for (y in listOf(42f, 1030f)) diamond(c, 384f, y, 6f, fill)
        if (!rule) return
        st.strokeWidth = 1.2f
        c.drawLine(292f, 150f, 372f, 150f, st); c.drawLine(396f, 150f, 476f, 150f, st)
        diamond(c, 384f, 150f, 4f, fill)
    }

    /** Ivory card stock: grain, a few fibres, and a faint warm vignette. */
    private fun paper(b: Bitmap) {
        val w = b.width; val h = b.height
        val px = IntArray(w * h)
        val r = Random(7)
        val pr = Color.red(PAPER); val pg = Color.green(PAPER); val pb = Color.blue(PAPER)
        for (i in px.indices) {
            val n = (r.nextFloat() - 0.5f) * 9f
            px[i] = Color.rgb((pr + n).toInt(), (pg + n).toInt(), (pb + n * 0.85f).toInt())
        }
        b.setPixels(px, 0, w, 0, 0, w, h)
        val c = Canvas(b); c.scale(S, S)
        val fibre = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = withAlpha(0xFF6D5C40.toInt(), 0.045f) }
        repeat(280) {
            fibre.strokeWidth = r.nextFloat() * 1.1f + 0.3f
            val x = r.nextFloat() * 768f; val y = r.nextFloat() * 1072f; val a = r.nextFloat() * PI.toFloat()
            c.drawPath(Path().apply {
                moveTo(x, y)
                quadTo(x + cos(a) * 18 + r.nextFloat() * 9, y + sin(a) * 18, x + cos(a) * 38, y + sin(a) * 38)
            }, fibre)
        }
        c.drawRect(0f, 0f, 768f, 1072f, Paint().apply {
            shader = RadialGradient(384f, 536f, 836f, intArrayOf(0x00000000, 0x00000000, 0x2B5A401E), floatArrayOf(0f, 0.28f, 1f), Shader.TileMode.CLAMP)
        })
    }

    private fun diamond(c: Canvas, x: Float, y: Float, r: Float, p: Paint) {
        c.drawPath(Path().apply { moveTo(x, y - r * 1.414f); lineTo(x + r * 1.414f, y); lineTo(x, y + r * 1.414f); lineTo(x - r * 1.414f, y); close() }, p)
    }

    private fun stroke(col: Int, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = width; color = col }
    private fun text(col: Int, size: Float, tf: Typeface) = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = col; textSize = size; typeface = tf }
    private fun withAlpha(col: Int, a: Float) = (col and 0xFFFFFF) or ((a * 255).toInt() shl 24)
    private fun deg(rad: Float) = rad * 180f / PI.toFloat()
}
