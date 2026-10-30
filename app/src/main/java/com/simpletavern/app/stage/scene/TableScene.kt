package com.simpletavern.app.stage.scene

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.opengl.Matrix
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.simpletavern.app.stage.FaceSamples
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
import java.nio.ByteBuffer
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.tan

/**
 * Stage 1 content: a deck lying in its floor slot under the studio key light, and its top card.
 *
 * Opening shot (pure function of time, so it can be frozen): the camera looks down at about 50° on the deck;
 * the top card's whole near edge is pinched and bent up like peeking a hole card, far enough to show the face,
 * then the card lifts away hinged on its far edge while the camera lowers to eye level, and the bend springs
 * out as it settles upright. After that it idles, and the finger can tilt it (spring back on release) or flip
 * it over.
 *
 * Once dressed it also hands out [kit], what a [SessionScene] shares with it.
 *
 * The printing is painted and the studio light read on a background thread; nothing is added to the scene until
 * they are uploaded, then [onDressed] runs (the renderer starts the scene clock there).
 */
class TableScene(
    private val engine: Engine,
    assets: AssetManager,
    private val scene: Scene,
    private val camera: Camera,
    /** What the top card's face shows until real sessions are read. */
    face: FaceSamples.Sample,
    private val onDressed: () -> Unit,
) {
    private val materials = mutableListOf<Material>()
    private val instances = mutableListOf<MaterialInstance>()
    private val textures = mutableListOf<Texture>()

    private val cardMesh = CardMesh.build(engine)
    private val floorMesh = FloorMesh.build(engine, 6f * TILE_W, 6f * TILE_D, TILE_W, TILE_D)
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

    val card = CardBody(engine, cardMesh, cardMat, edgeMat, bends = true)
    private val deck = CardBody(engine, cardMesh, cardMat, edgeMat, cards = DECK_CARDS)
    private val floor: Int = EntityManager.get().create()
    private val key: Int = EntityManager.get().create()
    private val floorMi = floorMat.createInstance().also { instances += it }

    private val drag = floatArrayOf(0f, 0f)
    private val tiltYaw = Spring(omega = 7f, zeta = 0.55f)
    private val tiltPitch = Spring(omega = 7f, zeta = 0.55f)
    private val flip = Spring(omega = 8f, zeta = 0.72f)

    private var aspect = 0.45f
    private val m = FloatArray(16)

    init {
        floorMi.setParameter("repeat", 1f, 1f)
        floorMi.setParameter("center", 0f, -0.1f)
        floorMi.setParameter("radius", 1.7f)
        RenderableManager.Builder(1)
            .boundingBox(floorMesh.bounds)
            .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, floorMesh.vertexBuffer, floorMesh.indexBuffer)
            .material(0, floorMi)
            .castShadows(false)
            .receiveShadows(true)
            .build(engine, floor)

        // The deck lies back up in the slot: a quarter turn about X puts the face on the floor.
        Matrix.setIdentityM(m, 0)
        Matrix.translateM(m, 0, 0f, deck.thickness / 2, 0f)
        Matrix.rotateM(m, 0, 90f, 1f, 0f, 0f)
        engine.transformManager.let { it.setTransform(it.getInstance(deck.entity), m) }

        buildKeyLight(blurred = false)
        scene.addEntity(key)

        val main = Handler(Looper.getMainLooper())
        val started = System.nanoTime()
        thread(name = "stage-print") {
            val prints = Prints.paint(assets, face)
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

    /** What is drawn or read before it can be uploaded: card printing, the floor tile and the studio light. */
    private class Prints(val face: CardPrint.Side, val blank: Bitmap, val back: CardPrint.Side, val tile: Bitmap, val sky: ByteBuffer) {
        fun recycle() { face.recycle(); blank.recycle(); back.recycle(); tile.recycle() }

        companion object {
            fun paint(assets: AssetManager, sample: FaceSamples.Sample) = Prints(
                face = CardPrint.face(sample.index, sample.suit, sample.markdown),
                blank = CardPrint.faceArt(null, null, null),
                back = CardPrint.back("序章", hue = 0xFFB0526A.toInt()),
                tile = CardPrint.floorTile(),
                sky = StudioLight.read(assets),
            )
        }
    }

    private fun dress(prints: Prints) {
        val sampler = TextureSampler(TextureSampler.MinFilter.LINEAR_MIPMAP_LINEAR, TextureSampler.MagFilter.LINEAR, TextureSampler.WrapMode.CLAMP_TO_EDGE)
            .apply { anisotropy = 8f }
        val finish = texture(prints.face.finish, srgb = false)
        val face = CardSide(texture(prints.face.art, srgb = true), finish)
        val back = CardSide(texture(prints.back.art, srgb = true), texture(prints.back.finish, srgb = false))
        card.print(face, back, sampler)
        deck.print(face, back, sampler)
        kit = CardKit(cardMesh, cardMat, edgeMat, sampler, finish, CardSide(texture(prints.blank, srgb = true), finish), back)
        floorMi.setParameter("tile", texture(prints.tile, srgb = true), TextureSampler(TextureSampler.MinFilter.LINEAR_MIPMAP_LINEAR, TextureSampler.MagFilter.LINEAR, TextureSampler.WrapMode.REPEAT).apply { anisotropy = 8f })
        prints.recycle()

        val studio = StudioLight(engine, prints.sky).also { studio = it }
        scene.indirectLight = studio.indirect
        studio.indirect.intensity = 0.42f
        if (showSky) skybox = Skybox.Builder().environment(studio.reflections).build(engine).also { scene.skybox = it }
        if (visible) {
            scene.addEntity(floor)
            scene.addEntity(deck.entity)
            scene.addEntity(card.entity)
        }
        dressed = true
        onDressed()
    }

    /** Debug only: show the studio environment itself as the sky. */
    fun showEnvironment() { showSky = true }

    /** Set once dressed: the card mesh, materials and printing a session shares. */
    var kit: CardKit? = null
        private set

    /** Takes the floor, deck and card out of the scene while a session is shown, and puts them back. */
    var visible = true
        set(value) {
            if (field == value || !dressed) { field = value; return }
            field = value
            for (e in listOf(floor, deck.entity, card.entity)) if (value) scene.addEntity(e) else scene.remove(e)
        }

    /**
     * Key light: a warm spot overhead, up and to the left in front of the card. It pools on the floor around
     * the slot, falls off across the card face, and throws the shadow back and to the right.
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
        camera.setProjection(FOV.toDouble(), aspect.toDouble(), 0.05, 40.0, Camera.Fov.VERTICAL)
    }

    fun dragBy(dxPx: Float, dyPx: Float, widthPx: Float) {
        drag[0] += dxPx / widthPx * 110f
        drag[1] += dyPx / widthPx * 110f
        tiltYaw.target = drag[0].coerceIn(-70f, 70f)
        tiltPitch.target = drag[1].coerceIn(-55f, 55f)
    }

    fun release() {
        drag[0] = 0f; drag[1] = 0f
        tiltYaw.target = 0f; tiltPitch.target = 0f
    }

    fun flipOver() { flip.target += 180f }

    /** Puts the card back on the deck face down, for replaying the opening shot. */
    fun reset() {
        for (s in listOf(tiltYaw, tiltPitch, flip)) { s.value = 0f; s.target = 0f; s.velocity = 0f }
        drag[0] = 0f; drag[1] = 0f
    }

    /** [t] is the scene clock in seconds; [dt] is only used by the finger-driven springs. */
    fun update(t: Float, dt: Float) {
        tiltYaw.advance(dt); tiltPitch.advance(dt); flip.advance(dt)

        val peel = Motion.step(t - 0.3f, 6.5f, 0.85f)
        val cam = Motion.step(t - 0.6f, 3.6f, 1f)
        val lift = Motion.step(t - 1.0f, 5.2f, 0.62f)
        val idle = Motion.smooth(1.9f, 3.5f, t)

        // Camera: from looking down on the slot to eye level with the held card.
        val dist = framingDistance()
        val eye = floatArrayOf(0f, Motion.mix(3.1f, 0.72f, cam), Motion.mix(2.3f, dist, cam))
        val at = floatArrayOf(0f, Motion.mix(0f, HOLD_Y - 0.05f, cam), 0f)
        debugLook?.let { (yaw, pitch) ->
            val y = Math.toRadians(yaw.toDouble()); val p = Math.toRadians(pitch.toDouble())
            at[0] = eye[0] + (Math.sin(y) * Math.cos(p)).toFloat(); at[1] = eye[1] + Math.sin(p).toFloat(); at[2] = eye[2] - (Math.cos(y) * Math.cos(p)).toFloat()
        }
        camera.lookAt(eye[0].toDouble(), eye[1].toDouble(), eye[2].toDouble(), at[0].toDouble(), at[1].toDouble(), at[2].toDouble(), 0.0, 1.0, 0.0)
        camera.setExposure(1f)

        // The whole near edge (card +Y while it lies face down) is pinched and bent up towards the back, like
        // peeking a hole card, past the camera's elevation so the face shows; it springs flat as the card is
        // lifted, and the overshoot of the lift makes it flutter once the other way. The bend is spread evenly
        // over the near part of the card (the radius grows as the angle shrinks), so it reads as stiff card
        // stock flexing rather than paper folding: no tight curl to suggest a crease.
        val bend = -PEEL_ANGLE * peel * (1f - lift)
        card.curl = Curl(0f, 1f, PEEL_START, angle = bend, radius = (PEEL_LENGTH / abs(bend).coerceAtLeast(1e-3f)).coerceAtMost(100f))

        val sway = idle * 13f * sin(0.42f * t)
        val nod = idle * 3f * sin(0.37f * t + 1.1f)
        val roll = idle * 1.6f * sin(0.31f * t + 0.4f)
        val bob = idle * 0.012f * sin(0.9f * t)

        // Lying face down is +90° about X (the face looks at the floor); lifting brings it to 0°. It turns about
        // its far edge while that still rests on the deck, and about its centre once held.
        val pitch = Motion.mix(90f, 0f, lift) + nod + tiltPitch.value + flip.value
        val yaw = sway + tiltYaw.value
        val hinge = -Card.H / 2 * (1f - lift)
        val rest = deck.thickness + Card.THICK / 2

        Matrix.setIdentityM(m, 0)
        Matrix.translateM(m, 0, 0f, Motion.mix(rest, HOLD_Y, lift) + bob, Motion.mix(-Card.H / 2, 0f, lift))
        Matrix.rotateM(m, 0, yaw, 0f, 1f, 0f)
        Matrix.rotateM(m, 0, pitch, 1f, 0f, 0f)
        Matrix.rotateM(m, 0, roll, 0f, 0f, 1f)
        Matrix.translateM(m, 0, 0f, -hinge, 0f)
        val tm = engine.transformManager
        tm.setTransform(tm.getInstance(card.entity), m)
    }

    /** Distance at which the upright card fills [CARD_FILL] of the screen width. */
    private fun framingDistance(): Float {
        val halfFov = (FOV / 2f) * PI.toFloat() / 180f
        val visibleHalfW = Card.W / 2f / CARD_FILL
        return visibleHalfW / (tan(halfFov) * aspect)
    }

    fun destroy() {
        destroyed = true
        scene.remove(card.entity); scene.remove(deck.entity); scene.remove(floor); scene.remove(key)
        skybox?.let { scene.skybox = null; engine.destroySkybox(it) }
        card.destroy(); deck.destroy()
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
        const val FOV = 30f
        const val CARD_FILL = 0.66f
        const val HOLD_Y = 0.6f
        val KEY_POS = floatArrayOf(-1.3f, 4.4f, 1.7f)
        const val KEY_CANDELA = 85f
        const val TILE_W = 0.94f
        const val TILE_D = 1.24f
        /** Cards left in the deck under the one being held. */
        const val DECK_CARDS = 36
        /** The peek: where the bend starts (card +Y is the near edge), how much of the card bends, how far. */
        private const val PEEL_START = -0.3f
        private const val PEEL_LENGTH = Card.H / 2 - PEEL_START
        const val PEEL_ANGLE = 1.5f
    }
}
