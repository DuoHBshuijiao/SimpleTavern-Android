package com.simpletavern.app.stage

import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.simpletavern.app.StApplication
import com.simpletavern.app.stage.scene.CardPrint
import com.simpletavern.app.stage.session.SessionHeader
import com.simpletavern.app.stage.session.SessionPicker
import com.simpletavern.app.stage.session.SessionSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.viewinterop.AndroidView
import com.simpletavern.app.BuildConfig
import com.simpletavern.app.stage.layers.EdgeGlowLayer
import com.simpletavern.app.stage.layers.FrameHud
import com.simpletavern.app.stage.layers.SWEEP_END
import com.simpletavern.app.stage.layers.StagePalette
import com.simpletavern.app.stage.scene.Quality
import com.simpletavern.app.stage.scene.StageClock
import com.simpletavern.app.stage.scene.StageRenderer

/**
 * The new front end: one table scene seen through one camera (scene-spec.md). Three layers, bottom to top:
 * backdrop and scene, both drawn by Filament into one SurfaceView (see [StageRenderer]), then the Compose
 * foreground (edge glow, HUD) in the window above it.
 *
 * Intent extras, for reproducible screenshots: `time` (float, freezes the scene clock), `energy`
 * (float 0..1, the generating mood), `sweep` (float, seconds since the edge sweep started), `hud` (boolean),
 * `shadows` (a [Quality.Shadows] name), `face` (a [FaceSamples] name for the top card), `chat` and `pos`
 * (open a session and freeze its reading position; with `live` true it opens there and stays movable, for
 * driving it with `adb shell input`).
 */
class StageActivity : ComponentActivity() {
    private lateinit var renderer: StageRenderer
    private lateinit var surfaceView: SurfaceView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val frozen = if (intent.hasExtra(EXTRA_TIME)) intent.getFloatExtra(EXTRA_TIME, 0f) else null
        val clock = StageClock(frozen)
        val fixedEnergy = if (intent.hasExtra(EXTRA_ENERGY)) intent.getFloatExtra(EXTRA_ENERGY, 0f) else null
        val fixedSweep = if (intent.hasExtra(EXTRA_SWEEP)) intent.getFloatExtra(EXTRA_SWEEP, 0f) else null
        val openChat = if (intent.hasExtra(EXTRA_CHAT)) intent.getIntExtra(EXTRA_CHAT, 0) else null
        val openPos = if (intent.hasExtra(EXTRA_POS)) intent.getFloatExtra(EXTRA_POS, 0f) else null
        val live = intent.getBooleanExtra(EXTRA_LIVE, false)
        val openScroll = if (intent.hasExtra(EXTRA_SCROLL)) intent.getFloatExtra(EXTRA_SCROLL, 0f) else null
        val openFull = if (intent.hasExtra(EXTRA_FULL)) intent.getFloatExtra(EXTRA_FULL, 1f) else null
        val hud = intent.getBooleanExtra(EXTRA_HUD, BuildConfig.DEBUG || BuildConfig.BUILD_TYPE == "profile")

