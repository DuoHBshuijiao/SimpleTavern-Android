package com.simpletavern.app.stage

import com.simpletavern.app.dev.DevTools
import com.simpletavern.app.dev.TestBench
import kotlinx.coroutines.flow.drop
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.simpletavern.app.StApplication
import com.simpletavern.app.stage.scene.CardPrint
import com.simpletavern.app.stage.session.InputField
import com.simpletavern.app.stage.session.LiveSession
import com.simpletavern.app.stage.session.Notice
import com.simpletavern.app.stage.session.sessionDrags
import com.simpletavern.app.stage.scene.SessionScene
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.TextFieldValue
import com.simpletavern.app.stage.session.SessionSource
import com.simpletavern.app.stage.scene.TableScene
import com.simpletavern.app.stage.table.floorDrags
import com.simpletavern.app.stage.session.FullText
import com.simpletavern.app.stage.session.ModelChip
import com.simpletavern.app.stage.session.ModelChoice
import com.simpletavern.app.stage.session.ModelPanel
import com.simpletavern.app.stage.session.ModelSettings
import com.simpletavern.app.stage.session.PresetInfo
import com.simpletavern.app.stage.session.StageHeader
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.border
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
 * `shadows` (a [Quality.Shadows] name), `chat` (raise the n-th session, newest first, from its deck; `enterAt`
 * freezes how far it has risen, 0..1), `pos` (with `chat`: open it standing, its reading position frozen
 * there; with `live` true it opens there and stays movable, for
 * driving it with `adb shell input`; past the newest card it shows the input card being drawn), `draft` (text on
 * the input card), `fakeReply` (boolean: sending streams a canned reply and saves nothing, for the emulator,
 * which has no API key), `swing` (a version swipe frozen that far through, 0..1; negative swipes right),
 * `scroll` and `fullAt` (with `pos`: the text scroll, and full-screen reading frozen that far closed in; above 1
 * it opens full screen unfrozen, so the foreground draws the text).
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
        val play = Play(
            intent.getStringExtra(EXTRA_DRAFT), intent.getBooleanExtra(EXTRA_FAKE, false),
            if (intent.hasExtra(EXTRA_SWING)) intent.getFloatExtra(EXTRA_SWING, 0f) else null,
        )
        val openScroll = if (intent.hasExtra(EXTRA_SCROLL)) intent.getFloatExtra(EXTRA_SCROLL, 0f) else null
        val openFull = if (intent.hasExtra(EXTRA_FULL)) intent.getFloatExtra(EXTRA_FULL, 1f) else null
        val hud = intent.getBooleanExtra(EXTRA_HUD, BuildConfig.DEBUG || BuildConfig.BUILD_TYPE == "profile")

        surfaceView = SurfaceView(this)
        renderer = StageRenderer(this, surfaceView, clock, fixedEnergy)
        if (intent.hasExtra(EXTRA_ENTER)) renderer.fixedArrive = intent.getFloatExtra(EXTRA_ENTER, 1f)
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
            StageScreen(surfaceView, renderer, fixedSweep, hud, shown, openChat, openPos, live, play, openScroll, openFull) {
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
        const val EXTRA_ENTER = "enterAt"
        /** Screenshots: open the n-th session of the list (int), and freeze its reading position (float). */
        const val EXTRA_CHAT = "chat"
        const val EXTRA_POS = "pos"
        const val EXTRA_LIVE = "live"
        const val EXTRA_DRAFT = "draft"
        const val EXTRA_FAKE = "fakeReply"
        const val EXTRA_SWING = "swing"
        const val EXTRA_SCROLL = "scroll"
        const val EXTRA_FULL = "fullAt"
        private const val PREFS = "stage"
        private const val KEY_REFRESH = "refresh_request"
    }
}

/**
 * Screenshot and emulator switches for playing: a [draft] on the input card, a [fake] reply, and a version
 * swipe frozen [swing] of the way through (negative: to the right).
 */
