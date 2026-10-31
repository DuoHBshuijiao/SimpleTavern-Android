package com.simpletavern.app.stage.scene

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.opengl.Matrix
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.android.filament.Camera
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.LightManager
import com.google.android.filament.Material
import com.google.android.filament.MaterialInstance
import com.google.android.filament.RenderableManager
import com.google.android.filament.Scene
import com.google.android.filament.Skybox
import com.google.android.filament.Texture
import com.google.android.filament.TextureSampler
import com.google.android.filament.android.TextureHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * The home table (scene-spec §1, §3, dev-plan stage 4): the studio floor of card slots seen from about 45°
 * above. A row is a character: column A holds the character's own deck, and the sessions with it follow to the
 * right, newest first. Every deck lies back up with its name down the middle of the back; its thickness says
 * how long it is, and a deck not played for a long while has dulled gilt.
 *
 * The finger slides the whole floor: up and down through the characters, sideways through one character's
 * sessions, column A sliding along. When it lets go the floor settles with a deck exactly at the centre of the
 * screen ([focus]; the author asked for no crosshair, the header names it); the camera never moves, the floor
 * does, so the focused deck always lies at the world origin, where a session rises from it (see [SessionScene]).
 *
 * It also owns what every scene shares: the card mesh and materials, the key light, the studio light and the
 * printed blank face ([kit]). The printing is painted and the studio light read on a background thread;
 * nothing is added to the scene until they are uploaded, then [onDressed] runs.
 */
