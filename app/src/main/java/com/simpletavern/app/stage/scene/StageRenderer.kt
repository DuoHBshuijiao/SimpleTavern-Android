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
 * The table is always there under a session: [openSession] raises the session from the focused deck while the
 * camera comes up off the floor (scene-spec §6, §8), and [leave] lays it back down (§18). Only once the session
 * stands does the floor leave the scene, and it comes back before the session starts down.
 *
 * The backdrop's flow and the generating mood (set by [generating]) are the only other state here.
 */
class StageRenderer(
    context: Context,
    private val surfaceView: SurfaceView,
    private val clock: StageClock,
    /** Freezes the generating mood for screenshots. */
    private val fixedEnergy: Float? = null,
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
    /** The session being read (or rising, or going back down); null on the table. */
    var session: SessionScene? = null
        private set
    /** How far the session has risen from its deck (see [SessionScene.arrive]), where it is heading, and the
     *  deck it rose from; [fixedArrive] freezes it for screenshots. */
    private var arrive = 1f
    private var arriveTarget = 1f
    var fixedArrive: Float? = null
    private var risenFrom: TableScene.Slot? = null
    private var onLeft: (() -> Unit)? = null
    /** Whether the session stands (not rising, not going back): the finger may play it. */
    val standing get() = session != null && arrive >= 1f && arriveTarget >= 1f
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

        table = TableScene(engine, context.assets, filamentScene, camera) { clock.restart() }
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
     * Raises a session from the deck at [from] (the focused one, at the origin): [back] is the session's own back,
     * [hands] the faces of the card held in the hand (「收牌」, then 「停止」), painted already; its cards come
     * through [SessionScene.setCards]. With no [from] it stands at once. Needs the table dressed.
     */
    fun openSession(back: CardPrint.Side, hands: List<android.graphics.Bitmap>, start: Float?, from: TableScene.Slot?): SessionScene? {
        val kit = table.kit ?: return null
        closeSession()
        val art = uploadTexture(engine, back.art, srgb = true)
        val finish = uploadTexture(engine, back.finish, srgb = false)
        val handArts = hands.map { uploadTexture(engine, it, srgb = true) }
        back.recycle(); hands.forEach { it.recycle() }
        sessionBack = listOf(art, finish) + handArts
        val s = SessionScene(
            engine, filamentScene, camera, kit.copy(back = CardSide(art, finish)), handArts.map { CardSide(it, kit.finish) }, start,
        ).also { it.resize(width, height); it.fillOn = quality.fill }
        session = s
        risenFrom = from
        arrive = if (from == null) 1f else 0f
        arriveTarget = 1f
        if (from != null) s.deckCards = table.cardsAt(from)
        s.arrive = fixedArrive ?: arrive
        table.lifted = from != null
        table.ownsCamera = false
        table.visible = from != null
        return s
    }

    /** Lays the session back down into its deck, then [done] (the session is gone by then). */
    fun leave(done: () -> Unit) {
        if (session == null) { done(); return }
        onLeft = done
        following = false
        arriveTarget = 0f
        table.visible = true
        if (risenFrom == null) finishLeaving()
    }

    /**
     * The back gesture is being dragged [progress] (0..1) of the way: the session starts down with the finger, a
     * little, eased towards where the finger is (gesture events come unevenly). While it follows, nothing else
     * moves [arrive]: standing back up on its own fought the finger, and the session jumped between the two.
     */
    fun leaveFollow(progress: Float) {
        if (session == null || arriveTarget < 1f) return
        following = true
        followTo = 1f - progress.coerceIn(0f, 1f) * FOLLOW
    }

    /** The back gesture was let go without going back: the session stands up again. */
    fun leaveCancel() { following = false; arriveTarget = 1f }
    private var following = false
    private var followTo = 1f

    private fun finishLeaving() {
        closeSession()
        risenFrom?.let { table.land(it) }
        risenFrom = null
        onLeft?.invoke(); onLeft = null
    }

    /** Takes the session away at once. */
    fun closeSession() {
        val s = session ?: return
        s.destroy()
        session = null
        sessionBack.forEach(engine::destroyTexture)
        sessionBack = emptyList()
        table.lifted = false
        table.mist = 0f
        table.visible = true
        table.ownsCamera = true
        table.resize(width, height)
        arrive = 1f; arriveTarget = 1f; following = false
    }

    private fun advanceArrival(dt: Float) {
        val s = session ?: return
        if (following) arrive += (followTo - arrive) * (1f - kotlin.math.exp(-dt * 14f))
        else if (arrive < arriveTarget) arrive = minOf(arriveTarget, arrive + dt / ENTER_SECONDS)
        else if (arrive > arriveTarget) arrive = maxOf(arriveTarget, arrive - dt / LEAVE_SECONDS)
        val a = fixedArrive ?: arrive
        s.arrive = a
        // The floor stays in sight while the deck lifts away from it, and goes as the deck opens.
        table.mist = Motion.smooth(0.45f, 0.95f, a)
        // The floor goes once the session stands, and comes back as soon as it starts down.
        table.visible = a < 1f
        if (arriveTarget <= 0f && arrive <= 0f && fixedArrive == null) finishLeaving()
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
        advanceArrival(dt)
        table.update(if (clock.frozen && session == null) 0f else dt)
        session?.update(dt)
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

        /** Rising from the deck takes this long (scene-spec §6; the author asked to see the deck lift well up into
         *  the air first, and takes up to 5 s of animation), going back down this long (§18). */
        const val ENTER_SECONDS = 3.4f
        const val LEAVE_SECONDS = 2.6f
        /** How far down (of [arrive]) the session follows the back gesture before it is let go: the newest
         *  cards start closing up, a preview of putting it away. */
        const val FOLLOW = 0.06f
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