private class Play(val draft: String?, val fake: Boolean, val swing: Float?)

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
    play: Play,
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
    var floor by remember { mutableStateOf<SessionSource.Table?>(null) }
    /** The session is going back down into its deck. */
    var leaving by remember { mutableStateOf(false) }
    /** The app has a connection of its own for sessions that name no preset. */
    var hasDefault by remember { mutableStateOf(false) }
    var session by remember { mutableStateOf<SessionSource.Entry?>(null) }
    var playing by remember { mutableStateOf<LiveSession?>(null) }
    var scene by remember { mutableStateOf<SessionScene?>(null) }
    val inSession = session != null
    var draft by remember { mutableStateOf(TextFieldValue(play.draft.orEmpty())) }
    var notice by remember { mutableStateOf<String?>(null) }
    // The model panel (ModelPanel.kt): this session's choice, every preset, whether the panel is open.
    var choice by remember { mutableStateOf<ModelChoice?>(null) }
    var presets by remember { mutableStateOf<List<PresetInfo>>(emptyList()) }
    var panel by remember { mutableStateOf(false) }
    /** The test bench page (dev/TestBench.kt), from a long press on the frame HUD. */
    var bench by remember { mutableStateOf(false) }
    val prefs = LocalContext.current.getSharedPreferences("stage", android.content.Context.MODE_PRIVATE)
    /** The choice made last, which new sessions (and ones that name no model) start on. */
    fun lastChoice(): ModelChoice? = prefs.getString("model_preset", null)?.let {
        ModelChoice(it, prefs.getString("model_name", null), prefs.getString("model_effort", null))
    }
    fun keepChoice(c: ModelChoice) {
        prefs.edit().putString("model_preset", c.presetId).putString("model_name", c.model).putString("model_effort", c.effort).apply()
    }
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    /** Reads the floor again (a session played or dealt); [then] runs with it. */
    suspend fun reload(then: (SessionSource.Table) -> Unit = {}) {
        val order = floor?.rows?.map { it.characterId }
        val t = withContext(Dispatchers.IO) { SessionSource.list(core, order) }
        floor = t
        renderer.table.setRows(t.rows)
        then(t)
    }

    /** Puts the session away: it goes back down into its deck, then the floor is read again. */
    fun collect() {
        focusManager.clearFocus()
        val p = playing
        renderer.generating = false
        leaving = true
        renderer.leave {
            leaving = false
            p?.close()
            if (playing === p) { playing = null; scene = null; session = null; choice = null; panel = false }
            scope.launch { reload() }
        }
    }

    fun send() {
        val p = playing ?: return
        val sc = scene ?: return
        if (draft.text.isBlank()) return
        // Nothing to play on: the panel opens instead (the draft stays).
        if (presets.none { it.id == choice?.presetId } && !play.fake && !hasDefault) {
            panel = true; notice = "先选一个模型"; return
        }
        if (!p.send(draft.text)) { notice = "上一张牌还没落定"; return }
        sc.sent()
        sc.setCards(p.cards.value)
        draft = TextFieldValue("")
        focusManager.clearFocus()
        keyboard?.hide()
    }

    /** Opens [entry]: risen from its deck at [from] on the floor, or (none) standing at once. */
    suspend fun open(entry: SessionSource.Entry, start: Float?, from: TableScene.Slot?) {
        if (session != null) return
        val p = LiveSession(core, entry.id, fake = play.fake)
        runCatching { p.load() }.onFailure { e -> notice = e.message; p.close(); return }
        if (p.cards.value.isEmpty()) { p.close(); return }
        val hue = floor?.rows?.firstOrNull { it.characterId == entry.characterId }?.hue ?: 0xFFB0526A.toInt()
        val info = from?.let { renderer.table.backInfo(it) } ?: CardPrint.BackInfo(entry.title, entry.character, SessionSource.footerOf(entry))
        val (back, hands) = withContext(Dispatchers.Default) {
            CardPrint.back(info, hue = hue) to listOf(CardPrint.handFace("收牌"), CardPrint.handFace("停止"))
        }
        // Its model: its own, else (nothing to play on otherwise) the one chosen last.
        choice = runCatching { ModelSettings.choiceOf(core, entry.id) }.getOrNull()?.let { c ->
            val last = lastChoice()
            if (presets.none { it.id == c.presetId } && last != null && presets.any { it.id == last.presetId } && !hasDefault && !play.fake) {
                runCatching { ModelSettings.apply(core, entry.id, last) }.map { last }.getOrDefault(c)
            } else c
        }
        // Wait for the table: the session borrows its mesh, materials and lighting.
        while (renderer.table.kit == null) withFrameNanos { }
        val sc = renderer.openSession(back, hands, start, from)
        if (sc == null) { back.recycle(); hands.forEach { it.recycle() }; p.close(); choice = null; return }
        sc.setCards(p.cards.value)
        sc.draft = draft.text
        sc.onSend = { send() }
        sc.onRetry = {
            // Nothing to play on: the panel opens instead, as for sending.
            if (presets.none { it.id == choice?.presetId } && !play.fake && !hasDefault) { panel = true; notice = "先选一个模型"; false }
            else p.retry()
        }
        if (start != null && pos != null && !live) sc.frozen = pos
        if (start != null) sc.frozenScroll = scroll
        // Past 1 it is not frozen: full screen closes in and settles, and the foreground takes over the text.
        if (start != null && fullAt != null) { if (fullAt <= 1f) sc.frozenFull = fullAt; sc.toggleFull() }
        sc.frozenSwing = play.swing
        playing = p; scene = sc
        session = entry
    }

    /** The slot of session [id] on the floor. */
    fun slotOf(id: String): TableScene.Slot? {
        val t = floor ?: return null
        t.rowEntries.forEachIndexed { r, list -> list.indexOfFirst { it.id == id }.takeIf { it >= 0 }?.let { return TableScene.Slot(it + 1, r) } }
        return null
    }

    /** A tap on the deck at [slot]: a session opens, the character's deck deals a new one; any other slides over. */
    fun tapDeck(slot: TableScene.Slot) {
        val t = floor ?: return
        if (session != null) return
        if (renderer.table.focus.value != slot) { renderer.table.slideTo(slot); return }
        if (slot.col >= 1) {
            t.rowEntries.getOrNull(slot.row)?.getOrNull(slot.col - 1)?.let { e -> scope.launch { open(e, null, slot) } }
            return
        }
        // The character's deck: a new session, pushed into column B, then raised from there.
        val row = t.rows.getOrNull(slot.row) ?: return
        scope.launch {
            val created = runCatching { withContext(Dispatchers.IO) { core.createChat(row.characterId) } }
                .onFailure { e -> notice = e.message ?: e.javaClass.simpleName }.getOrNull() ?: return@launch
            // A new session plays on the model chosen last.
            lastChoice()?.let { c -> runCatching { ModelSettings.apply(core, created.id, c) } }
            reload { fresh ->
                val at = slotOf(created.id)
                if (at == null) { notice = "新的一局没有开场白，牌桌上还开不了"; return@reload }
                renderer.table.pushed(at.row)
                renderer.table.slideTo(at)
                scope.launch {
                    while (!renderer.table.pushDone || renderer.table.focus.value != at) withFrameNanos { }
                    fresh.rowEntries[at.row].getOrNull(at.col - 1)?.let { open(it, null, at) }
                }
            }
        }
    }

    // The session as it plays: its cards, whether a reply is being written, and what went wrong.
    LaunchedEffect(playing, scene) {
        val p = playing ?: return@LaunchedEffect
        val sc = scene ?: return@LaunchedEffect
        launch { p.cards.collect { sc.setCards(it) } }
        launch {
            var was = false
            p.generating.collect { g ->
                sc.generating = g
                renderer.generating = g
                if (g && !was) sweeps++
                was = g
            }
        }
        p.notices.collect { notice = it }
    }
    LaunchedEffect(notice) { if (notice != null) { kotlinx.coroutines.delay(5000); notice = null } }
    // The keyboard: the camera lowers for it while the input card is out, and it goes when the card does.
    val imePx = WindowInsets.ime.getBottom(LocalDensity.current)
    LaunchedEffect(imePx, scene) { scene?.keyboard(imePx.toFloat()) }
    val inputOut by (scene?.inputOut ?: remember { kotlinx.coroutines.flow.MutableStateFlow(false) }).collectAsState()
    LaunchedEffect(inputOut) { if (!inputOut) { focusManager.clearFocus(); keyboard?.hide() } }

    LaunchedEffect(Unit) {
        hasDefault = runCatching { ModelSettings.hasDefaultConnection(core) }.getOrDefault(false)
        presets = runCatching { ModelSettings.presets(core) }.getOrDefault(emptyList())
        reload { t ->
            t.entries.forEachIndexed { i, e -> Log.i("Stage", "session $i: ${e.messages} messages, ${e.character} / ${e.title}") }
            val first = openChat?.let { t.entries.getOrNull(it) }
            first?.let { e -> slotOf(e.id)?.let(renderer.table::jump) }
            if (first != null) scope.launch { open(first, pos, if (pos != null) null else slotOf(first.id)) }
        }
    }

    // The test bench changed the data under the stage (an import): the floor and presets are read again. A session
    // being played is left alone; putting it away reads the floor anyway.
    LaunchedEffect(Unit) {
        DevTools.changes.drop(1).collect {
            presets = runCatching { ModelSettings.presets(core) }.getOrDefault(emptyList())
            if (session == null) reload()
        }
    }

    // Back: out of full-screen reading, then the input card back on the deck, then the session put away; that
    // last one follows the finger (predictive back), and goes back down only once it is let go.
    PredictiveBackHandler(enabled = inSession) { progress ->
        val sc = scene
        // Decided once as the gesture starts: once the session follows the finger it no longer stands.
        val putsAway = sc != null && !sc.backPending && renderer.standing
        try {
            progress.collect { e -> if (putsAway) renderer.leaveFollow(e.progress) }
            when {
                sc?.back() == true -> {}
                else -> collect()
            }
        } catch (c: kotlinx.coroutines.CancellationException) {
            if (putsAway) renderer.leaveCancel()
            throw c
        }
    }

    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(inSession) {
                if (inSession) {
                    // The hand card puts the session away like the back gesture (「收牌」), or stops the reply being
                    // written (「停止」); a double tap on the card being read opens it full screen, and closes it again.
                    detectTapGestures(
                        onTap = { p ->
                            if (renderer.standing && scene?.handHit(p.x, p.y) == true) {
                                if (playing?.generating?.value == true) playing?.stop() else collect()
                            }
                        },
                        onDoubleTap = { p -> scene?.let { if (renderer.standing && it.cardHit(p.x, p.y)) it.toggleFull() } },
                    )
                }
            }
            .pointerInput(inSession) {
                if (inSession) {
                    sessionDrags({ scene }) { index, to -> playing?.swipe(index, to) == true }
                } else {
                    floorDrags({ renderer.table }) { slot -> tapDeck(slot) }
                }
            },
    ) {
        AndroidView(factory = { surfaceView }, modifier = Modifier.fillMaxSize())
        EdgeGlowLayer(sweep, StagePalette.Default)
        val full by (scene?.fullScreen ?: remember { kotlinx.coroutines.flow.MutableStateFlow(false) }).collectAsState()
        // One header from the floor into the session: on the floor it names the deck at the centre, in the session
        // the same words. It makes way for full-screen reading, and for the input card raised over the keyboard.
        run {
            val near by renderer.table.nearest.collectAsState()
            val t = floor
            val entry = session
            val head: Pair<String, String>? = when {
                entry != null -> entry.character.ifBlank { entry.title } to listOf(entry.title, choice?.model ?: presets.firstOrNull { it.id == choice?.presetId }?.models?.firstOrNull() ?: entry.model).filter { it.isNotBlank() }.joinToString("  ·  ")
                t != null && near != null -> {
                    val f = near!!
                    val row = t.rows.getOrNull(f.row)
                    val e = t.rowEntries.getOrNull(f.row)?.getOrNull(f.col - 1)
                    when {
                        row == null -> null
                        e == null -> row.name to if (row.sessions.isEmpty()) "角色牌组  ·  点一下开第一局" else "角色牌组  ·  点一下开新的一局"
                        else -> row.name to listOf(e.title, e.model).filter { it.isNotBlank() }.joinToString("  ·  ")
                    }
                }
                else -> null
            }
            val alpha by androidx.compose.animation.core.animateFloatAsState(if (head == null || full || inputOut && imePx > 0) 0f else 1f, label = "header")
            if (head != null) Box(Modifier.graphicsLayer { this.alpha = alpha }) { StageHeader(head.first, head.second) }
        }
        scene?.let { sc ->
            val writing by sc.writing.collectAsState()
            if (writing) InputField(sc, draft, { draft = it; sc.draft = it.text }, focus)
            // Full-screen reading's text, at the screen's own resolution; and the switch to the card's reasoning.
            FullText(sc.overlay)
            val hasReasoning by sc.hasReasoning.collectAsState()
            val reasoning by sc.reasoning.collectAsState()
            if (full && hasReasoning) {
                Row(
                    Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(end = 16.dp, bottom = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for ((label, on) in listOf("正文" to false, "思考" to true)) {
                        val picked = reasoning == on
                        BasicText(
                            label,
                            style = TextStyle(fontFamily = FontFamily.Serif, fontSize = 14.sp, color = if (picked) Color(0xFF15120F) else Color(0xFFE9E1CF)),
                            modifier = Modifier
                                .background(if (picked) Color(0xFFC9A354) else Color(0xCC15120F), RoundedCornerShape(18.dp))
                                .border(1.dp, Color(0x88C9A354), RoundedCornerShape(18.dp))
                                .clickable { sc.showReasoning(on) }
                                .padding(horizontal = 18.dp, vertical = 10.dp),
                        )
                    }
                }
            }
            // The model, at the thumb, once the session stands; hidden while reading full screen or writing over the keyboard.
            var risen by remember(sc) { mutableStateOf(false) }
            LaunchedEffect(sc) { while (!renderer.standing) withFrameNanos { }; risen = true }
            if (risen && !full && !(inputOut && imePx > 0) && !panel && !leaving) {
                ModelChip(choice, presets, onClick = { panel = true },
                    // Right, above the hand card's top, which holds the bottom middle.
                    modifier = Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(end = 14.dp, bottom = 150.dp))
            }
        }
        if (hud) {
            var quality by remember { mutableStateOf(renderer.quality) }
            // The header has the top left, so the development HUD keeps to the bottom.
            FrameHud(stats, quality, onQuality = { quality = it; renderer.apply(it) }, refresh.label, onRefresh, atBottom = true,
                onLongPress = if (DevTools.enabled) ({ bench = true }) else null)
        }
        val chatId = session?.id
        if (panel && chatId != null) {
            ModelPanel(core, chatId, choice,
                onChoice = { c -> choice = c; keepChoice(c) },
                onPresets = { presets = it },
                onDismiss = { panel = false })
        }
        notice?.let { Notice(it) }
        val devBusy by DevTools.busy.collectAsState()
        devBusy?.let { Notice("$it…") }
        if (bench) TestBench(core, onClose = { bench = false })
        if (!inSession) {
            val t = floor
            if (t != null && t.rows.isEmpty()) {
                BasicText(
                    "牌桌上还没有角色",
                    style = TextStyle(fontFamily = FontFamily.Serif, fontSize = 14.sp, color = Color(0xCCE9E1CF), letterSpacing = 4.sp),
                    modifier = Modifier.align(Alignment.Center),
                )
            }
        }
    }
}