        surfaceView = SurfaceView(this)
        renderer = StageRenderer(this, surfaceView, clock, fixedEnergy, FaceSamples.named(intent.getStringExtra(EXTRA_FACE)))
        renderer.backdrop.setPalette(StagePalette.Default.toRgb())
        if (BuildConfig.DEBUG && intent.hasExtra(EXTRA_LOOK)) {
            renderer.showEnvironment()
            renderer.table.debugLook = intent.getFloatArrayExtra(EXTRA_LOOK)
        }
        intent.getStringExtra(EXTRA_SHADOWS)?.let { name ->
            Quality.Shadows.entries.firstOrNull { it.name == name }?.let { renderer.apply(renderer.quality.copy(shadows = it)) }
        }

        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        var refresh = RefreshRequest.entries.firstOrNull { it.name == prefs.getString(KEY_REFRESH, null) } ?: RefreshRequest.MODE
        setContent {
            var shown by remember { mutableStateOf(refresh) }
            StageScreen(surfaceView, renderer, fixedSweep, hud, shown, openChat, openPos, live, openScroll, openFull) {
                refresh = RefreshRequest.entries[(refresh.ordinal + 1) % RefreshRequest.entries.size]
                prefs.edit().putString(KEY_REFRESH, refresh.name).apply()
                requestRefreshRate(refresh)
                shown = refresh
            }
        }
        requestRefreshRate(refresh)
    }

    override fun onResume() { super.onResume(); renderer.resume() }
    override fun onPause() { renderer.pause(); super.onPause() }
    override fun onDestroy() { renderer.destroy(); super.onDestroy() }

    /**
     * Ask for the fastest mode at the current resolution (120 Hz on the target phones). Vendor ROMs differ in
     * which request they honour: HyperOS on the Xiaomi 13 Ultra stays at 60 Hz with [RefreshRequest.MODE] and
     * then hides its own per-app setting ("follows the app"), so the HUD can switch between the ways of asking,
     * including not asking at all and leaving it to the system's per-app setting. The choice is remembered.
     */
    private fun requestRefreshRate(how: RefreshRequest) {
        val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display else @Suppress("DEPRECATION") windowManager.defaultDisplay
        display ?: return
        val current = display.mode
        val best = display.supportedModes
            .filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
            .maxByOrNull { it.refreshRate } ?: return
        window.attributes = window.attributes.apply {
            preferredDisplayModeId = if (how == RefreshRequest.MODE) best.modeId else 0
            preferredRefreshRate = if (how == RefreshRequest.NONE) 0f else best.refreshRate
        }
        // The stage surface votes too (Android 11+), as games do.
        renderer.frameRate = if (how == RefreshRequest.NONE) 0f else best.refreshRate
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            val category = if (how == RefreshRequest.NONE) View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT else View.REQUESTED_FRAME_RATE_CATEGORY_HIGH
            surfaceView.requestedFrameRate = category
            findViewById<ViewGroup>(android.R.id.content)?.getChildAt(0)?.requestedFrameRate = category
        }
    }

    companion object {
        const val EXTRA_TIME = "time"
        const val EXTRA_ENERGY = "energy"
        const val EXTRA_SWEEP = "sweep"
        const val EXTRA_HUD = "hud"
        /** Debug: float[2] yaw, pitch; shows the environment as the sky and points the camera there. */
        const val EXTRA_LOOK = "look"
        const val EXTRA_SHADOWS = "shadows"
        const val EXTRA_FACE = "face"
        /** Screenshots: open the n-th session of the list (int), and freeze its reading position (float). */
        const val EXTRA_CHAT = "chat"
        const val EXTRA_POS = "pos"
        const val EXTRA_LIVE = "live"
        const val EXTRA_SCROLL = "scroll"
        const val EXTRA_FULL = "fullAt"
        private const val PREFS = "stage"
        private const val KEY_REFRESH = "refresh_request"
    }
}

/** How the stage asks for a high refresh rate; see [StageActivity.requestRefreshRate]. */
enum class RefreshRequest(val label: String) {
    /** Preferred display mode id and refresh rate, the surface frame rate and the Android 15 per-view category. */
    MODE("模式"),
    /** The same without the mode id. */
    RATE("帧率"),
    /** Nothing: the system (or its per-app setting) decides. */
    NONE("不请求"),
}

