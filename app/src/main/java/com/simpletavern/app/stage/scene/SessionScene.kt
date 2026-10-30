package com.simpletavern.app.stage.scene

import android.opengl.Matrix
import com.google.android.filament.Camera
import com.google.android.filament.Engine
import com.google.android.filament.LightManager
import com.google.android.filament.Scene
import com.google.android.filament.TextureSampler
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

/**
 * A session as the vertical flip column (scene-spec §9, dev-plan stage 2), read only.
 *
 * [ColumnLayout] gives every card's pose from the reading position, which moves on a spring: the finger drags
 * it directly, and a release flings it to a whole card. Only the cards near the reading position are drawn one
 * by one (a pool of bodies reassigned as it moves); everything beyond is tight and drawn as two solid blocks,
 * the older cards face down above, the newer ones face up below (scene-spec §20).
 *
 * The camera is the preview's session rig: a wide lens at eye level with the reading slot, close enough that the
 * card fills about half the screen height, so the neighbours show above and below in perspective.
 */
class SessionScene(
    private val engine: Engine,
    private val scene: Scene,
    private val camera: Camera,
    kit: CardKit,
    private val cards: Int,
    private val faces: FacePool,
    /** Card i's whole body laid out for a window, printed at a given pixels per unit; on a background thread. */
    private val strip: (Int, CardPrint.Window, Float) -> CardPrint.Strip,
    /** The face of the 「收牌」 card held in the hand. */
    hand: CardSide,
    /** First reading position; the newest card when null. */
    start: Float? = null,
) {
    private val sampler = kit.sampler
    private val blank = kit.blank
    // The floating cards throw no shadow: with the key light in front and the stacks set back behind the reading
    // slot, the standing card would lay a large hard shadow across the card below it.
    private val bodies = List(WINDOW * 2 + 1) {
        CardBody(engine, kit.mesh, kit.cardMaterial, kit.edgeMaterial).also { it.print(kit.blank, kit.back, sampler); it.castsShadow = false }
    }
    private val older = CardBody(engine, kit.mesh, kit.cardMaterial, kit.edgeMaterial, maxCards = cards).also { it.print(kit.blank, kit.back, sampler) }
    private val newer = CardBody(engine, kit.mesh, kit.cardMaterial, kit.edgeMaterial, maxCards = cards).also { it.print(kit.blank, kit.back, sampler) }
    private val shown = HashSet<Int>()

    /**
     * The hand (scene-spec §1), for now only 「收牌」: a card held up at the bottom of the screen, attached to the
     * camera, shown small and leaning back, with only its top above the screen edge.
     */
    private val handCard = CardBody(engine, kit.mesh, kit.cardMaterial, kit.edgeMaterial).also {
        it.print(hand, kit.back, sampler); it.castsShadow = false
    }

    /**
     * A soft fill from the side, below the camera, tilted up at the nearest older card: that card lies face down
     * above the reading slot, turned away from the key light, and would otherwise read only by the environment.
     * It comes from the side because the cards only ever turn about X: their mirror reflection of a light off to
     * one side always goes off to the other side, so no card catches it as a glare spot while it turns (a fill
     * near the camera showed one on the phone). No shadows; the soft-edged cone keeps it a glow.
     */
    private val fill: Int = com.google.android.filament.EntityManager.get().create().also {
        LightManager.Builder(LightManager.Type.SPOT)
            .color(1.0f, 0.95f, 0.88f)
            .intensityCandela(FILL_CANDELA)
            .spotLightCone(0.1f, 0.5f)
            .falloff(5f)
            .castShadows(false)
            .build(engine, it)
        scene.addEntity(it)
    }

    /** Whether the fill is on (a HUD switch, to see what it costs on the phone). */
    var fillOn = true
        set(value) {
            if (field == value) return
            field = value
            if (value) scene.addEntity(fill) else scene.remove(fill)
        }

    private val layout = ColumnLayout()
    private val position = Spring((start ?: (cards - 1).toFloat()).coerceIn(0f, max(0, cards - 1).toFloat()), omega = 15f, zeta = 0.86f)
    private val activity = Spring(0f, omega = 6f, zeta = 1f)
    private var dragging = false
    private var dragStart = 0f
    private var dragTotal = 0f
    /** Freeze the reading position, and the text scroll of the card being read, for screenshots. */
    var frozen: Float? = null
    var frozenScroll: Float? = null
    /** Freezes how far full-screen reading has closed in (0..1), once its strip is ready, for screenshots. */
    var frozenFull: Float? = null

    private var aspect = 0.45f
    private var heightPx = 2000f
    private var widthPx = 900f
    private val m = FloatArray(16)

    // Text of the card being read (scene-spec §12). Once the column comes to rest on a card its body is printed as
    // a strip for the card's window, and scrolling moves a uniform; full-screen reading adds a second strip laid
    // out for the full-screen window and crossfades to it while the camera closes in. Both belong to the card
    // being read and are dropped when the column moves to another; where each card was scrolled to is kept.
    private val stripPainter = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "stage-strip") }
    private class Painted(val index: Int, val full: Boolean, val strip: CardPrint.Strip)
    private val stripDone = java.util.concurrent.ConcurrentLinkedQueue<Painted>()
    @Volatile private var textCard = -1
    private var normalAsked = false
    private var fullAsked = false
    private var normal: TextLayer? = null
    private var fullText: TextLayer? = null
    /**
     * How far each card was scrolled, so a card read earlier opens where it was left (its layout never changes).
     * Its face is printed scrolled there too ([FacePool.scrollOf]); until that face is up, the card keeps its
     * strip in [lingering], so it never shows its top in between, turning away or coming back.
     */
    private val readTo = HashMap<Int, Float>()
    private val lingering = LinkedHashMap<Int, TextLayer>()

    init { faces.scrollOf = { readTo[it] ?: 0f } }
    private var scrollVelocity = 0f
    private var scrolling = false
    @Volatile private var closed = false

    /** Full-screen reading: [full] eases 0 → 1 as the camera closes in; [fullTarget] is where it is going. */
    private val full = Spring(0f, omega = 9f, zeta = 0.92f)
    private var wantFull = false
    private val _fullScreen = kotlinx.coroutines.flow.MutableStateFlow(false)
    /** Whether full-screen reading is on (or on its way), for the foreground to make way. */
    val fullScreen: kotlinx.coroutines.flow.StateFlow<Boolean> = _fullScreen

    // The camera this frame: lens and distance, which full-screen reading changes.
    private var fovNow = FOV
    private var distNow = 1.6f

    val reading: Float get() = position.value

    fun resize(width: Int, height: Int) {
        aspect = width.toFloat() / height.coerceAtLeast(1)
        heightPx = height.toFloat()
        widthPx = width.toFloat()
    }

    // --- finger --------------------------------------------------------------------------------------------
    private fun tanHalf(fov: Float) = tan(fov / 2 * PI.toFloat() / 180)

    /** The reading card's height on screen, in pixels. */
    private fun cardPx(): Float = heightPx * Card.H / (2 * distNow * tanHalf(fovNow))

    /** Screen pixels the finger moves for one card, as in the preview: about half a card's projected height. */
    private fun pxPerCard(): Float = cardPx() * 0.52f

    fun dragStart() { if (full.value > 0f || wantFull) return; dragging = true; dragStart = position.value; dragTotal = 0f }

    /** Finger moved [dyPx] down: down goes back to older cards, up towards the newest. */
    fun dragBy(dyPx: Float) {
        if (!dragging) return
        dragTotal += dyPx
        var s = dragStart - dragTotal / pxPerCard()
        val last = (cards - 1).toFloat()
        if (s > last) s = last + (s - last) * 0.28f
        if (s < 0f) s *= 0.28f
        position.value = s; position.target = s; position.velocity = 0f
    }

    /** Released moving [vyPx] pixels a second downwards: carries on and settles on a whole card. */
    fun release(vyPx: Float) {
        if (!dragging) return
        dragging = false
        val v = -vyPx / pxPerCard()
        // A flick carries further the faster it is, so a long session can be crossed in a few strokes.
        val carry = v * (FLING_TIME + abs(v) * FLING_GROWTH)
        position.target = (position.value + carry).roundToInt().coerceIn(0, max(0, cards - 1)).toFloat()
        position.velocity = v * 0.6f
    }

    // --- text in the card being read ------------------------------------------------------------------------
    private fun current() = position.value.roundToInt().coerceIn(0, max(0, cards - 1))

    private fun settled() = !dragging && abs(position.velocity) < 1f

    /** The layer the finger scrolls: the full-screen one while reading full screen. */
    private fun active(): TextLayer? = if (wantFull) fullText else normal

    /** Projects card-face coordinates ([u], [v] in 0..1, v down) of the reading card to the screen. */
    private fun sx(u: Float) = widthPx / 2 * (1 + ((u - 0.5f) * Card.W) / (distNow * tanHalf(fovNow) * aspect))
    private fun sy(v: Float) = heightPx / 2 * (1 - ((0.5f - v) * Card.H) / (distNow * tanHalf(fovNow)))

    /** Whether a drag from ([x], [y]) scrolls text: anywhere when reading full screen, else on the window of the
     *  card being read when its text overflows. */
    fun textHit(x: Float, y: Float): Boolean {
        if (wantFull) return fullText != null
        val t = normal ?: return false
        if (!t.strip.overflows || textCard != current() || abs(position.value - textCard) > 0.1f) return false
        val w = t.window
        return x in sx(w.u0)..sx(w.u1) && y in sy(w.v0)..sy(w.v1)
    }

    /** Whether ([x], [y]) is on the card being read (where a double tap toggles full-screen reading). */
    fun cardHit(x: Float, y: Float): Boolean = wantFull || (x in sx(0f)..sx(1f) && y in sy(0f)..sy(1f))

    /** Preview units of the face per screen pixel, for the card being read. */
    private fun unitsPerPx(): Float = 1072f / cardPx()

    fun textDragStart() { scrolling = true; scrollVelocity = 0f }

    /** Finger moved [dyPx] down: the text follows it, stretching a little past either end. */
    fun textDragBy(dyPx: Float) {
        val t = active() ?: return
        var d = -dyPx * unitsPerPx()
        if (t.scroll < 0f || t.scroll > t.maxScroll) d *= 0.35f
        t.scroll += d
    }

    fun textRelease(vyPx: Float) {
        scrolling = false
        scrollVelocity = -vyPx * unitsPerPx()
    }

    /** Double tap on the card being read: full-screen reading on or off. */
    fun toggleFull() { if (wantFull) leaveFull() else enterFull() }

    /** Back gesture: leaves full-screen reading first; false when there was none to leave. */
    fun backFromFull(): Boolean { if (!wantFull) return false; leaveFull(); return true }

    private fun enterFull() {
        if (dragging || abs(position.value - current()) > 0.05f) return
        wantFull = true
        _fullScreen.value = true
        scrollVelocity = 0f
        // The camera moves once the full-screen strip is ready (see updateText), so the text never reflows on screen.
    }

    private fun leaveFull() {
        wantFull = false
        _fullScreen.value = false
        scrollVelocity = 0f
        val f = fullText; val n = normal
        if (f != null && n != null) n.scroll = n.strip.scrollLike(f.strip, f.scroll)
    }

    private fun updateText(dt: Float, k: Int) {
        if (k != textCard) dropText(k)
        if (!normalAsked && settled()) {
            normalAsked = true
            paintStrip(k, full = false)
        }
        if (wantFull && !fullAsked && normal != null) {
            fullAsked = true
            paintStrip(k, full = true)
        }
        while (true) {
            val p = stripDone.poll() ?: break
            if (p.index != textCard || closed) { p.strip.bitmap.recycle(); continue }
            val layer = TextLayer(uploadTexture(engine, p.strip.bitmap, srgb = true), p.strip.height, p.strip.window, p.strip)
            p.strip.bitmap.recycle()
            if (p.full) {
                fullText?.let { engine.destroyTexture(it.texture) }
                fullText = layer
                normal?.let { n -> layer.scroll = layer.strip.scrollLike(n.strip, n.scroll) }
            } else {
                normal = layer
                layer.scroll = (readTo[p.index] ?: 0f).coerceIn(0f, layer.maxScroll)
            }
        }

        // Full screen: the camera closes in only once both strips are there, and the strip for the screen drops
        // when the camera is back.
        full.target = if (wantFull && fullText != null) 1f else 0f
        full.advance(dt)
        frozenFull?.let { if (fullText != null) { full.value = it; full.velocity = 0f } }
        if (!wantFull && full.value < 0.002f && abs(full.velocity) < 0.01f) {
            full.value = 0f
            fullText?.let { for (b in bodies) b.showText(null, null, 0f, blank, sampler); engine.destroyTexture(it.texture) }
            fullText = null
            fullAsked = false
        }

        val t = active() ?: return
        frozenScroll?.let { t.scroll = it.coerceIn(0f, t.maxScroll); return }
        if (scrolling || dt <= 0f) return
        val top = t.maxScroll
        if (t.scroll < 0f || t.scroll > top) {
            // Past an end: ease back, critically damped.
            val edge = t.scroll.coerceIn(0f, top)
            t.scroll = edge + (t.scroll - edge) * kotlin.math.exp(-dt * 16f)
            scrollVelocity = 0f
        } else {
            t.scroll += scrollVelocity * dt
            scrollVelocity *= kotlin.math.exp(-dt * 3.2f)
            if (abs(scrollVelocity) < 4f) scrollVelocity = 0f
        }
    }

    private fun paintStrip(k: Int, full: Boolean) {
        val window = if (full) CardPrint.FULL else CardPrint.BODY
        // Full screen shows the card at about the screen's pixel density, so its strip is printed that fine.
        val px = if (full) heightPx / 1072f * FULL_FILL else 1024f / 768f
        stripPainter.execute { if (!closed && textCard == k) stripDone.add(Painted(k, full, strip(k, window, px))) }
    }

    /** The column moved to card [k]: put the text of the previous one away (remembering where it was read to). */
    private fun dropText(k: Int) {
        val old = textCard
        val n = normal
        if (n != null) {
            val at = n.scroll.coerceIn(0f, n.maxScroll)
            if (at > 0f) readTo[old] = at else readTo.remove(old)
            n.scroll = at
        }
        for (b in bodies) b.showText(null, null, 0f, blank, sampler)
        fullText?.let { engine.destroyTexture(it.texture) }
        if (n != null) {
            if (faces.shows(old, n.scroll)) engine.destroyTexture(n.texture)
            else { lingering.remove(old)?.let { engine.destroyTexture(it.texture) }; lingering[old] = n; faces.repaint(old) }
        }
        normal = null; fullText = null
        normalAsked = false; fullAsked = false
        textCard = k
        scrollVelocity = 0f; scrolling = false
        // Back on a card whose strip is still there: read on from it.
        lingering.remove(k)?.let { normal = it; normalAsked = true }
        while (lingering.size > MAX_LINGERING) {
            val first = lingering.keys.first()
            lingering.remove(first)?.let { engine.destroyTexture(it.texture) }
        }
    }

    // --- frame ---------------------------------------------------------------------------------------------
    fun update(dt: Float) {
        frozen?.let { position.value = it; position.target = it; position.velocity = 0f }
        if (!dragging) position.advance(dt)
        activity.target = if (dragging) 1f else (abs(position.velocity) / 2.5f).coerceIn(0f, 1f)
        activity.advance(dt)
        val s = position.value
        layout.layout(cards, s, activity.value)
        faces.update(s, cards)

        val k = s.roundToInt().coerceIn(0, max(0, cards - 1))
        updateText(dt, k)

        // The camera: the session rig, closing in for full-screen reading with a narrowing lens, so the card
        // grows to fill the screen's height while its perspective flattens out.
        val f = full.value
        fovNow = Motion.mix(FOV, FULL_FOV, f)
        val filled = Motion.mix(Card.H / (2 * normalDistance() * tanHalf(FOV)), FULL_FILL, f)
        distNow = Card.H / (2 * tanHalf(fovNow) * filled)
        val dist = distNow
        camera.setProjection(fovNow.toDouble(), aspect.toDouble(), 0.05, 40.0, Camera.Fov.VERTICAL)
        camera.lookAt(0.0, HOLD_Y.toDouble(), dist.toDouble(), 0.0, HOLD_Y.toDouble(), 0.0, 0.0, 1.0, 0.0)
        engine.lightManager.let { lm ->
            val li = lm.getInstance(fill)
            val ly = HOLD_Y + FILL_FROM[1]; val lz = dist * FILL_FROM[2]
            lm.setPosition(li, FILL_FROM[0], ly, lz)
            lm.setDirection(li, FILL_AT[0] - FILL_FROM[0], HOLD_Y + FILL_AT[1] - ly, FILL_AT[2] - lz)
        }

        val mix = Motion.smooth(0.1f, 0.65f, f)
        val lo = (k - WINDOW).coerceAtLeast(0)
        val hi = (k + WINDOW).coerceAtMost(cards - 1)
        // A lingering strip goes once its card's face is printed where it was read to, or the card is gone; it is
        // unbound in the loop below and destroyed after it.
        val retired = lingering.entries.filter { (i, t) -> i !in lo..hi || faces.sideFor(i) === blank || faces.shows(i, t.scroll) }
            .map { it.key }.mapNotNull { lingering.remove(it) }
        for ((slot, body) in bodies.withIndex()) {
            val i = lo + slot
            if (i > hi) { body.showText(null, null, 0f, blank, sampler); hide(body.entity); continue }
            place(body, i)
            body.printFace(faces.sideFor(i), sampler)
            if (i == textCard) body.showText(normal, fullText, mix, blank, sampler) else body.showText(lingering[i], null, 0f, blank, sampler)
            show(body.entity)
        }
        retired.forEach { engine.destroyTexture(it.texture) }
        block(older, 0, lo - 1, faceDown = true)
        block(newer, hi + 1, cards - 1, faceDown = false)
        placeHand(dist)
    }

    /** Where the hand card's centre is, relative to the camera: ahead [HAND_AHEAD], its top [HAND_SHOW] of its
     *  height above the bottom of the screen; it sinks out of sight for full-screen reading. */
    private fun handCentre(): FloatArray {
        val halfH = HAND_AHEAD * tanHalf(fovNow)
        val h = Card.H * HAND_SCALE
        val show = HAND_SHOW - full.value * (HAND_SHOW + 0.15f)
        return floatArrayOf(0f, -halfH + h * show - h / 2, -HAND_AHEAD)
    }

    private fun placeHand(dist: Float) {
        val c = handCentre()
        Matrix.setIdentityM(m, 0)
        Matrix.translateM(m, 0, c[0], HOLD_Y + c[1], dist + c[2])
        Matrix.rotateM(m, 0, HAND_LEAN, 1f, 0f, 0f)
        Matrix.rotateM(m, 0, HAND_ROLL, 0f, 0f, 1f)
        Matrix.scaleM(m, 0, HAND_SCALE, HAND_SCALE, HAND_SCALE)
        engine.transformManager.let { it.setTransform(it.getInstance(handCard.entity), m) }
        show(handCard.entity)
    }

    /** Whether ([x], [y]) on screen is on the part of the hand card that shows. */
    fun handHit(x: Float, y: Float): Boolean {
        if (wantFull) return false
        val c = handCentre()
        val t = tanHalf(fovNow)
        val d = HAND_AHEAD
        val halfW = Card.W * HAND_SCALE / 2
        val top = c[1] + Card.H * HAND_SCALE / 2
        val x0 = widthPx / 2 * (1 - halfW / (d * t * aspect)); val x1 = widthPx / 2 * (1 + halfW / (d * t * aspect))
        val y0 = heightPx / 2 * (1 - top / (d * t))
        return x in x0..x1 && y >= y0
    }

    private fun place(body: CardBody, i: Int) {
        val a = layout.angle[i]
        val f = abs(sin(a))
        // Cards turning into a stack sit slightly askew, as cards do.
        val jx = jitter(i, 1) * 0.012f * f
        val jz = jitter(i, 2) * 0.012f * f
        val jr = jitter(i, 3) * 0.028f * f
        Matrix.setIdentityM(m, 0)
        Matrix.translateM(m, 0, jx, HOLD_Y + layout.y[i], layout.z[i] + jz)
        Matrix.rotateM(m, 0, a * DEG, 1f, 0f, 0f)
        Matrix.rotateM(m, 0, jr * DEG, 0f, 0f, 1f)
        engine.transformManager.let { it.setTransform(it.getInstance(body.entity), m) }
    }

    /** Cards [from]..[to], all lying flat in a tight stack, as one block. */
    private fun block(body: CardBody, from: Int, to: Int, faceDown: Boolean) {
        if (to < from) { hide(body.entity); return }
        body.cards = to - from + 1
        Matrix.setIdentityM(m, 0)
        Matrix.translateM(m, 0, 0f, HOLD_Y + (layout.y[from] + layout.y[to]) / 2, (layout.z[from] + layout.z[to]) / 2)
        Matrix.rotateM(m, 0, if (faceDown) 90f else -90f, 1f, 0f, 0f)
        engine.transformManager.let { it.setTransform(it.getInstance(body.entity), m) }
        show(body.entity)
    }

    private fun show(e: Int) { if (shown.add(e)) scene.addEntity(e) }
    private fun hide(e: Int) { if (shown.remove(e)) scene.remove(e) }

    /** Distance at which the reading card fills [FILL_H] of the screen height or [FILL_W] of its width. */
    private fun normalDistance(): Float {
        val t = tanHalf(FOV)
        return max((Card.H / FILL_H) / (2 * t), (Card.W / FILL_W) / (2 * t * aspect))
    }

    fun destroy() {
        closed = true
        stripPainter.shutdownNow()
        dropText(-1)
        while (true) { stripDone.poll()?.strip?.bitmap?.recycle() ?: break }
        if (fillOn) scene.remove(fill)
        engine.destroyEntity(fill)
        com.google.android.filament.EntityManager.get().destroy(fill)
        for (e in shown.toList()) hide(e)
        bodies.forEach { it.destroy() }
        lingering.values.forEach { engine.destroyTexture(it.texture) }
        lingering.clear()
        older.destroy(); newer.destroy(); handCard.destroy()
        faces.destroy()
    }

    companion object {
        const val FOV = 58f
        /** Full-screen reading: the narrower lens, and how much of the screen's height the card fills. */
        const val FULL_FOV = 24f
        const val FULL_FILL = 1.02f
        const val FILL_H = 0.54f
        const val FILL_W = 0.80f
        /** Where the reading slot is: where the held card of the table scene stands, under the key light. */
        const val HOLD_Y = TableScene.HOLD_Y
        /** Cards drawn one by one either side of the reading position. */
        const val WINDOW = 7
        /** Most strips kept for cards turned away while their faces are printed again. */
        const val MAX_LINGERING = 3
        /** The fill: off to the right and below the slot (z as a share of the camera distance), aimed where the
         *  nearest older card rests (relative to the slot). */
        const val FILL_CANDELA = 6f
        private val FILL_FROM = floatArrayOf(2.0f, -0.6f, 0.8f)
        private val FILL_AT = floatArrayOf(0f, 0.7f, -0.38f)
        /** The hand card: how far ahead of the camera, its size, how much of it shows, its lean and roll (°). */
        const val HAND_AHEAD = 0.8f
        const val HAND_SCALE = 0.36f
        const val HAND_SHOW = 0.34f
        const val HAND_LEAN = -16f
        const val HAND_ROLL = 3f
        const val FLING_TIME = 0.18f
        const val FLING_GROWTH = 0.08f
        private const val DEG = 180f / PI.toFloat()

        /** A steady pseudo-random value in -0.5..0.5 for card [i]. */
        private fun jitter(i: Int, salt: Int): Float {
            var h = i * 374761393 + salt * 668265263
            h = (h xor (h ushr 13)) * 1274126177
            return ((h xor (h ushr 16)) and 0xFFFF) / 65535f - 0.5f
        }
    }
}

