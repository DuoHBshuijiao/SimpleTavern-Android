package com.simpletavern.app.stage

import com.simpletavern.app.dev.DevTools
import com.simpletavern.app.dev.TestBench
import com.simpletavern.app.stage.ledger.FullEditor
import com.simpletavern.app.stage.ledger.MenuItem
import com.simpletavern.app.stage.ledger.OptionMenu
import com.simpletavern.app.stage.pages.CharacterPage
import com.simpletavern.app.stage.pages.AppendMessagePage
import com.simpletavern.app.stage.pages.AttachmentCleanPage
import com.simpletavern.app.stage.pages.CharacterCardImportPage
import com.simpletavern.app.stage.pages.MessageExportPage
import com.simpletavern.app.stage.pages.QuickMessagesPage
import com.simpletavern.app.stage.pages.PromptInjectionLibraryPage
import com.simpletavern.app.stage.pages.SessionContextPage
import com.simpletavern.app.stage.pages.UsagePage
import com.simpletavern.app.stage.pages.ToolRequestPage
import com.simpletavern.app.stage.pages.WorkspacePage
import com.simpletavern.app.stage.pages.ErrorPage
import com.simpletavern.app.stage.pages.PersonaFor
import com.simpletavern.app.stage.pages.PersonaPage
import com.simpletavern.app.stage.pages.ReaderPrefs
import com.simpletavern.app.stage.pages.SessionGo
import com.simpletavern.app.stage.pages.SessionPage
import com.simpletavern.app.stage.pages.SettingsGo
import com.simpletavern.app.stage.pages.SettingsPage
import com.simpletavern.app.stage.pages.AttachmentBar
import com.simpletavern.app.stage.pages.Attachments
import com.simpletavern.app.stage.pages.AttachmentsPage
import com.simpletavern.app.stage.pages.ReuseFilesPage
import com.simpletavern.app.stage.pages.DataPage
import com.simpletavern.app.stage.pages.MemoryPage
import com.simpletavern.app.stage.pages.SearchPage
import com.simpletavern.app.stage.pages.GlobalSearchPage
import com.simpletavern.app.stage.pages.HttpLogPage
import com.simpletavern.app.stage.pages.SessionImport
import com.simpletavern.app.stage.pages.SessionSearch
import com.simpletavern.app.stage.pages.SessionWorldBooksPage
import com.simpletavern.app.stage.pages.WelcomePage
import com.simpletavern.app.stage.pages.WorldBookLibraryPage
import com.simpletavern.core.model.AttachmentRef
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.imePadding
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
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
import androidx.compose.ui.text.TextRange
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
        ReaderPrefs.load(this)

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

/** A ledger page over the stage (dev-plan M1); one at a time. */
private sealed interface Page {
    data object Settings : Page
    data object Bench : Page
    /** A character card to write; a new one with no id. */
    data class Character(val id: String?) : Page
    data class Personas(val purpose: PersonaFor) : Page
    data class Session(val chatId: String) : Page
    data class Error(val text: String) : Page
    /** Card [index] (numbered [number]) of the session being played, being edited from [text]. */
    /** [sendable]: a card of the player's, which can be saved and sent again; [after] cards follow it. */
    data class Edit(val index: Int, val number: Int, val text: String, val sendable: Boolean, val after: Int) : Page
    /** The model presets, managed outside a session. */
    data object Presets : Page
    data object WorldBooks : Page
    data object Data : Page
    /** The first open: nothing on the table yet. */
    data object Welcome : Page
    data class SessionBooks(val chatId: String) : Page
    data class Memory(val chatId: String) : Page
    data class Search(val chatId: String) : Page
    data class Files(val title: String, val files: List<AttachmentRef>) : Page
    data object GlobalSearch : Page
    data object HttpLog : Page
    data class SessionContext(val chatId: String) : Page
    /** Spending in session [chatId], or everywhere. */
    data class Usage(val chatId: String?) : Page
    data object CleanFiles : Page
    data class Append(val chatId: String) : Page
    data class ExportSome(val chatId: String) : Page
    /** From settings, or while writing, where a tap puts one into the message. */
    data class QuickMessages(val picking: Boolean) : Page
    data object ImportCard : Page
    data object Injections : Page
    data class Workspace(val chatId: String) : Page
    /** Files sent before, to send with the message being written in session [chatId]. */
    data class ReuseFiles(val chatId: String) : Page
}