@Composable
private fun StageScreen(
    surfaceView: SurfaceView,
    renderer: StageRenderer,
    fixedSweep: Float?,
    hud: Boolean,
    refresh: RefreshRequest,
    /** Screenshots: open the n-th session of the list once the table is ready, frozen at [pos] if given. */
    openChat: Int?,
    pos: Float?,
    live: Boolean,
    /** Screenshots: the text scroll of the card being read, in preview units, and how far full screen has closed in. */
    scroll: Float?,
    fullAt: Float?,
    onRefresh: () -> Unit,
) {
    var generating by remember { mutableStateOf(false) }
    // Seconds since the rim sweep started, -1 at rest. It runs once each time generation starts; only while
    // it runs does Compose draw every frame.
    val sweep = remember { mutableFloatStateOf(fixedSweep ?: -1f) }
    var sweeps by remember { mutableIntStateOf(0) }
    LaunchedEffect(sweeps) {
        if (sweeps == 0) return@LaunchedEffect
        val start = withFrameNanos { it }
        while (true) {
            val s = (withFrameNanos { it } - start) / 1e9f
            if (s > SWEEP_END) break
            sweep.floatValue = s
        }
        sweep.floatValue = -1f
    }
    val stats = renderer.stats.collectAsState()

    val core = (LocalContext.current.applicationContext as StApplication).core
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<SessionSource.Entry>?>(null) }
    var picking by remember { mutableStateOf(false) }
    var session by remember { mutableStateOf<SessionSource.Entry?>(null) }
    val inSession = session != null
    fun collect() { renderer.closeSession(); session = null; picking = true }

    suspend fun open(entry: SessionSource.Entry, start: Float?) {
        val messages = withContext(Dispatchers.IO) { SessionSource.messages(core, entry.id) }
        if (messages.isEmpty()) return
        val (back, hand) = withContext(Dispatchers.Default) { CardPrint.back(entry.title, hue = 0xFFB0526A.toInt()) to CardPrint.handFace("收牌") }
        // Wait for the table: the session borrows its mesh, materials and lighting.
        while (renderer.table.kit == null) withFrameNanos { }
        val opened = renderer.openSession(
            messages.size, back, hand, start,
            paint = { i, scroll -> messages[i].let { CardPrint.faceArt(it.number, it.suit, it.markdown, scroll) } },
            strip = { i, window, px -> CardPrint.bodyStrip(messages[i].markdown, window, px) },
        )
        if (!opened) { back.recycle(); hand.recycle(); return }
        if (start != null && pos != null && !live) renderer.session?.frozen = pos
        if (start != null) renderer.session?.frozenScroll = scroll
        if (start != null && fullAt != null) renderer.session?.let { it.frozenFull = fullAt; it.toggleFull() }
        session = entry
        picking = false
    }

    LaunchedEffect(Unit) {
        val list = withContext(Dispatchers.IO) { SessionSource.list(core) }
        entries = list
        list.forEachIndexed { i, e -> Log.i("Stage", "session $i: ${e.messages} messages, ${e.character} / ${e.title}") }
        openChat?.let { n -> list.getOrNull(n)?.let { open(it, pos) } }
    }

    BackHandler(enabled = inSession || picking) {
        when {
            renderer.session?.backFromFull() == true -> {}
            inSession -> collect()
            else -> picking = false
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(inSession) {
                if (inSession) {
                    // The hand card 「收牌」 puts the session away, like the back gesture; a double tap on the card being
                    // read opens it full screen, and closes it again.
                    detectTapGestures(
                        onTap = { p -> if (renderer.session?.handHit(p.x, p.y) == true) collect() },
                        onDoubleTap = { p -> renderer.session?.let { if (it.cardHit(p.x, p.y)) it.toggleFull() } },
                    )
                    return@pointerInput
                }
                detectTapGestures(
                    onTap = {
                        generating = !generating
                        renderer.generating = generating
                        if (generating) sweeps++
                    },
                    onDoubleTap = { renderer.table.flipOver() },
                    onLongPress = { renderer.replay() },
                )
            }
            .pointerInput(inSession) {
                if (inSession) {
                    // On the body of the card being read, the finger scrolls its text; anywhere else it moves the
                    // column, which follows the finger and is flung on release.
                    val velocity = VelocityTracker()
                    var text = false
                    detectVerticalDragGestures(
                        onDragStart = { p ->
                            velocity.resetTracking()
                            val s = renderer.session
                            text = s?.textHit(p.x, p.y) == true
                            if (text) s?.textDragStart() else s?.dragStart()
                        },
                        onDragEnd = {
                            val vy = velocity.calculateVelocity().y
                            if (text) renderer.session?.textRelease(vy) else renderer.session?.release(vy)
                        },
                        onDragCancel = { if (text) renderer.session?.textRelease(0f) else renderer.session?.release(0f) },
                    ) { change, dy ->
                        change.consume()
                        velocity.addPosition(change.uptimeMillis, change.position)
                        if (text) renderer.session?.textDragBy(dy) else renderer.session?.dragBy(dy)
                    }
                } else {
                    detectDragGestures(
                        onDragEnd = { renderer.table.release() },
                        onDragCancel = { renderer.table.release() },
                    ) { change, amount ->
                        change.consume()
                        renderer.table.dragBy(amount.x, amount.y, size.width.toFloat())
                    }
                }
            },
    ) {
        AndroidView(factory = { surfaceView }, modifier = Modifier.fillMaxSize())
        EdgeGlowLayer(sweep, StagePalette.Default)
        session?.let { entry ->
            // The header makes way for full-screen reading.
            val full by (renderer.session?.fullScreen ?: kotlinx.coroutines.flow.MutableStateFlow(false)).collectAsState()
            val alpha by androidx.compose.animation.core.animateFloatAsState(if (full) 0f else 1f, label = "header")
            Box(Modifier.graphicsLayer { this.alpha = alpha }) { SessionHeader(entry) }
        }
        if (hud) {
            var quality by remember { mutableStateOf(renderer.quality) }
            // In a session the header has the top left, so the development HUD moves to the bottom.
            FrameHud(stats, quality, onQuality = { quality = it; renderer.apply(it) }, refresh.label, onRefresh, atBottom = inSession)
        }
        if (!inSession && !picking) {
            BasicText(
                "牌局",
                style = TextStyle(fontFamily = FontFamily.Serif, fontSize = 14.sp, color = Color(0xCCE9E1CF), letterSpacing = 4.sp),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 28.dp)
                    .background(Color(0x55000000), RoundedCornerShape(16.dp))
                    .clickable { picking = true }
                    .padding(horizontal = 22.dp, vertical = 8.dp),
            )
        }
        if (picking) SessionPicker(entries, onPick = { e -> scope.launch { open(e, null) } }, onDismiss = { picking = false })
    }
}
