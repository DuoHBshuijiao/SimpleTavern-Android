package com.simpletavern.app.stage

import android.os.Build
import android.os.Bundle
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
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
 * `shadows` (a [Quality.Shadows] name), `face` (a [FaceSamples] name for the top card).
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
            StageScreen(surfaceView, renderer, fixedSweep, hud, shown) {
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

    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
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
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragEnd = { renderer.table.release() },
                    onDragCancel = { renderer.table.release() },
                ) { change, amount ->
                    change.consume()
                    renderer.table.dragBy(amount.x, amount.y, size.width.toFloat())
                }
            },
    ) {
        AndroidView(factory = { surfaceView }, modifier = Modifier.fillMaxSize())
        EdgeGlowLayer(sweep, StagePalette.Default)
        if (hud) {
            var quality by remember { mutableStateOf(renderer.quality) }
            FrameHud(stats, quality, onQuality = { quality = it; renderer.apply(it) }, refresh.label, onRefresh)
        }
    }
}