/** The options a long press brought up. */
private class Menu(val title: String, val subtitle: String?, val items: List<MenuItem>)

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
    /** A line that only informs (copied, and the like): shown as a notice, but nothing opens from it. */
    var info by remember { mutableStateOf<String?>(null) }
    // The model panel (ModelPanel.kt): this session's choice, every preset, whether the panel is open.
    var choice by remember { mutableStateOf<ModelChoice?>(null) }
    var presets by remember { mutableStateOf<List<PresetInfo>>(emptyList()) }
    var panel by remember { mutableStateOf(false) }
    /** The ledger page open over the stage, and the options of a long press. */
    var page by remember { mutableStateOf<Page?>(null) }
    var menu by remember { mutableStateOf<Menu?>(null) }
    val overlay = page != null || menu != null
    /** Files picked to go with the next message, already copied into the app; and one being copied. */
    var files by remember { mutableStateOf<List<AttachmentRef>>(emptyList()) }
    var copying by remember { mutableStateOf(false) }
    /** The first open was offered once already (this run). */
    var welcomed by remember { mutableStateOf(false) }
    /** A search hit to go to once its session stands: the session and the message version. */
    var jump by remember { mutableStateOf<Pair<String, String>?>(null) }
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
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

    /** Puts the session away: it goes back down into its deck, then the floor is read again (or [after] runs, which does). */
    fun collect(after: (() -> Unit)? = null) {
        focusManager.clearFocus()
        val p = playing
        renderer.generating = false
        leaving = true
        renderer.leave {
            leaving = false
            p?.close()
            if (playing === p) { playing = null; scene = null; session = null; choice = null; panel = false; files = emptyList() }
            if (after != null) after() else scope.launch { reload() }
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
        if (copying) { notice = "附件还在放进来"; return }
        if (!p.send(draft.text, files)) { notice = "上一张牌还没落定"; return }
        files = emptyList()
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

    /**
     * Raises session [id] from the floor: the floor is read again, slides to its deck (pushed into column B, as a
     * new session is) and the deck rises. [missing] is said when it has no deck (no messages yet).
     */
    fun raise(id: String, missing: String = "这一局还没有消息，牌桌上还开不了") {
        scope.launch {
            reload { fresh ->
                val at = slotOf(id)
                if (at == null) { notice = missing; return@reload }
                renderer.table.pushed(at.row)
                renderer.table.slideTo(at)
                scope.launch {
                    while (!renderer.table.pushDone || renderer.table.focus.value != at) withFrameNanos { }
                    fresh.rowEntries[at.row].getOrNull(at.col - 1)?.let { open(it, null, at) }
                }
            }
        }
    }

    /** Goes to session [id] (a fork, a branch, a new one): the one being played is put away first. */
    fun switchTo(id: String) { if (session != null) collect { raise(id) } else raise(id) }

    /**
     * A new session of [characterId] opening with greeting [opening] (0 the first message, then the alternates), on
     * the model chosen last, pushed into column B and raised from there.
     */
    fun deal(characterId: String, opening: Int = 0) {
        scope.launch {
            val created = runCatching { withContext(Dispatchers.IO) { core.createChat(characterId, openingMessageIndex = opening) } }
                .onFailure { e -> notice = e.message ?: e.javaClass.simpleName }.getOrNull() ?: return@launch
            // A character played before keeps its own model; a new one starts on the last one chosen anywhere.
            if (created.overrides.presetId == null) lastChoice()?.let { c -> runCatching { ModelSettings.apply(core, created.id, c) } }
            raise(created.id, "新的一局没有开场白，牌桌上还开不了")
        }
    }

    /**
     * A new session of the character [name]: with alternate greetings (feature C04) the player picks which one it
     * opens with first. Every greeting is still a version of the opening card, so a swipe there changes it later.
     */
    fun dealAsking(characterId: String, name: String) {
        scope.launch {
            val openings = runCatching { withContext(Dispatchers.IO) { core.characterOpeningMessages(characterId) } }.getOrDefault(emptyList())
            if (openings.count { it.isNotBlank() } <= 1) { deal(characterId); return@launch }
            menu = Menu(name, "用哪个开场开这一局", openings.mapIndexedNotNull { i, text ->
                val first = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return@mapIndexedNotNull null
                MenuItem(if (i == 0) "首句" else "额外首句 $i", first.take(40) + if (first.length > 40) "…" else "") { deal(characterId, i) }
            })
        }
    }

    /** Runs a change to the data; its error becomes the notice. */
    fun change(block: suspend () -> Unit) {
        scope.launch { runCatching { block() }.onFailure { e -> notice = e.message ?: e.javaClass.simpleName } }
    }

    /** A file to read in as a new session of this character (features I08, I09). */
    var importFor by remember { mutableStateOf<String?>(null) }
    val pickSessionFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val character = importFor
        importFor = null
        if (uri != null && character != null) change {
            val name = runCatching {
                context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }.getOrNull() ?: "导入的会话"
            val id = withContext(Dispatchers.IO) {
                val text = context.contentResolver.openInputStream(uri)!!.use { it.readBytes().toString(Charsets.UTF_8) }
                SessionImport.create(core, character, name.substringBeforeLast('.'), SessionImport.parse(name.lowercase(), text))
            }
            raise(id)
        }
    }

    /** A long press on the deck at [slot] (dev-plan M1): what can be done with that character or session. */
    fun deckMenu(slot: TableScene.Slot) {
        val t = floor ?: return
        if (session != null) return
        val row = t.rows.getOrNull(slot.row) ?: return
        renderer.table.slideTo(slot)
        menu = if (slot.col == 0) Menu(row.name, "角色牌组", listOf(
            MenuItem("开新的一局") { dealAsking(row.characterId, row.name) },
            MenuItem("换个身份开一局…") { page = Page.Personas(PersonaFor.NewSession(row.characterId)) },
            MenuItem("编辑角色…", "名称、设定、首句和额外首句") { page = Page.Character(row.characterId) },
            MenuItem("导入一局…", "Markdown、TXT、JSON、JSONL 或请求 JSON") { importFor = row.characterId; pickSessionFile.launch(arrayOf("text/*", "application/json", "application/octet-stream", "*/*")) },
            MenuItem("新建角色…") { page = Page.Character(null) },
        )) else {
            val e = t.rowEntries.getOrNull(slot.row)?.getOrNull(slot.col - 1) ?: return
            Menu(e.title, "${row.name} · ${e.messages} 条消息", listOf(
                MenuItem("打开") {
                    scope.launch { while (renderer.table.focus.value != slot) withFrameNanos { }; open(e, null, slot) }
                },
                MenuItem("这一局…", "名称、身份、创建分支、删除") { page = Page.Session(e.id) },
                MenuItem("删除这一局", danger = true, confirm = "确认删除「${e.title}」") {
                    change { withContext(Dispatchers.IO) { core.deleteChat(e.id) }; reload() }
                },
            ))
        }
    }

    /** A long press on card [i] of the session (scene-spec §13, as a list until M3): edit, start over, fork, delete. */
    fun cardMenu(i: Int) {
        val p = playing ?: return
        val c = p.cards.value.getOrNull(i) ?: return
        val busy = p.generating.value || c.live || c.nodeId == null || play.fake
        val after = p.after(i)
        val sub = when {
            busy -> "正在写回复，写完才能改"
            c.versions > 1 -> "第 ${c.version + 1} 个版本，共 ${c.versions} 个"
            else -> null
        }
        menu = Menu("第 ${c.number} 张", sub, buildList {
            if (c.attachments.isNotEmpty()) add(MenuItem("看附件（${c.attachments.size}）") { page = Page.Files("第 ${c.number} 张的附件", c.attachments) })
            if (!c.processOnly) {
                add(MenuItem("编辑", enabled = !busy) { page = Page.Edit(i, c.number, c.markdown, c.suit == CardPrint.Suit.USER, after) })
                add(MenuItem("复制正文") { clipboard.setText(AnnotatedString(c.markdown)); info = "已复制第 ${c.number} 张" })
            }
            if (c.suit != CardPrint.Suit.SYSTEM) add(MenuItem(
                if (c.suit == CardPrint.Suit.CHARACTER) "从这里重新生成" else "从这里要回复",
                if (after > 0) "后面的 $after 张牌会先删掉" else null, enabled = !busy,
                confirm = if (after > 0) "删掉后面 $after 张，再生成" else null,
            ) {
                if (presets.none { it.id == choice?.presetId } && !hasDefault) { panel = true; notice = "先选一个模型" }
                else if (!p.regenerateFrom(i)) notice = "现在不能重新生成"
            })
            add(MenuItem("从这里分叉", "新开一局，带上到这张为止的历史", enabled = !busy) {
                change { val id = p.fork(i); switchTo(id) }
            })
            add(MenuItem(if (c.contextStart) "取消上下文起点" else "从这张起算上下文",
                if (c.contextStart) "前面的牌重新发给模型" else "前面的牌留着，不再发给模型", enabled = !busy) {
                change { p.setContextStart(if (c.contextStart) null else i) }
            })
            if (c.versions > 1) add(MenuItem("删掉这个版本", danger = true, enabled = !busy, confirm = "确认删掉第 ${c.version + 1} 个版本") {
                change { p.deleteVersion(i) }
            })
            add(MenuItem("删掉这张牌", "只删这一张，后面的不动", danger = true, enabled = !busy && p.cards.value.size > 1, confirm = "确认删掉第 ${c.number} 张") {
                change { p.delete(i) }
            })
        })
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
        dealAsking(row.characterId, row.name)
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
    // A hit from searching every session: once that session stands, its card (and version) comes up.
    LaunchedEffect(jump, playing, scene) {
        val (chat, candidate) = jump ?: return@LaunchedEffect
        val p = playing ?: return@LaunchedEffect
        val sc = scene ?: return@LaunchedEffect
        if (p.chatId != chat) return@LaunchedEffect
        while (!renderer.standing) withFrameNanos { }
        jump = null
        SessionSearch.locate(p.cards.value, candidate)?.let { (i, v) ->
            sc.goTo(i)
            if (v != p.cards.value.getOrNull(i)?.version) p.swipe(i, v)
        } ?: run { info = "那条消息不在牌上（工具或隐藏的消息）" }
    }
    LaunchedEffect(notice) { if (notice != null) { kotlinx.coroutines.delay(5000); notice = null } }
    LaunchedEffect(info) { if (info != null) { kotlinx.coroutines.delay(2500); info = null } }
    // The keyboard: the camera lowers for it while the input card is out, and it goes when the card does.
    val imePx = WindowInsets.ime.getBottom(LocalDensity.current)
    LaunchedEffect(imePx, scene) { scene?.keyboard(imePx.toFloat()) }
    val inputOut by (scene?.inputOut ?: remember { kotlinx.coroutines.flow.MutableStateFlow(false) }).collectAsState()
    LaunchedEffect(inputOut) { if (!inputOut) { focusManager.clearFocus(); keyboard?.hide() } }

    LaunchedEffect(Unit) {
        hasDefault = runCatching { ModelSettings.hasDefaultConnection(core) }.getOrDefault(false)
        presets = runCatching { ModelSettings.presets(core) }.getOrDefault(emptyList())
        reload { t ->
            // Nothing on the table: the first open (feature G15).
            if (t.rows.isEmpty() && openChat == null && !welcomed) { welcomed = true; page = Page.Welcome }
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
    PredictiveBackHandler(enabled = inSession && !overlay) { progress ->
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
            .pointerInput(inSession, overlay) {
                if (inSession && !overlay) {
                    // The hand card puts the session away like the back gesture (「收牌」), or stops the reply being
                    // written (「停止」); a double tap on the card being read opens it full screen, and closes it again.
                    detectTapGestures(
                        onTap = { p ->
                            if (renderer.standing && scene?.handHit(p.x, p.y) == true) {
                                if (playing?.generating?.value == true) playing?.stop() else collect()
                            } else if (renderer.standing) scene?.tapProcess(p.x, p.y)
                        },
                        onDoubleTap = { p -> scene?.let { if (renderer.standing && it.cardHit(p.x, p.y)) it.toggleFull() } },
                    )
                }
            }
            .pointerInput(inSession, overlay) {
                when {
                    overlay -> {}
                    inSession -> sessionDrags({ scene }, onLongPress = { i -> cardMenu(i) }) { index, to -> playing?.swipe(index, to) == true }
                    else -> floorDrags({ renderer.table }, onLongPress = { slot -> deckMenu(slot) }) { slot -> tapDeck(slot) }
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
            // What goes with the message, over the keyboard (features F03, F05).
            val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                val chat = session?.id
                if (uri != null && chat != null) {
                    copying = true
                    scope.launch {
                        runCatching { Attachments.import(core, context, chat, uri) }
                            .onSuccess { files = files + it }.onFailure { e -> notice = e.message ?: e.javaClass.simpleName }
                        copying = false
                    }
                }
            }
            if (writing && !play.fake) AttachmentBar(files, copying, onAdd = { pickFile.launch(arrayOf("image/*", "text/*", "application/pdf", "application/json", "*/*")) },
                onReuse = { session?.id?.let { page = Page.ReuseFiles(it) } },
                onQuick = { page = Page.QuickMessages(true) },
                onRemove = { f -> files = files - f }, modifier = Modifier.align(Alignment.BottomStart).navigationBarsPadding().imePadding())
            // Full-screen reading's text, at the screen's own resolution.
            FullText(sc.overlay)
            // The model, at the thumb, once the session stands; hidden while reading full screen or writing over the keyboard.
            var risen by remember(sc) { mutableStateOf(false) }
            LaunchedEffect(sc) { while (!renderer.standing) withFrameNanos { }; risen = true }
            if (risen && !full && !(inputOut && imePx > 0) && !panel && !leaving && !overlay) {
                // Right, above the hand card's top, which holds the bottom middle: this session's page over its model
                // (the left is the development HUD's).
                androidx.compose.foundation.layout.Column(
                    Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(start = 120.dp, end = 14.dp, bottom = 150.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.End,
                ) {
                    StageChip("本局") { session?.let { page = Page.Session(it.id) } }
                    ModelChip(choice, presets, onClick = { panel = true })
                }
            }
        }
        if (hud) {
            var quality by remember { mutableStateOf(renderer.quality) }
            // The header has the top left, so the development HUD keeps to the bottom.
            FrameHud(stats, quality, onQuality = { quality = it; renderer.apply(it) }, refresh.label, onRefresh, atBottom = true,
                onLongPress = if (DevTools.enabled) ({ page = Page.Bench }) else null)
        }
        val chatId = session?.id
        if (panel && chatId != null) {
            ModelPanel(core, chatId, choice,
                onChoice = { c -> choice = c; keepChoice(c) },
                onPresets = { presets = it },
                onDismiss = { panel = false })
        }
        if (!inSession && !overlay && floor != null) {
            StageChip("设置", Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(end = 14.dp, bottom = 28.dp)) { page = Page.Settings }
        }
        menu?.let { m -> OptionMenu(m.title, m.subtitle, m.items, onDismiss = { if (menu === m) menu = null }) }
        when (val pg = page) {
            null -> {}
            Page.Bench -> TestBench(core, onClose = { page = null })
            Page.Settings -> SettingsPage(onGo = { go ->
                page = when (go) {
                    SettingsGo.PERSONAS -> Page.Personas(PersonaFor.Manage)
                    SettingsGo.NEW_CHARACTER -> Page.Character(null)
                    SettingsGo.TEST_BENCH -> Page.Bench
                    SettingsGo.PRESETS -> Page.Presets
                    SettingsGo.WORLD_BOOKS -> Page.WorldBooks
                    SettingsGo.DATA -> Page.Data
                    SettingsGo.SEARCH -> Page.GlobalSearch
                    SettingsGo.HTTP_LOG -> Page.HttpLog
                    SettingsGo.INJECTIONS -> Page.Injections
                    SettingsGo.USAGE -> Page.Usage(null)
                    SettingsGo.CLEAN_FILES -> Page.CleanFiles
                    SettingsGo.QUICK_MESSAGES -> Page.QuickMessages(false)
                    SettingsGo.IMPORT_CARD -> Page.ImportCard
                }
            }, onClose = { page = null })
            Page.Injections -> PromptInjectionLibraryPage(core, onClose = { page = null })
            is Page.SessionContext -> SessionContextPage(core, pg.chatId, onClose = {
                page = Page.Session(pg.chatId)
                playing?.takeIf { it.chatId == pg.chatId }?.let { p -> change { p.refresh() } }
            })
            is Page.Usage -> UsagePage(core, pg.chatId, onClose = { page = pg.chatId?.let { Page.Session(it) } ?: Page.Settings })
            Page.CleanFiles -> AttachmentCleanPage(core, onClose = { page = Page.Settings })
            is Page.Append -> AppendMessagePage(core, pg.chatId, busy = playing?.generating?.value == true, onDone = {
                page = null
                playing?.takeIf { it.chatId == pg.chatId }?.let { p -> change { p.refresh() } }
            }, onClose = { page = Page.Session(pg.chatId) })
            is Page.ExportSome -> MessageExportPage(core, pg.chatId, onClose = { page = Page.Session(pg.chatId) })
            is Page.QuickMessages -> QuickMessagesPage(core, onPick = if (!pg.picking) null else { text: String ->
                val next = (if (draft.text.isBlank()) "" else draft.text.trimEnd() + "\n\n") + text
                draft = TextFieldValue(next, TextRange(next.length))
                scene?.draft = next
                page = null
            }, onClose = { page = if (pg.picking) null else Page.Settings })
            Page.ImportCard -> CharacterCardImportPage(core, onDone = { id ->
                page = null
                if (session == null) scope.launch {
                    reload { t -> t.rows.indexOfFirst { it.characterId == id }.takeIf { it >= 0 }?.let { renderer.table.slideTo(TableScene.Slot(0, it)) } }
                }
            }, onClose = { page = Page.Settings })
            is Page.Workspace -> WorkspacePage(core, pg.chatId, onClose = { page = Page.Session(pg.chatId) })
            is Page.ReuseFiles -> ReuseFilesPage(core, pg.chatId, onPick = { f -> files = files + f; page = null }, onClose = { page = null })
            Page.HttpLog -> HttpLogPage(core, onClose = { page = null })
            Page.GlobalSearch -> GlobalSearchPage(core, onGo = { chat, candidate ->
                page = null
                jump = chat to candidate
                if (session?.id != chat) switchTo(chat)
            }, onClose = { page = null })
            Page.Welcome -> WelcomePage(onGo = { go ->
                page = when (go) {
                    SettingsGo.PRESETS -> Page.Presets
                    SettingsGo.NEW_CHARACTER -> Page.Character(null)
                    else -> Page.Data
                }
            }, onClose = { page = null })
            Page.Presets -> ModelPanel(core, null, null, onChoice = {}, onPresets = { presets = it }, onDismiss = { page = null })
            Page.WorldBooks -> WorldBookLibraryPage(core, onClose = { page = null })
            Page.Data -> DataPage(core, onChanged = {
                scope.launch {
                    presets = runCatching { ModelSettings.presets(core) }.getOrDefault(emptyList())
                    if (session == null) reload()
                }
            }, onClose = { page = null })
            is Page.SessionBooks -> SessionWorldBooksPage(core, pg.chatId, onClose = { page = Page.Session(pg.chatId) })
            is Page.Memory -> MemoryPage(core, pg.chatId, onClose = { page = Page.Session(pg.chatId) })
            is Page.Search -> {
                val p = playing
                if (p == null || p.chatId != pg.chatId) LaunchedEffect(pg) { page = null }
                else SearchPage(core, pg.chatId, p.cards.value, onGo = { card, version ->
                    page = null
                    scene?.goTo(card)
                    if (version != p.cards.value.getOrNull(card)?.version) p.swipe(card, version)
                }, onClose = { page = Page.Session(pg.chatId) })
            }
            is Page.Files -> AttachmentsPage(core, pg.title, pg.files, onClose = { page = null })
            is Page.Character -> CharacterPage(core, pg.id, onClose = { page = null },
                onSaved = { id ->
                    if (session == null) scope.launch {
                        reload { t -> t.rows.indexOfFirst { it.characterId == id }.takeIf { it >= 0 }?.let { renderer.table.slideTo(TableScene.Slot(0, it)) } }
                    }
                },
                onDeleted = { page = null; if (session == null) scope.launch { reload() } })
            is Page.Personas -> PersonaPage(core, pg.purpose, onClose = { page = null }, onOpen = { id -> page = null; switchTo(id) })
            is Page.Session -> SessionPage(core, pg.chatId, onGo = { go ->
                when (go) {
                    SessionGo.Settings -> page = Page.Settings
                    is SessionGo.Personas -> page = Page.Personas(go.purpose)
                    is SessionGo.Open -> { page = null; switchTo(go.chatId) }
                    SessionGo.Deleted -> { page = null; if (session?.id == pg.chatId) collect() else scope.launch { reload() } }
                    SessionGo.WorldBooks -> page = Page.SessionBooks(pg.chatId)
                    SessionGo.Memory -> page = Page.Memory(pg.chatId)
                    SessionGo.Workspace -> page = Page.Workspace(pg.chatId)
                    SessionGo.Context -> page = Page.SessionContext(pg.chatId)
                    SessionGo.Append -> page = Page.Append(pg.chatId)
                    SessionGo.ExportSome -> page = Page.ExportSome(pg.chatId)
                    SessionGo.Usage -> page = Page.Usage(pg.chatId)
                    SessionGo.Search -> page = Page.Search(pg.chatId)
                    SessionGo.Cleaned -> playing?.takeIf { it.chatId == pg.chatId }?.let { p -> change { p.refresh() } }
                }
            }, onClose = { page = null; if (session == null) scope.launch { reload() } }, playing = playing?.chatId == pg.chatId)
            is Page.Error -> ErrorPage(pg.text, onModel = if (inSession) ({ panel = true }) else null, onClose = { page = null })
            is Page.Edit -> FullEditor("编辑第 ${pg.number} 张", pg.text, onDone = { text ->
                page = null
                val p = playing
                if (p != null && text != pg.text) change { p.edit(pg.index, text) }
            }, onClose = { page = null },
                sendLabel = if (pg.sendable) "保存并发送" else null,
                sendConfirm = if (pg.after > 0) "保存，删掉后面 ${pg.after} 张牌，再要回复？" else null,
                onSend = { text ->
                    page = null
                    val p = playing
                    if (p != null) {
                        if (presets.none { it.id == choice?.presetId } && !hasDefault) { panel = true; notice = "先选一个模型" }
                        else change { p.editAndSend(pg.index, text) }
                    }
                })
        }
        // A tool call waiting on the player (X14) comes up over everything, until answered or put away.
        val asking = session?.id
        if (asking != null) {
            val waiting by remember(asking) { core.observePendingApprovals(asking) }.collectAsState(emptyList())
            var later by remember(asking) { mutableStateOf<String?>(null) }
            waiting.firstOrNull()?.takeIf { it.id != later }?.let { r -> ToolRequestPage(core, r, onLater = { later = r.id }) }
        }
        notice?.let { n -> Notice(n) { notice = null; page = Page.Error(n) } } ?: info?.let { Notice(it) }
        val devBusy by DevTools.busy.collectAsState()
        devBusy?.let { Notice("$it…") }
        if (!inSession) {
            val t = floor
            if (t != null && t.rows.isEmpty() && !overlay) {
                BasicText(
                    "牌桌上还没有角色\n点这里开张",
                    style = TextStyle(fontFamily = FontFamily.Serif, fontSize = 14.sp, color = Color(0xCCE9E1CF), letterSpacing = 4.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center),
                    modifier = Modifier.align(Alignment.Center).clickable { page = Page.Welcome }.padding(20.dp),
                )
            }
        }
    }
}

/** A small dark chip at the thumb, in the model chip's style: what opens a ledger page from the stage. */
@Composable
private fun StageChip(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    BasicText(
        label,
        style = TextStyle(fontFamily = FontFamily.Serif, fontSize = 13.sp, color = Color(0xFFE9E1CF), letterSpacing = 2.sp),
        modifier = modifier
            .background(Color(0xCC15120F), RoundedCornerShape(20.dp))
            .border(1.dp, Color(0x55C9A354), RoundedCornerShape(20.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 11.dp),
    )
}