/** A texture holding [bitmap], with mipmaps; the bitmap may be recycled afterwards, as the table scene does. */
internal fun uploadTexture(engine: Engine, bitmap: android.graphics.Bitmap, srgb: Boolean): com.google.android.filament.Texture {
    val tex = com.google.android.filament.Texture.Builder()
        .width(bitmap.width).height(bitmap.height)
        .levels(0xff)
        .sampler(com.google.android.filament.Texture.Sampler.SAMPLER_2D)
        .format(if (srgb) com.google.android.filament.Texture.InternalFormat.SRGB8_A8 else com.google.android.filament.Texture.InternalFormat.RGBA8)
        .usage(com.google.android.filament.Texture.Usage.DEFAULT or com.google.android.filament.Texture.Usage.GEN_MIPMAPPABLE)
        .build(engine)
    com.google.android.filament.android.TextureHelper.setBitmap(engine, tex, 0, bitmap)
    tex.generateMipmaps(engine)
    return tex
}

/** What the table scene shares with a session: the card mesh and materials, the sampler and the printed sides. */
data class CardKit(
    val mesh: CardMesh,
    val cardMaterial: com.google.android.filament.Material,
    val edgeMaterial: com.google.android.filament.Material,
    val sampler: TextureSampler,
    val finish: com.google.android.filament.Texture,
    val blank: CardSide,
    val back: CardSide,
)
