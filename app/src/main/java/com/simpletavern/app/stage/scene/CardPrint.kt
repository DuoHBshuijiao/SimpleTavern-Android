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
    private val INK_FINISH = Color.rgb(0, 150, 110)
    // Matte back: rough, no clear coat, so it never glares when it faces the light; only its foil shines.
    private val MATTE_BACK = Color.rgb(0, 205, 0)

    class Side(val art: Bitmap, val finish: Bitmap) {
        fun recycle() { art.recycle(); finish.recycle() }
    }

    private const val S = PX_W / 768f

    private fun pair(): Triple<Bitmap, Bitmap, Pair<Canvas, Canvas>> {
        val a = Bitmap.createBitmap(PX_W, PX_H, Bitmap.Config.ARGB_8888)
        val f = Bitmap.createBitmap(PX_W, PX_H, Bitmap.Config.ARGB_8888)
        return Triple(a, f, Canvas(a).apply { scale(S, S) } to Canvas(f).apply { scale(S, S) })
    }

    private val serif: Typeface get() = CardType.regular
    private val serifBold: Typeface get() = CardType.bold

    /** Who a message card speaks for, printed as the suit under its number: red for the user, black for the rest. */
    enum class Suit(val glyph: String, val red: Boolean) { CHARACTER("♠", false), USER("♥", true), SYSTEM("♣", false) }

    // The body's window on the face: below the top-left index, above the bottom-right one.
    private const val BODY_X = 90f
    private const val BODY_Y = 184f
    private const val BODY_W = 588
    private const val BODY_H = 712f
    private const val BODY_SIZE = 33f
    private const val BODY_LEADING = 19f

    private val ART_INK = CardMarkdown.Ink(body = INK, muted = 0xFF6E5B47.toInt(), code = 0xFF4A3B2A.toInt(), foil = GOLD)
    private val FINISH_INK = CardMarkdown.Ink(body = INK_FINISH, muted = INK_FINISH, code = INK_FINISH, foil = FOIL)

    /**
     * A message card: [index] (the message's number) and [suit] in two corners, [markdown] in the window between.
     * Text that does not fit stops at the last whole line, which fades out as the cue to scroll.
     */
    fun face(index: Int, suit: Suit, markdown: String): Side {
        val (art, finish, cs) = pair()
        val (g, k) = cs
        paper(art)
        k.drawColor(PAPER_FINISH)
        for ((c, col) in listOf(g to GOLD, k to FOIL)) faceFrame(c, col)

        val number = index.toString()
        for (flip in listOf(false, true)) {
            for ((c, col) in listOf(g to if (suit.red) RED else INK, k to INK_FINISH)) {
                c.save()
                if (flip) c.rotate(180f, 384f, 536f)
                val p = text(col, 44f, serifBold).apply { textAlign = Paint.Align.CENTER }
                // Long numbers narrow to stay inside the frame.
                p.measureText(number).let { w -> if (w > 62f) p.textSize *= 62f / w }
                c.drawText(number, 80f, 112f, p)
                p.textSize = 34f; p.typeface = serif
                c.drawText(suit.glyph, 80f, 154f, p)
                c.restore()
            }
        }

        val body = CardMarkdown.render(markdown, gap = BODY_SIZE * 0.55f)
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = BODY_SIZE; typeface = serif }
        val layout = StaticLayout.Builder.obtain(body, 0, body.length, paint, BODY_W)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(BODY_LEADING, 1f)
            .build()
        var last = layout.lineCount - 1
        while (last > 0 && layout.getLineBottom(last) > BODY_H) last--
        val overflow = last < layout.lineCount - 1
        val shown = layout.getLineBottom(last).toFloat()
        // Fade over the last line's glyphs, not the leading or paragraph gap under them.
        val fade = if (overflow) LinearGradient(
            0f, layout.getLineTop(last).toFloat(), 0f, layout.getLineBaseline(last) + paint.descent(),
            0xB0000000.toInt(), 0x00000000, Shader.TileMode.CLAMP,
        ) else null
        for ((c, ink) in listOf(g to ART_INK, k to FINISH_INK)) {
            paint.color = ink.of(CardMarkdown.Role.BODY)
            c.save()
            c.translate(BODY_X, BODY_Y)
            c.clipRect(-BODY_X, 0f, BODY_W + 1f, shown)
            if (fade != null) c.saveLayer(-BODY_X, 0f, BODY_W + 1f, shown, null)
            CardMarkdown.Ink.with(ink) { layout.draw(c) }
            if (fade != null) {
                c.drawRect(-BODY_X, layout.getLineTop(last).toFloat(), BODY_W + 1f, shown, Paint().apply {
                    shader = fade; xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
                })
                c.restore()
            }
            c.restore()
        }
        return Side(art, finish)
    }

    /** Matte back: hue lattice, gold frames, and the deck's name set vertically in a cartouche. */
    fun back(name: String, hue: Int): Side {
        val (art, finish, cs) = pair()
        val (g, k) = cs
        g.drawRect(0f, 0f, 768f, 1072f, Paint().apply {
            shader = RadialGradient(384f, 536f, 750f, 0xFF1D1A22.toInt(), 0xFF0B0A0D.toInt(), Shader.TileMode.CLAMP)
        })
        k.drawColor(MATTE_BACK)

        g.save()
        g.clipPath(Path().apply { addRoundRect(RectF(60f, 60f, 708f, 1012f), 9f, 9f, Path.Direction.CW) })
        val lattice = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.3f; color = withAlpha(hue, 0.30f) }
        val s = 52f
        var y = 60f - s
        while (y < 1072f) { var x = 384f - s * 8; while (x < 768f) { g.drawCircle(x + s / 2, y + s / 2, s * 0.72f, lattice); x += s }; y += s }
        g.restore()

        // Cartouche for the vertical name.
        val chars = verticalName(name, 6)
        val pitch = 74f
        val boxH = chars.size * pitch + 70f
        val box = RectF(384f - 70f, 536f - boxH / 2, 384f + 70f, 536f + boxH / 2)
        g.drawRoundRect(box, 70f, 70f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF100E13.toInt() })
        k.drawRoundRect(box, 70f, 70f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = MATTE_BACK })

        for ((c, col) in listOf(g to GOLD, k to FOIL)) {
            val st = stroke(col, 3.4f)
            c.drawRoundRect(RectF(30f, 30f, 738f, 1042f), 20f, 20f, st)
            st.strokeWidth = 1.2f; c.drawRoundRect(RectF(46f, 46f, 722f, 1026f), 12f, 12f, st)
            st.strokeWidth = 1f; c.drawRoundRect(RectF(60f, 60f, 708f, 1012f), 9f, 9f, st)
            st.strokeWidth = 3f; c.drawRoundRect(box, 70f, 70f, st)
            val inner = RectF(box.left + 12f, box.top + 12f, box.right - 12f, box.bottom - 12f)
            st.strokeWidth = 1.1f; c.drawRoundRect(inner, 58f, 58f, st)
            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = col }
            for (sy in listOf(-1f, 1f)) {
                val tip = 536f + sy * (boxH / 2 + 26f)
                diamond(c, 384f, tip, 9f, fill)
                st.strokeWidth = 1.2f
                c.drawLine(384f, tip + sy * 14f, 384f, 536f + sy * (536f - 104f), st)
                c.drawCircle(384f, 536f + sy * (536f - 104f), 9f, st)
            }
            val p = text(col, 60f, serifBold).apply { textAlign = Paint.Align.CENTER }
            val top = 536f - (chars.size - 1) * pitch / 2
            chars.forEachIndexed { i, ch ->
                val fm = p.fontMetrics
                c.drawText(ch, 384f, top + i * pitch - (fm.ascent + fm.descent) / 2, p)
            }
        }
        return Side(art, finish)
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

    private fun faceFrame(c: Canvas, col: Int) {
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

    private fun verticalName(name: String, max: Int): List<String> {
        val cps = name.codePoints().toArray().map { String(Character.toChars(it)) }
        return if (cps.size <= max) cps else cps.take(max - 1) + "︙"
    }

    private fun diamond(c: Canvas, x: Float, y: Float, r: Float, p: Paint) {
        c.drawPath(Path().apply { moveTo(x, y - r * 1.414f); lineTo(x + r * 1.414f, y); lineTo(x, y + r * 1.414f); lineTo(x - r * 1.414f, y); close() }, p)
    }

    private fun stroke(col: Int, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = width; color = col }
    private fun text(col: Int, size: Float, tf: Typeface) = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = col; textSize = size; typeface = tf }
    private fun withAlpha(col: Int, a: Float) = (col and 0xFFFFFF) or ((a * 255).toInt() shl 24)
    private fun deg(rad: Float) = rad * 180f / PI.toFloat()
}