class TableScene(
    private val engine: Engine,
    assets: AssetManager,
    private val scene: Scene,
    private val camera: Camera,
    private val onDressed: () -> Unit,
) {
    /** A session deck: its chat, the name on its back, how many cards thick it lies, how dull its gilt is (0..1),
     *  and the small print at the foot of its back. */
    class Deck(val id: String, val title: String, val cards: Int, val wear: Float, val footer: List<String> = emptyList())

    /** A row: the character, the name and hue of its deck, how dull that is, its sessions newest first, and the
     *  small print at the foot of its deck's back. */
    class Row(val characterId: String, val name: String, val hue: Int, val wear: Float, val sessions: List<Deck>, val footer: List<String> = emptyList())

    private val materials = mutableListOf<Material>()
    private val instances = mutableListOf<MaterialInstance>()
    private val textures = mutableListOf<Texture>()

    private val cardMesh = CardMesh.build(engine)
    private val floorMesh = FloorMesh.build(engine, FLOOR_TILES * TILE_W, FLOOR_TILES * TILE_D, TILE_W, TILE_D)
    private val cardMat = material(assets, "card")
    private val edgeMat = material(assets, "card_edge")
    private val floorMat = material(assets, "floor")

    /** Set once dressed. */
    var studio: StudioLight? = null
        private set
    private var skybox: Skybox? = null
    private var showSky = false
    var dressed = false
        private set
    private var destroyed = false

    /** Debug only: overrides the camera's direction (yaw, pitch in degrees) to inspect the environment. */
    var debugLook: FloatArray? = null

    private val floor: Int = EntityManager.get().create()
    private val key: Int = EntityManager.get().create()
    private val floorMi = floorMat.createInstance().also { instances += it }

    /** The decks drawn, reassigned to the slots nearest the crosshair as the floor slides. */
    private val bodies = List(POOL) { CardBody(engine, cardMesh, cardMat, edgeMat, cards = 40, maxCards = MAX_DECK) }
    private val shown = HashSet<Int>()
    private var sampler: TextureSampler? = null
    private var backFinish: Texture? = null

    private var aspect = 0.45f
    private var widthPx = 1080f
    private var heightPx = 2400f
    private val m = FloatArray(16)

    init {
        floorMi.setParameter("repeat", 1f, 1f)
        floorMi.setParameter("center", 0f, 0f)
        floorMi.setParameter("radius", FLOOR_RADIUS)
        RenderableManager.Builder(1)
            .boundingBox(floorMesh.bounds)
            .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, floorMesh.vertexBuffer, floorMesh.indexBuffer)
            .material(0, floorMi)
            .castShadows(false)
            .receiveShadows(true)
            .build(engine, floor)

        buildKeyLight(blurred = false)
        scene.addEntity(key)

        val main = Handler(Looper.getMainLooper())
        val started = System.nanoTime()
        thread(name = "stage-print") {
            val prints = Prints.paint(assets)
            val painted = System.nanoTime()
            main.post {
                val picked = System.nanoTime()
                if (destroyed) prints.recycle() else dress(prints)
                Log.i("Stage", "table scene built: painted in %.0f ms, waited %.0f ms, uploaded in %.0f ms; type %s".format(
                    (painted - started) / 1e6, (picked - painted) / 1e6, (System.nanoTime() - picked) / 1e6, CardType.description,
                ))
            }
        }
    }

    /** What is drawn or read before it can be uploaded: the shared printing, the floor tile and the studio light. */
    private class Prints(val finish: Bitmap, val blank: Bitmap, val back: CardPrint.Side, val tile: Bitmap, val sky: ByteBuffer) {
        fun recycle() { finish.recycle(); blank.recycle(); back.recycle(); tile.recycle() }

        companion object {
            fun paint(assets: AssetManager) = Prints(
                finish = CardPrint.faceFinish(),
                blank = CardPrint.faceArt(null, null, null),
                // Nameless: its finish is the one every floor back shares, so nothing on it may be a deck's own.
                back = CardPrint.back(CardPrint.BackInfo(""), hue = 0xFFB0526A.toInt()),
                tile = CardPrint.floorTile(),
                sky = StudioLight.read(assets),
            )
        }
    }

    private fun dress(prints: Prints) {
        val sampler = TextureSampler(TextureSampler.MinFilter.LINEAR_MIPMAP_LINEAR, TextureSampler.MagFilter.LINEAR, TextureSampler.WrapMode.CLAMP_TO_EDGE)
            .apply { anisotropy = 8f }
        this.sampler = sampler
        val finish = texture(prints.finish, srgb = false)
        val back = CardSide(texture(prints.back.art, srgb = true), texture(prints.back.finish, srgb = false))
        backFinish = back.finish
        kit = CardKit(cardMesh, cardMat, edgeMat, sampler, finish, CardSide(texture(prints.blank, srgb = true), finish), back)
        bodies.forEach { it.print(kit!!.blank, back, sampler) }
        floorMi.setParameter("tile", texture(prints.tile, srgb = true), TextureSampler(TextureSampler.MinFilter.LINEAR_MIPMAP_LINEAR, TextureSampler.MagFilter.LINEAR, TextureSampler.WrapMode.REPEAT).apply { anisotropy = 8f })
        prints.recycle()

        val studio = StudioLight(engine, prints.sky).also { studio = it }
        scene.indirectLight = studio.indirect
        studio.indirect.intensity = 0.42f
        if (showSky) skybox = Skybox.Builder().environment(studio.reflections).build(engine).also { scene.skybox = it }
        if (visible) scene.addEntity(floor)
        dressed = true
        onDressed()
    }

    /** Debug only: show the studio environment itself as the sky. */
    fun showEnvironment() { showSky = true }

    /** Set once dressed: the card mesh, materials and printing a session shares. */
    var kit: CardKit? = null
        private set

    /** Takes the floor and its decks out of the scene while a session is shown, and puts them back. */
    var visible = true
        set(value) {
            if (field == value) return
            field = value
            if (!dressed) return
            if (value) scene.addEntity(floor) else { scene.remove(floor); for (e in shown.toList()) hide(e) }
        }

    // --- the grid ------------------------------------------------------------------------------------------
    private var rows: List<Row> = emptyList()
    /** Where the floor is slid to, in slots: the column and row under the crosshair (fractional while moving). */
    private val col = Spring(0f, omega = 10f, zeta = 0.92f)
    private val row = Spring(0f, omega = 10f, zeta = 0.92f)
    private var dragging = false
    private var placed = false

    /** Column 0 is the character's deck; column c ≥ 1 its session c − 1. */
    data class Slot(val col: Int, val row: Int)

    private val _focus = MutableStateFlow<Slot?>(null)
    /** The slot at the centre, once the floor is at rest near it (null while there is nothing). */
    val focus: StateFlow<Slot?> = _focus
    private val _nearest = MutableStateFlow<Slot?>(null)
    /** The slot nearest the centre as the floor moves, for the header to follow the finger. */
    val nearest: StateFlow<Slot?> = _nearest

    /** Takes the rows; the floor goes to [focusChat]'s deck the first time (or the newest session). */
    fun setRows(list: List<Row>, focusChat: String? = null) {
        rows = list
        if (!placed && list.isNotEmpty()) {
            placed = true
            val r = list.indexOfFirst { r -> r.sessions.any { it.id == focusChat } }.coerceAtLeast(0)
            val c = list[r].sessions.indexOfFirst { it.id == focusChat }.let { if (it >= 0) it + 1 else if (list[r].sessions.isEmpty()) 0 else 1 }
            jump(Slot(c, r))
        } else if (rows.isNotEmpty()) {
            row.target = row.target.coerceIn(0f, (rows.size - 1).toFloat())
            col.target = col.target.coerceIn(0f, columns(row.target.roundToInt()).toFloat())
        }
    }

    /** Puts the floor at [slot] at once. */
    fun jump(slot: Slot) {
        col.value = slot.col.toFloat(); col.target = col.value; col.velocity = 0f
        row.value = slot.row.toFloat(); row.target = row.value; row.velocity = 0f
    }

    /** Slides the floor to [slot]. */
    fun slideTo(slot: Slot) { col.target = slot.col.toFloat(); row.target = slot.row.toFloat() }

    fun rowAt(r: Int): Row? = rows.getOrNull(r)
    fun deckAt(slot: Slot): Deck? = rows.getOrNull(slot.row)?.sessions?.getOrNull(slot.col - 1)

    /** The last column of row [r]. */
    private fun columns(r: Int) = rows.getOrNull(r)?.sessions?.size ?: 0

    /** Screen pixels the finger moves for one column, and for one row (rows are foreshortened by the tilt). */
    private fun pxPerCol() = widthPx * TILE_W / (2 * DIST * tanHalf() * aspect)
    private fun pxPerRow() = heightPx * TILE_D * sin(PITCH * DEG_RAD) / (2 * DIST * tanHalf())

    fun dragStart() { dragging = true }

    /** The finger moved ([dx], [dy]) px: the floor follows it, stretching a little past the ends. */
    fun dragBy(dx: Float, dy: Float) {
        if (rows.isEmpty()) return
        fun follow(s: Spring, d: Float, max: Float) {
            var v = s.value + d
            if (v < 0f) v = s.value + d * if (s.value < 0f) 0.3f else 1f
            if (v > max) v = s.value + d * if (s.value > max) 0.3f else 1f
            s.value = v; s.target = v; s.velocity = 0f
        }
        follow(row, -dy / pxPerRow(), (rows.size - 1).toFloat())
        follow(col, -dx / pxPerCol() * COL_GAIN, columns(row.value.roundToInt().coerceIn(0, rows.size - 1)).toFloat())
    }

    /** Let go moving (vx, vy) px a second: carries on and settles with a deck under the crosshair. */
    fun release(vx: Float, vy: Float) {
        dragging = false
        if (rows.isEmpty()) return
        val r = (row.value - vy / pxPerRow() * FLING).roundToInt().coerceIn(0, rows.size - 1)
        val c = (col.value - vx / pxPerCol() * COL_GAIN * FLING_COL).roundToInt().coerceIn(0, columns(r))
        row.target = r.toFloat(); col.target = c.toFloat()
    }

    /** The slot under ([x], [y]) on screen, if a deck lies there. */
    fun pick(x: Float, y: Float): Slot? {
        if (rows.isEmpty()) return null
        val t = tanHalf()
        val nx = (2 * x / widthPx - 1) * t * aspect
        val ny = (1 - 2 * y / heightPx) * t
        val p = PITCH * DEG_RAD
        // Camera basis: forward looks down the pitch towards the origin, right is +X, up is forward × right.
        val fy = -sin(p); val fz = -cos(p)
        val uy = cos(p); val uz = -sin(p)
        val dx = nx; val dy = fy + uy * ny; val dz = fz + uz * ny
        val ey = DIST * sin(p); val ez = DIST * cos(p)
        if (dy >= 0f) return null
        val k = (DECK_TOP - ey) / dy
        val hx = dx * k; val hz = ez + dz * k
        val r = (row.value + hz / TILE_D).roundToInt()
        val c = (col.value + hx / TILE_W).roundToInt()
        if (r !in rows.indices || c !in 0..columns(r)) return null
        return Slot(c, r)
    }

    // --- leaving and coming back --------------------------------------------------------------------------
    /** The focused deck is a session now, risen from the floor (its cards are the session's): not drawn here. */
    var lifted = false

    /** The mist as the camera leaves the floor (scene-spec §8), 0 none to 1 all gone: the lit patch of floor
     *  closes in on the focused deck, and the other decks fade into the dark. */
    var mist = 0f

    /** Thickness, in cards, of the deck at [slot]: as it lies on the floor. */
    fun cardsAt(slot: Slot): Int = if (slot.col == 0) CHARACTER_CARDS else deckAt(slot)?.cards ?: CHARACTER_CARDS

    /** The deck at [slot] lands back in its slot (a session put away): it is knocked square, with a little bounce. */
    fun land(slot: Slot) { landed = slot; landAt = time }
    private var landed: Slot? = null
    private var landAt = -10f
    private var time = 0f

    /**
     * A new session was dealt in row [r] (scene-spec §6, the push): its deck rises off the character's deck and
     * moves into column B as the row's other sessions shift one column right. Call right after [setRows].
     */
    fun pushed(r: Int) { pushRow = r; push.value = 1f; push.target = 0f; push.velocity = 0f }
    private val push = Spring(0f, omega = 8f, zeta = 0.9f)
    private var pushRow = -1

    /** Whether the push has settled. */
    val pushDone get() = push.value < 0.01f

    /** Whether the table sets the camera (not while a session rises from it or comes back down). */
    var ownsCamera = true

    // --- frame --------------------------------------------------------------------------------------------
    /** [dt] is 0 on a frozen clock. */
    fun update(dt: Float) {
        time += dt
        if (!dragging) { col.advance(dt); row.advance(dt) }
        push.advance(dt)
        if (ownsCamera) placeCamera()
        if (!dressed || !visible) return

        // The floor slides with the decks, by whole tiles at most (its pattern repeats), so its fade stays centred.
        val fx = (col.value - floor(col.value)) * TILE_W
        val fz = (row.value - floor(row.value)) * TILE_D
        Matrix.setIdentityM(m, 0)
        Matrix.translateM(m, 0, -fx, 0f, -fz)
        engine.transformManager.let { it.setTransform(it.getInstance(floor), m) }
        floorMi.setParameter("center", fx, fz)
        floorMi.setParameter("radius", FLOOR_RADIUS * Motion.mix(1f, 0.18f, Motion.smooth(0f, 1f, mist)))

        placeDecks()
        updateFocus()
        uploadBacks()
    }

    private fun placeCamera() {
        val p = PITCH * DEG_RAD
        val eye = floatArrayOf(0f, DIST * sin(p), DIST * cos(p))
        val at = floatArrayOf(0f, 0f, 0f)
        debugLook?.let { (yaw, pitch) ->
            val y = Math.toRadians(yaw.toDouble()); val q = Math.toRadians(pitch.toDouble())
            at[0] = eye[0] + (Math.sin(y) * Math.cos(q)).toFloat(); at[1] = eye[1] + Math.sin(q).toFloat(); at[2] = eye[2] - (Math.cos(y) * Math.cos(q)).toFloat()
        }
        camera.setProjection(FOV.toDouble(), aspect.toDouble(), 0.05, 60.0, Camera.Fov.VERTICAL)
        camera.lookAt(eye[0].toDouble(), eye[1].toDouble(), eye[2].toDouble(), at[0].toDouble(), at[1].toDouble(), at[2].toDouble(), 0.0, 1.0, 0.0)
        camera.setExposure(1f)
    }

    private fun placeDecks() {
        val cv = col.value; val rv = row.value
        // The slots nearest the crosshair, as many as there are bodies.
        val slots = ArrayList<Slot>(64)
        val r0 = floor(rv).toInt()
        for (r in r0 - ROWS_FAR..r0 + ROWS_NEAR + 1) {
            if (r !in rows.indices) continue
            val c0 = floor(cv).toInt()
            for (c in c0 - 2..c0 + 3) if (c in 0..columns(r)) slots += Slot(c, r)
        }
        slots.sortBy { hypot((it.col - cv) * TILE_W, (it.row - rv) * TILE_D) }
        val fade = Motion.smooth(0f, 1f, mist)
        var used = 0
        for (s in slots) {
            // The push: the new deck comes from column A on an arc, the older ones from one column left.
            var at = s.col.toFloat()
            var rise = 0f
            if (s.row == pushRow && s.col >= 1 && push.value > 0.001f) {
                at = s.col - push.value
                if (s.col == 1) rise = sin(PI.toFloat() * (1f - push.value).coerceIn(0f, 1f)) * 0.3f
            }
            val x = (at - cv) * TILE_W
            val z = (s.row - rv) * TILE_D
            val d = hypot(x, z)
            // Far decks fade into the dark beyond the lit patch; all but the focused one fade with the mist.
            val focused = s.col == cv.roundToInt() && s.row == rv.roundToInt()
            if (focused && lifted) continue
            val dim = maxOf(Motion.smooth(FADE_FROM, FADE_TO, d), if (focused) 0f else fade)
            if (dim > 0.985f) continue
            val body = bodies.getOrNull(used++) ?: break
            val n = cardsAt(s)
            body.cards = n
            body.dim = dim
            body.wear = if (s.col == 0) rows[s.row].wear else deckAt(s)?.wear ?: 0f
            body.printBack(backFor(s) ?: kit!!.back, sampler!!)
            // Knocked square on landing: a small drop and bounce for the deck put back.
            val bounce = if (s == landed) landBounce(time - landAt) else 0f
            Matrix.setIdentityM(m, 0)
            Matrix.translateM(m, 0, x, body.thickness / 2 + bounce + rise, z)
            Matrix.rotateM(m, 0, jitter(s, 1) * 2.4f, 0f, 1f, 0f)
            Matrix.rotateM(m, 0, 90f, 1f, 0f, 0f)
            engine.transformManager.let { it.setTransform(it.getInstance(body.entity), m) }
            show(body.entity)
        }
        for (j in used until bodies.size) hide(bodies[j].entity)
    }

    /** Height of a landed deck [t] seconds after it touched down: one small, damped bounce. */
    private fun landBounce(t: Float): Float = if (t < 0f || t > 0.6f) 0f else 0.012f * kotlin.math.exp(-9f * t) * abs(sin(t * 18f))

    private fun updateFocus() {
        if (rows.isEmpty()) { _focus.value = null; _nearest.value = null; return }
        val r = row.value.roundToInt().coerceIn(0, rows.size - 1)
        val c = col.value.roundToInt().coerceIn(0, columns(r))
        val s = Slot(c, r)
        if (_nearest.value != s) _nearest.value = s
        val resting = !dragging && abs(col.value - col.target) < 0.02f && abs(row.value - row.target) < 0.02f
        if (resting && _focus.value != s) _focus.value = s
    }

    // --- backs --------------------------------------------------------------------------------------------
    // Every deck's back is printed small on a background thread, nearest first, and kept while there is room.
    private val backs = LinkedHashMap<String, CardSide>(64, 0.75f, true)
    private val asked = HashSet<String>()
    private val painter = Executors.newSingleThreadExecutor { Thread(it, "stage-backs").apply { priority = Thread.NORM_PRIORITY - 1 } }
    private val painted = ConcurrentLinkedQueue<Pair<String, Bitmap>>()

    private fun backKey(s: Slot): String? {
        val r = rows.getOrNull(s.row) ?: return null
        return if (s.col == 0) "c|${r.characterId}|${r.name}|${r.footer}" else deckAt(s)?.let { "s|${it.id}|${it.title}|${r.name}|${it.footer}" }
    }

    /** What the back of the deck at [s] says. */
    fun backInfo(s: Slot): CardPrint.BackInfo? {
        val r = rows.getOrNull(s.row) ?: return null
        if (s.col == 0) return CardPrint.BackInfo(r.name.ifBlank { "无名" }, "角色牌组", r.footer)
        val d = deckAt(s) ?: return null
        return CardPrint.BackInfo(d.title.ifBlank { "无题" }, r.name, d.footer)
    }

    private fun backFor(s: Slot): CardSide? {
        val key = backKey(s) ?: return null
        backs[key]?.let { return it }
        if (asked.add(key)) {
            val r = rows[s.row]
            val info = backInfo(s) ?: return null
            painter.execute { if (!destroyed) painted.add(key to CardPrint.backArt(info, r.hue, BACK_PX)) }
        }
        return null
    }

    private fun uploadBacks() {
        val (key, bitmap) = painted.poll() ?: return
        val finish = backFinish ?: run { bitmap.recycle(); return }
        val art = uploadTexture(engine, bitmap, srgb = true)
        bitmap.recycle()
        backs[key] = CardSide(art, finish)
        while (backs.size > MAX_BACKS) {
            val oldest = backs.keys.first()
            backs.remove(oldest)?.let { side ->
                // A body may still show it: those go back to the default back first (and to theirs next frame).
                bodies.forEach { b -> kit?.let { b.printBack(it.back, sampler!!) } }
                engine.destroyTexture(side.art)
            }
            asked.remove(oldest)
        }
    }

    /** The back of the deck at [slot] if printed: what the session rising from it starts with. */
    fun backAt(slot: Slot): CardSide? = backKey(slot)?.let { backs[it] }

    /**
     * Key light: a warm spot overhead, up and to the left in front of the focused deck. It pools on the floor
     * around the slot and throws the shadows back and to the right; in a session it lights the column.
     *
     * [blurred] sets it up for VSM shadows (the view's shadow type must match): a smaller map blurred once,
     * soft everywhere at a fixed cost, instead of the full-size map that PCF and DPCF sample per pixel.
     * Shadow options can only be given when the light is built, so switching rebuilds it.
     */
    fun buildKeyLight(blurred: Boolean) {
        engine.lightManager.destroy(key)
        LightManager.Builder(LightManager.Type.FOCUSED_SPOT)
            .color(1.0f, 0.93f, 0.84f)
            .intensityCandela(KEY_CANDELA)
            .position(KEY_POS[0], KEY_POS[1], KEY_POS[2])
            .direction(-KEY_POS[0], HOLD_Y - KEY_POS[1], -KEY_POS[2])
            .spotLightCone(0.1f, 0.3f)
            .falloff(14f)
            .castShadows(true)
            .shadowOptions(LightManager.ShadowOptions().apply {
                mapSize = if (blurred) 1024 else 2048
                constantBias = 0.0008f
                normalBias = 0.8f
                shadowNearHint = 2f
                shadowFarHint = 8f
                if (blurred) blurWidth = 14f
            })
            .build(engine, key)
    }

    fun resize(width: Int, height: Int) {
        aspect = width.toFloat() / height.coerceAtLeast(1)
        widthPx = width.toFloat(); heightPx = height.toFloat()
        if (ownsCamera) camera.setProjection(FOV.toDouble(), aspect.toDouble(), 0.05, 60.0, Camera.Fov.VERTICAL)
    }

    private fun show(e: Int) { if (shown.add(e)) scene.addEntity(e) }
    private fun hide(e: Int) { if (shown.remove(e)) scene.remove(e) }

    fun destroy() {
        destroyed = true
        painter.shutdownNow()
        while (true) painted.poll()?.second?.recycle() ?: break
        for (e in shown.toList()) hide(e)
        scene.remove(floor); scene.remove(key)
        skybox?.let { scene.skybox = null; engine.destroySkybox(it) }
        bodies.forEach { it.destroy() }
        backs.values.forEach { engine.destroyTexture(it.art) }
        engine.destroyEntity(floor); engine.destroyEntity(key)
        EntityManager.get().destroy(floor); EntityManager.get().destroy(key)
        cardMesh.destroy(engine); floorMesh.destroy(engine)
        instances.forEach(engine::destroyMaterialInstance)
        materials.forEach(engine::destroyMaterial)
        textures.forEach(engine::destroyTexture)
        studio?.destroy(engine)
    }

    private fun material(assets: AssetManager, name: String): Material {
        val bytes = assets.open("materials/$name.filamat").use { it.readBytes() }
        val buf = ByteBuffer.allocateDirect(bytes.size).put(bytes).also { it.rewind() }
        return Material.Builder().payload(buf, buf.remaining()).build(engine).also {
            materials += it
            // Compile the shaders the scene uses while the printing is still being painted, so the table does
            // not wait for the driver when it is added (seen as a blank first launch on the emulator).
            val used = Material.UserVariantFilterBit.DYNAMIC_LIGHTING or Material.UserVariantFilterBit.SHADOW_RECEIVER or
                Material.UserVariantFilterBit.VSM
            it.compile(Material.CompilerPriorityQueue.HIGH, used, Handler(Looper.getMainLooper())) {}
        }
    }

    private fun texture(b: Bitmap, srgb: Boolean): Texture {
        val tex = Texture.Builder()
            .width(b.width).height(b.height)
            .levels(0xff)
            .sampler(Texture.Sampler.SAMPLER_2D)
            .format(if (srgb) Texture.InternalFormat.SRGB8_A8 else Texture.InternalFormat.RGBA8)
            .usage(Texture.Usage.DEFAULT or Texture.Usage.GEN_MIPMAPPABLE)
            .build(engine)
        TextureHelper.setBitmap(engine, tex, 0, b)
        tex.generateMipmaps(engine)
        textures += tex
        return tex
    }

    companion object {
        /** The floor camera: lens, distance from the crosshair, and how far it looks down (°). */
        const val FOV = 40f
        const val DIST = 5.4f
        const val PITCH = 48f
        /** Where a session's reading slot stands above the focused deck, under the key light. */
        const val HOLD_Y = 0.6f
        val KEY_POS = floatArrayOf(-1.3f, 4.4f, 1.7f)
        const val KEY_CANDELA = 85f
        const val TILE_W = 0.94f
        const val TILE_D = 1.24f
        /** Half the floor's size in tiles; the lit patch's radius, and where decks fade out from the crosshair. */
        const val FLOOR_TILES = 7f
        const val FLOOR_RADIUS = 4.2f
        const val FADE_FROM = 2.4f
        const val FADE_TO = 4.4f
        /** Decks drawn; rows drawn beyond the crosshair and before it. */
        const val POOL = 26
        const val ROWS_FAR = 3
        const val ROWS_NEAR = 2
        /** Thickest a deck lies (it sizes the culling box), and a character's deck. */
        const val MAX_DECK = 96
        const val CHARACTER_CARDS = 48
        /** Floor backs: width in pixels (their small print must read at the floor's distance), and how many are kept. */
        const val BACK_PX = 400
        const val MAX_BACKS = 48
        /** Height of a deck's top for picking. */
        const val DECK_TOP = 0.1f
        /** Seconds a fling carries on for, down the rows and along a row. */
        const val FLING = 0.22f
        const val FLING_COL = 0.4f
        /** Columns go by this much faster than the finger: a deck is most of the screen's width, so one to one
         *  needed half a screen's drag per session (too heavy, the author found). */
        const val COL_GAIN = 1.7f
        /** The peek of a card drawn off a deck (see SessionScene.placeDrawn): how far its near edge bends. */
        const val PEEL_ANGLE = 1.5f
        private const val DEG_RAD = PI.toFloat() / 180f
        private fun tanHalf() = tan(FOV / 2 * DEG_RAD)

        /** A deck's thickness in cards for a session of [messages]: blanks under them, never thinner than a pinch. */
        fun cardsFor(messages: Long): Int = (messages + 12).toInt().coerceIn(14, MAX_DECK)

        /** A steady pseudo-random value in -0.5..0.5 for [s]. */
        private fun jitter(s: Slot, salt: Int): Float {
            var h = s.col * 374761393 + s.row * 668265263 + salt * 1274126177
            h = (h xor (h ushr 13)) * 1274126177
            return ((h xor (h ushr 16)) and 0xFFFF) / 65535f - 0.5f
        }
    }
}
