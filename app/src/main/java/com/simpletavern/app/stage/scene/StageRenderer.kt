package com.simpletavern.app.stage.scene

import android.content.Context
import android.view.Choreographer
import android.os.Build
import android.view.Surface
import android.view.SurfaceView
import com.google.android.filament.ColorGrading
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.ToneMapper
import com.google.android.filament.Renderer
import com.google.android.filament.SwapChain
import com.google.android.filament.View
import com.google.android.filament.Viewport
import com.google.android.filament.android.DisplayHelper
import com.google.android.filament.android.UiHelper
import com.google.android.filament.utils.Utils
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import com.simpletavern.app.stage.FaceSamples

/** What the corner HUD shows, refreshed twice a second. */
data class FrameStats(
    val refreshHz: Float = 0f,
    /** Fastest mode the display offers at this resolution. */
    val maxHz: Float = 0f,
    /** Frames actually drawn per second (frame callbacks minus the frames Filament skipped). */
    val fps: Float = 0f,
    val frameMs: Float = 0f,
    val worstMs: Float = 0f,
    val gpuMs: Float = 0f,
    /** Frames in the last second that took longer than 1.5 refresh periods. */
    val janksPerSecond: Int = 0,
    /** Frames in the last second Filament dropped because the GPU was still behind. */
    val skipsPerSecond: Int = 0,
)

/**
 * Development switches for finding where GPU time goes on a real phone (stage 0 acceptance).
 * The defaults hold 120 fps on the Xiaomi 13 Ultra (8 Gen 2); DPCF soft shadows alone cost ~40 dropped
 * frames a second there, so the default is hard shadows until the VSM look and cost are judged on the phone.
 */
data class Quality(
    val msaa: Boolean = true,
    val bloom: Boolean = true,
    val shadows: Shadows = Shadows.HARD,
    /** Render scale of the scene layer; Filament upscales to the screen. */
    val scale: Float = 1f,
    /** The session's fill light (SessionScene.fill). */
    val fill: Boolean = true,
) {
    /** DPCF: contact-hardening soft shadows, sampled per pixel. VSM: a small blurred map. HARD: PCF. */
    enum class Shadows(val label: String) { DPCF("DPCF"), VSM("VSM"), HARD("硬"), OFF("关") }
}

/**
 * The backdrop and scene layers (scene-spec §16, §21), both drawn by Filament into one opaque SurfaceView:
 * first the [backdrop] view, then the scene view composited over it wherever the scene has geometry. Tone
 * mapping and bloom apply to the scene view only. The Compose foreground sits above the SurfaceView.
 *
 * A SurfaceView goes straight to the system compositor. The earlier transparent TextureView cost a GPU copy
 * per frame and tied every Filament frame to a UI toolkit frame; the likeliest reason the Xiaomi 13 Ultra
 * sat at ~89 fps at 120 Hz whatever the scene cost.
 *
 * The scene is a function of [clock]; the only state here is the generating mood, set by [generating].
 */
class StageRenderer(
    context: Context,
    private val surfaceView: SurfaceView,
    private val clock: StageClock,
    /** Freezes the generating mood for screenshots. */
    private val fixedEnergy: Float? = null,
    face: FaceSamples.Sample = FaceSamples.all[0],
) : Choreographer.FrameCallback {
    private val engine: Engine
    private val renderer: Renderer
    private val filamentScene: com.google.android.filament.Scene
    private val view: View
    private val cameraEntity = EntityManager.get().create()
    private val camera: com.google.android.filament.Camera
    private val colorGrading: ColorGrading
    val table: TableScene
    val backdrop: BackdropPass
    /** The session being read, shown instead of the table; null on the table. */
    var session: SessionScene? = null
        private set
    private var sessionBack: List<com.google.android.filament.Texture> = emptyList()
    private var width = 0
    private var height = 0

    /** The generating mood: the backdrop glow rises and brightens on a critically damped spring. */
    var generating = false
    private val energy = Spring(fixedEnergy ?: 0f, omega = 7.07f, zeta = 1f)
    private var flow = 0f
    /** The backdrop's own time: it keeps flowing when the scene clock restarts. */
    private var glow = 0f

    /** Refresh rate asked of the surface ([Surface.setFrameRate], Android 11+); 0 asks nothing. */
    var frameRate = 0f
        set(value) { field = value; surface?.let(::requestFrameRate) }
    private var surface: Surface? = null

    private val uiHelper = UiHelper(UiHelper.ContextErrorPolicy.DONT_CHECK)
    private val displayHelper = DisplayHelper(context)
    private var swapChain: SwapChain? = null
    private val choreographer = Choreographer.getInstance()
    private var running = false

    private val _stats = MutableStateFlow(FrameStats())
    val stats: StateFlow<FrameStats> = _stats

    init {
        engine = Engine.Builder().featureLevel(Engine.FeatureLevel.FEATURE_LEVEL_1).build()
        renderer = engine.createRenderer()
        filamentScene = engine.createScene()
        view = engine.createView()
        camera = engine.createCamera(cameraEntity)
        view.scene = filamentScene
        view.camera = camera

        // Composited over the backdrop view, which is drawn first into the same swap chain.
        view.blendMode = View.BlendMode.TRANSLUCENT
        renderer.clearOptions = Renderer.ClearOptions().apply { clear = true; clearColor = doubleArrayOf(0.0, 0.0, 0.0, 1.0) }

        view.antiAliasing = View.AntiAliasing.NONE
        view.setSoftShadowOptions(View.SoftShadowOptions().apply { penumbraScale = 2.2f; penumbraRatioScale = 1.4f })
        colorGrading = ColorGrading.Builder().toneMapper(ToneMapper.PBRNeutralToneMapper()).build(engine)
        view.colorGrading = colorGrading
        view.dithering = View.Dithering.TEMPORAL

        // The opening shot starts once the table is on screen, not while its printing is still being painted.
        table = TableScene(engine, context.assets, filamentScene, camera, face) { clock.restart() }
        backdrop = BackdropPass(engine, context.assets, camera)
        apply(Quality())

        uiHelper.isOpaque = true
        uiHelper.renderCallback = object : UiHelper.RendererCallback {
            override fun onNativeWindowChanged(surface: Surface) {
                swapChain?.let { engine.destroySwapChain(it) }
                swapChain = engine.createSwapChain(surface, uiHelper.swapChainFlags)
                this@StageRenderer.surface = surface
                requestFrameRate(surface)
                displayHelper.attach(renderer, surfaceView.display)
            }

            override fun onDetachedFromSurface() {
                surface = null
                displayHelper.detach()
                swapChain?.let {
                    engine.destroySwapChain(it)
                    engine.flushAndWait()
                    swapChain = null
                }
            }

            override fun onResized(width: Int, height: Int) {
                view.viewport = Viewport(0, 0, width, height)
                this@StageRenderer.width = width; this@StageRenderer.height = height
                backdrop.resize(width, height)
                table.resize(width, height)
                session?.resize(width, height)
            }
        }
        uiHelper.attachTo(surfaceView)
    }

    private fun requestFrameRate(s: Surface) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !s.isValid) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            s.setFrameRate(frameRate, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT, Surface.CHANGE_FRAME_RATE_ALWAYS)
        } else {
            s.setFrameRate(frameRate, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
        }
    }

    var quality = Quality()
        private set
    private var keyBlurred = false

    fun apply(q: Quality) {
        val blurred = q.shadows == Quality.Shadows.VSM
        if (blurred != keyBlurred) { table.buildKeyLight(blurred); keyBlurred = blurred }
        quality = q
        session?.fillOn = q.fill
        view.multiSampleAntiAliasingOptions = View.MultiSampleAntiAliasingOptions().apply { enabled = q.msaa; sampleCount = 4 }
        view.bloomOptions = View.BloomOptions().apply {
            enabled = q.bloom
            strength = 0.07f
            resolution = 384
            levels = 6
            threshold = true
            highlight = 12f
        }
        view.setShadowingEnabled(q.shadows != Quality.Shadows.OFF)
        view.setShadowType(
            when (q.shadows) {
                Quality.Shadows.DPCF -> View.ShadowType.DPCF
                Quality.Shadows.VSM -> View.ShadowType.VSM
                else -> View.ShadowType.PCF
            },
        )
        if (blurred) view.setVsmShadowOptions(View.VsmShadowOptions().apply { lightBleedReduction = 0.2f })
        view.dynamicResolutionOptions = View.DynamicResolutionOptions().apply {
            enabled = q.scale < 0.999f
            minScale = q.scale; maxScale = q.scale
            homogeneousScaling = true
            quality = View.QualityLevel.HIGH
        }
    }

    /** Debug only: show the studio environment itself as the sky. */
    fun showEnvironment() = table.showEnvironment()

    /**
     * Shows a session of [cards] message cards instead of the table. On a background thread, [paint] prints card
     * i's face and [strip] its body laid out for a text window at a given pixels per unit; [back] (the session's own back) and [hand] (the 「收牌」 card's
     * art) are painted already. Needs the table dressed.
     */
    fun openSession(
        cards: Int, back: CardPrint.Side, hand: android.graphics.Bitmap, start: Float?,
        paint: (Int, Float) -> android.graphics.Bitmap, strip: (Int, CardPrint.Window, Float) -> CardPrint.Strip,
    ): Boolean {
        val kit = table.kit ?: return false
        closeSession()
        val art = uploadTexture(engine, back.art, srgb = true)
        val finish = uploadTexture(engine, back.finish, srgb = false)
        val handArt = uploadTexture(engine, hand, srgb = true)
        back.recycle(); hand.recycle()
        sessionBack = listOf(art, finish, handArt)
        val faces = FacePool(engine, kit.finish, kit.blank, slots = FACE_SLOTS, paint = paint)
        session = SessionScene(
            engine, filamentScene, camera, kit.copy(back = CardSide(art, finish)), cards, faces, strip, CardSide(handArt, kit.finish), start,
        ).also { it.resize(width, height); it.fillOn = quality.fill }
        table.visible = false
        return true
    }

    /** Back to the table. */
    fun closeSession() {
        val s = session ?: return
        s.destroy()
        session = null
        sessionBack.forEach(engine::destroyTexture)
        sessionBack = emptyList()
        table.visible = true
        table.resize(width, height)
    }

    /** Plays the opening shot again: the card goes back on the deck and is peeled off. */
    fun replay() {
        if (!table.dressed || clock.frozen || session != null) return
        table.reset()
        clock.restart()
    }

    fun resume() {
        if (running) return
        running = true
        lastFrame = 0L
        choreographer.postFrameCallback(this)
    }

    fun pause() {
        running = false
        choreographer.removeFrameCallback(this)
    }

    // --- frame loop and stats -------------------------------------------------------------------------
    private var lastFrame = 0L
    private var windowStart = 0L
    private var windowFrames = 0
    private var windowSum = 0L
    private var windowWorst = 0L
    private var windowJank = 0
    private var lastWindowJank = 0
    private var windowSkips = 0
    private var windowDrawn = 0
    private var lastWindowSkips = 0
    private val maxHz: Float by lazy {
        val d = surfaceView.display ?: return@lazy 0f
        d.supportedModes.filter { it.physicalWidth == d.mode.physicalWidth }.maxOfOrNull { it.refreshRate } ?: d.refreshRate
    }
    private val history = Array(16) { Renderer.FrameInfo() }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        choreographer.postFrameCallback(this)
        val dt = if (lastFrame == 0L) 0f else ((frameTimeNanos - lastFrame) / 1e9f).coerceAtMost(0.1f)
        val interval = if (lastFrame == 0L) 0L else frameTimeNanos - lastFrame
        lastFrame = frameTimeNanos

        val t = clock.seconds(frameTimeNanos)
        session?.update(dt) ?: table.update(t, if (clock.frozen) 0f else dt)
        energy.target = if (generating) 1f else 0f
        energy.advance(if (fixedEnergy != null) 0f else dt)
        glow = if (clock.frozen) t else glow + dt
        flow = if (clock.frozen) t * BackdropPass.flowSpeed(energy.value) else flow + dt * BackdropPass.flowSpeed(energy.value)
        backdrop.update(glow, energy.value, flow)

        val sc = swapChain ?: return
        if (!uiHelper.isReadyToRender) return
        if (renderer.beginFrame(sc, frameTimeNanos)) {
            renderer.render(backdrop.view)
            renderer.render(view)
            renderer.endFrame()
            windowDrawn++
        } else {
            windowSkips++
        }
        collect(frameTimeNanos, interval)
    }

    private fun collect(now: Long, interval: Long) {
        val hz = surfaceView.display?.refreshRate ?: 60f
        if (interval > 0) {
            windowFrames++
            windowSum += interval
            if (interval > windowWorst) windowWorst = interval
            if (interval > 1.5e9 / hz) windowJank++
        }
        if (windowStart == 0L) windowStart = now
        if (now - windowStart < 500_000_000L || windowFrames == 0) return

        val n = renderer.getFrameInfoHistory(history).coerceAtMost(history.size)
        var gpuSum = 0L; var gpuCount = 0
        for (i in 0 until n) {
            val d = history[i].gpuFrameDuration
            if (d > 0) { gpuSum += d; gpuCount++ }
        }
        val avg = windowSum / windowFrames / 1e6f
        _stats.value = FrameStats(
            refreshHz = hz,
            maxHz = maxHz,
            fps = windowDrawn * 1e9f / (now - windowStart),
            frameMs = avg,
            worstMs = windowWorst / 1e6f,
            gpuMs = if (gpuCount > 0) gpuSum / gpuCount / 1e6f else 0f,
            janksPerSecond = lastWindowJank + windowJank,
            skipsPerSecond = lastWindowSkips + windowSkips,
        )
        lastWindowJank = windowJank
        lastWindowSkips = windowSkips
        windowStart = now; windowFrames = 0; windowSum = 0; windowWorst = 0; windowJank = 0; windowSkips = 0; windowDrawn = 0
    }

    private companion object {
        // Loads the native libraries; must run before anything touches EntityManager.
        init { Utils.init() }

        /** Full-resolution faces kept around the reading position. */
        const val FACE_SLOTS = 9
    }

    fun destroy() {
        pause()
        uiHelper.detach()
        closeSession()
        table.destroy()
        backdrop.destroy()
        engine.destroyColorGrading(colorGrading)
        engine.destroyRenderer(renderer)
        engine.destroyView(view)
        engine.destroyScene(filamentScene)
        engine.destroyCameraComponent(cameraEntity)
        EntityManager.get().destroy(cameraEntity)
        engine.destroy()
    }
}

/** Scene time. Frozen clocks make screenshot frames reproducible (see SceneScreenshotTest). */
class StageClock(private val frozenAt: Float? = null) {
    private var start = 0L
    val frozen get() = frozenAt != null

    fun seconds(frameTimeNanos: Long): Float {
        frozenAt?.let { return it }
        if (start == 0L) start = frameTimeNanos
        return (frameTimeNanos - start) / 1e9f
    }

    /** Back to 0 at the next frame (a frozen clock stays put). */
    fun restart() { start = 0L }
}
