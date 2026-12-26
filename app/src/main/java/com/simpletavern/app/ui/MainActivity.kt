package com.simpletavern.app.ui

import android.os.Bundle
import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.enableEdgeToEdge
import androidx.activity.BackEventCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.simpletavern.app.StApplication
import com.simpletavern.app.dev.DevTools
import com.simpletavern.app.dev.TestBench
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.stage.pages.*
import com.simpletavern.app.stage.session.*
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ReaderPrefs.load(this)
        val core = (application as StApplication).core
        setContent {
            val dark = when (ReaderPrefs.theme) {
                "light" -> false
                "dark" -> true
                else -> isSystemInDarkTheme()
            }
            CompositionLocalProvider(LocalCore provides core, LocalDark provides dark) { Workspace(core) }
        }
    }
}

private sealed interface Page {
    data object Settings : Page
    data object Bench : Page
    data class Character(val id: String?) : Page
    data class Personas(val purpose: PersonaFor) : Page
    data class Session(val chatId: String) : Page
    data class Group(val initial: String? = null, val source: String? = null, val edit: String? = null,
                     val fromSettings: Boolean = false) : Page
    data class Rounds(val chatId: String, val single: Boolean, val watching: String?) : Page
    data class Error(val text: String) : Page
    data class MessageDetails(val chatId: String, val node: String, val candidate: String) : Page
    data class Edit(val key: String, val number: Int, val text: String, val sendable: Boolean, val after: Int) : Page
    data object Presets : Page
    data object DefaultConnection : Page
    data object SearchServices : Page
    data class WebAccess(val chatId: String) : Page
    data object WorldBooks : Page
    data object Data : Page
    data class SessionBooks(val chatId: String) : Page
    data class Memory(val chatId: String, val direct: Boolean = false) : Page
    data class Lineage(val chatId: String, val anchor: String? = null) : Page
    data class Compression(val chatId: String, val fromMemory: Memory? = null) : Page
    data class Reading(val number: Int, val text: String) : Page
    data object ComposeDraft : Page
    data class Files(val title: String, val files: List<AttachmentRef>) : Page
    data object GlobalSearch : Page
    data object HttpLog : Page
    data class SessionContext(val chatId: String) : Page
    data class PromptCache(val chatId: String) : Page
    data class Usage(val chatId: String?) : Page
    data object CleanFiles : Page
    data class Append(val chatId: String) : Page
    data class ExportSome(val chatId: String) : Page
    data class QuickMessages(val picking: Boolean) : Page
    data object ImportCard : Page
    data object Injections : Page
    data class Workspace(val chatId: String) : Page
    data class WorkspaceFiles(val chatId: String) : Page
    data class ReuseFiles(val chatId: String) : Page
}

private class Menu(val title: String, val subtitle: String?, val items: List<MenuItem>)
@Composable
internal fun Workspace(core: SimpleTavernCore) {
    val backgrounds: BackgroundModel = viewModel()
    val dark = if (ReaderPrefs.theme == "background") backgrounds.current?.light != true else LocalDark.current
    val window = (LocalContext.current as? ComponentActivity)?.window
    SideEffect {
        if (window != null) WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
    }
    val accounts: AccountSessions = viewModel()
    val rules: ContentRuleSessions = viewModel()
    val states: StatePanels = viewModel()
    val statePanel = states.active
    val graph = states.graph
    val ruleSheet = rules.editor
    val editor = accounts.editor
    val focus = LocalFocusManager.current
    val overlay = editor != null || ruleSheet != null || statePanel != null || graph != null
    LaunchedEffect(editor, ruleSheet, statePanel, graph) { if (overlay) focus.clearFocus() }
    CompositionLocalProvider(LocalDark provides dark) {
        Box(Modifier.fillMaxSize()) {
            Box(if (overlay) Modifier.clearAndSetSemantics { } else Modifier) {
                WorkspaceContent(core, backgrounds, rules, states)
            }
            if (statePanel != null) {
                Box(if (editor != null || ruleSheet != null || graph != null) Modifier.clearAndSetSemantics { } else Modifier) {
                    StatePanel(statePanel, onGraph = { states.openGraph(core, statePanel.chatId, false) }, onRules = {
                        rules.open(core, ContentRegexScope.SESSION, statePanel.chatId, statePanel.title)
                    })
                }
            }
            if (graph != null) GraphPage(graph)
            if (editor != null) ProviderAccountPage(editor)
            if (ruleSheet != null) ContentRulesPage(ruleSheet)
        }
    }
}

@Composable
private fun WorkspaceContent(core: SimpleTavernCore, backgrounds: BackgroundModel, rules: ContentRuleSessions, states: StatePanels) {
    val backgroundEdit = backgrounds.edit
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val focus = LocalFocusManager.current
    val prefs = remember { context.getSharedPreferences("stage", Context.MODE_PRIVATE) }
    var library by remember { mutableStateOf<Library?>(null) }
    var showGroups by rememberSaveable { mutableStateOf(false) }
    val rounds by remember(core) { core.observeGroupRounds() }.collectAsStateWithLifecycle(initialValue = emptyMap())
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var chatId by rememberSaveable { mutableStateOf<String?>(null) }
    var playing by remember { mutableStateOf<LiveSession?>(null) }
    var refreshing by remember { mutableIntStateOf(0) }
    var failed by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var info by remember { mutableStateOf<String?>(null) }
    val characterEdits: CharacterEdits = viewModel()
    var page by remember {
        mutableStateOf<Page?>(when {
            characterEdits.active -> Page.Character(characterEdits.characterId)
            states.graph?.fromSettings == true -> Page.Session(requireNotNull(states.graph).chatId)
            states.active?.fromSettings == true -> Page.Session(requireNotNull(states.active).chatId)
            else -> null
        })
    }
    var menu by remember { mutableStateOf<Menu?>(null) }
    var panel by remember { mutableStateOf(false) }
    var find by remember { mutableStateOf<FindRequest?>(null) }
    var storyNames by remember { mutableStateOf(emptyMap<String, String>()) }
    var jumpNode by remember { mutableStateOf<String?>(null) }
    var returnChat by remember { mutableStateOf<String?>(null) }
    val backProgress = remember { Animatable(0f) }
    var choice by remember { mutableStateOf<ModelChoice?>(null) }
    var presets by remember { mutableStateOf<List<PresetInfo>>(emptyList()) }
    var localConnection by remember { mutableStateOf<com.simpletavern.core.api.DefaultConnection?>(null) }
    var globalSearch by remember { mutableStateOf<GlobalSearchState?>(null) }
    val drafts = viewModel<Drafts>()
    val questions = viewModel<QuestionDrafts>()
    var later by rememberSaveable(chatId) { mutableStateOf<String?>(null) }
    val approvals by remember(chatId) {
        val current = chatId
        if (current == null) kotlinx.coroutines.flow.flowOf(null)
        else core.observePendingApprovals(current).map { current to it }
    }.collectAsStateWithLifecycle(initialValue = null)
    val pendingRequests = approvals?.takeIf { it.first == chatId }?.second
    LaunchedEffect(chatId, pendingRequests) {
        val id = chatId ?: return@LaunchedEffect
        val actual = pendingRequests ?: return@LaunchedEffect
        questions.retain(id, actual)
        if (actual.none { it.id == later }) later = null
    }
    val question = pendingRequests?.firstOrNull()
    val deferred = question?.takeIf { it.id == later }
    val active = remember(chatId, core) { chatId?.let { drafts.get(it, core) } ?: Draft() }
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, drafts) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) drafts.flushAll()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); drafts.flushAll() }
    }
    var draft by active::text
    var files by active::files
    fun lastChoice(): ModelChoice? = prefs.getString("model_preset", null)?.let {
        ModelChoice(it, prefs.getString("model_name", null), prefs.getString("model_effort", null))
    }
    fun keepChoice(c: ModelChoice) {
        prefs.edit().putString("model_preset", c.presetId).putString("model_name", c.model).putString("model_effort", c.effort).apply()
    }
    fun reload() { refreshing++ }
    fun change(block: suspend () -> Unit) {
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { notice = e.message ?: e.javaClass.simpleName }
        }
    }
    fun switchTo(id: String?, fromSearch: Boolean = false) {
        if (!fromSearch) globalSearch = null
        jumpNode = null
        returnChat = null
        focus.clearFocus()
        find = null
        panel = false
        page = null
        menu = null
        if (id != chatId) { active.saveSoon(); playing = null; choice = null }
        library?.chats?.firstOrNull { it.id == id }?.let { showGroups = it.isGroup }
        chatId = id
        reload()
    }

    fun leaveChat() {
        switchTo(returnChat?.takeIf { origin -> library?.chats?.any { it.id == origin } == true })
    }

    LaunchedEffect(states.revision) {
        if (states.revision != 0) reload()
    }
    LaunchedEffect(rules.revision) {
        if (rules.revision != 0) {
            reload()
            val current = playing
            if (current != null) change { current.refreshRegex() }
        }
    }
    LaunchedEffect(refreshing) {
        failed = false
        try {
            val fresh = Library.read(core)
            val opened = fresh.chats.find { it.id == chatId }
            if (chatId != null && opened == null) { chatId = null; playing = null; panel = false }
            if (opened != null && library?.chats?.none { it.id == chatId } != false) showGroups = opened.isGroup
            else if (fresh.history.isEmpty() && fresh.groups.isNotEmpty() && selectedId == null) showGroups = true
            else if (fresh.groups.isEmpty() && fresh.characters.size < 2) showGroups = false
            val wanted = opened?.characterId ?: selectedId
            selectedId = fresh.characters.find { it.id == wanted }?.id ?: fresh.characters.firstOrNull()?.id
            val ids = fresh.chats.map { it.id }.toSet()
            drafts.prune(ids)
            drafts.releaseSavedExcept(chatId)
            questions.prune(ids)
            library = fresh
            presets = ModelSettings.presets(core)
            localConnection = core.defaultConnection()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { failed = true; notice = e.message ?: "加载失败" }
    }

    LaunchedEffect(chatId) {
        val id = chatId ?: return@LaunchedEffect
        val live = LiveSession(core, id)
        try {
            coroutineScope {
                launch { active.open() }
                live.load()
            }
            val initial = ModelSettings.choiceOf(core, id)
            val last = lastChoice()
            val session = core.getChat(id)
            choice = if (initial.presetId == null && last != null && !session.isGroup && session.sourceNamespace == null &&
                session.overrides.assistant == null && presets.any { it.id == last.presetId } && !core.defaultConnection().configured) {
                ModelSettings.apply(core, id, last)
                last
            } else initial
            playing = live
            if (active.expanded != null && page == null) page = Page.ComposeDraft
            live.notices.collect { notice = it }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { notice = e.message ?: "无法打开会话"; switchTo(null) }
        finally { live.close() }
    }
    LaunchedEffect(selectedId, library, refreshing) {
        val id = selectedId
        storyNames = if (id == null || library?.chats.orEmpty().none { it.characterId == id && it.overrides.scenarioId != null }) emptyMap()
        else try {
            withContext(Dispatchers.IO) { core.listScenarios(id).associate { it.id to it.name } }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { notice = e.message; emptyMap() }
    }
    LaunchedEffect(Unit) { DevTools.changes.drop(1).collect { drafts.clear(); questions.clear(); switchTo(null) } }
    LaunchedEffect(notice) { if (notice != null) { delay(5000); notice = null } }
    LaunchedEffect(info) { if (info != null) { delay(2500); info = null } }
    LaunchedEffect(page, panel, menu) { if (page != null || panel || menu != null) focus.clearFocus() }
    PredictiveBackHandler(enabled = backgroundEdit == null && states.active == null && states.graph == null && chatId != null && find == null && page == null && menu == null && !panel) { events ->
        try {
            events.collect { event ->
                val direction = if (event.swipeEdge == BackEventCompat.EDGE_LEFT) 1f else -1f
                backProgress.snapTo(direction * event.progress)
            }
            leaveChat()
            backProgress.snapTo(0f)
        } catch (cancel: CancellationException) {
            scope.launch { backProgress.animateTo(0f, tween(150)) }
            throw cancel
        }
    }

    fun ready(speakers: List<String>? = null): Boolean {
        val chat = library?.chats?.find { it.id == chatId }
        val canUseDefault = chat?.sourceNamespace == null && choice?.presetId == null && localConnection?.usable == true
        if (chat?.isGroup == true) {
            val ids = speakers ?: chat.memberIds
            if (ids.isEmpty() || ids.any { library?.charactersById?.containsKey(it) != true }) {
                notice = "群聊成员已变化，请先调整成员设置"
                return false
            }
            if (ids.all { id ->
                    val memberPreset = chat.memberSettings[id]?.presetId
                    if (!memberPreset.isNullOrBlank()) presets.any { it.id == memberPreset }
                    else presets.any { it.id == choice?.presetId } || canUseDefault
                }) return true
            if (ids.any { id -> chat.memberSettings[id]?.presetId?.takeIf { it.isNotBlank() }?.let { key -> presets.none { it.id == key } } == true }) {
                notice = "成员使用的预设已移除，请先调整群聊设置"
                return false
            }
        } else if (presets.any { it.id == choice?.presetId } || canUseDefault) return true
        panel = true
        return false
    }
    fun submit(wasBusy: Boolean, observedTask: String?) {
        val p = playing?.takeIf { it.chatId == chatId } ?: return
        if (wasBusy) {
            if (observedTask != null) change { core.stopTask(observedTask) } else p.stop()
            return
        }
        if (p.generating.value || rounds.containsKey(p.chatId)) return
        if (active.copying || (draft.text.isBlank() && files.isEmpty()) || !ready()) return
        val token = java.util.UUID.randomUUID().toString()
        if (active.submit(token) { text, refs, recover ->
                p.sendDraft(text, refs, token, active::flush, recover,
                    onUnknown = { active.deliveryStatus(token) }, onDelivered = { active.delivered(token) })
            }) focus.clearFocus()
    }
    fun create(character: CharacterCard, index: Int, pure: Boolean?) = change {
        val created = withContext(Dispatchers.IO) { core.createChat(character.id, openingMessageIndex = index, pureAiMode = pure) }
        if (created.overrides.presetId == null && created.sourceNamespace == null && !core.defaultConnection().configured)
            lastChoice()?.takeIf { last -> presets.any { it.id == last.presetId } }?.let {
            ModelSettings.apply(core, created.id, it)
        }
        switchTo(created.id)
    }
    fun start(character: CharacterCard, choosePersona: Boolean = false, pure: Boolean? = null) = change {
        fun open(index: Int) {
            if (choosePersona) page = Page.Personas(PersonaFor.NewSession(character.id, index))
            else create(character, index, pure)
        }
        val openings = withContext(Dispatchers.IO) { core.characterOpeningMessages(character.id) }
        val options = openings.mapIndexedNotNull { i, text ->
            if (text.isBlank()) null else i to text.trim().take(64)
        }
        if (options.size < 2) open(options.firstOrNull()?.first ?: 0)
        else menu = Menu(character.name, "选择开场白", options.map { (i, text) ->
            MenuItem(if (i == 0) "首句" else "额外首句 $i", text) { open(i) }
        })
    }
    var importFor by rememberSaveable { mutableStateOf<String?>(null) }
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
            switchTo(id)
        }
    }
    var attachingTo by rememberSaveable { mutableStateOf<String?>(null) }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val id = attachingTo
        attachingTo = null
        if (uri != null && id != null) change {
            val destination = drafts.get(id, core)
            destination.open()
            destination.copying = true
            try {
                val imported = Attachments.import(core, context, id, uri)
                destination.attach(imported)
            }
            finally { destination.copying = false }
        }
    }
    fun characterMenu(character: CharacterCard) {
        menu = Menu(character.name, null, listOf(
            MenuItem("新建会话") { start(character) },
            MenuItem("使用其他身份新建会话") { start(character, choosePersona = true) },
            MenuItem("新建纯 AI 会话", "以系统身份推动剧情，不注入用户身份") { start(character, pure = true) },
            MenuItem("新建群聊", enabled = (library?.characters?.size ?: 0) >= 2) { page = Page.Group(initial = character.id) },
            MenuItem("编辑角色") { page = Page.Character(character.id) },
            MenuItem("角色正文正则") { rules.open(core, ContentRegexScope.CHARACTER, character.id, character.name) },
            MenuItem("角色背景") { backgrounds.open(BackgroundTarget.character(character)) },
            MenuItem("导入会话", "Markdown、TXT、JSON、JSONL 或请求 JSON") {
                importFor = character.id
                pickSessionFile.launch(arrayOf("*/*"))
            },
        ))
    }
    fun chatMenu(chat: ChatSession) {
        menu = Menu(chat.title, null, listOfNotNull(
            MenuItem("打开会话") { switchTo(chat.id) },
            if (chat.isGroup) MenuItem("群聊成员与设置") { page = Page.Group(edit = chat.id) }
            else if (chat.overrides.assistant == null) MenuItem("复制为群聊") { page = Page.Group(source = chat.id) } else null,
            MenuItem("会话设置", "名称、身份、记忆、分支与导出") { page = Page.Session(chat.id) },
            MenuItem("删除会话", danger = true, confirm = "确认删除「${chat.title}」及全部消息") {
                change {
                    withContext(Dispatchers.IO) { core.deleteChat(chat.id) }
                    if (chat.isGroup) backgrounds.forget(BackgroundTarget.group(chat))
                    drafts.remove(chat.id)
                    if (chatId == chat.id) switchTo(null) else reload()
                }
            },
        ))
    }
    fun LiveSession.indexOf(key: String): Int = cards.value.indexOfLast { it.key == key }
        .takeIf { it >= 0 } ?: throw IllegalStateException("这条消息已变更，请重新打开")
    fun messageMenu(key: String) {
        val p = playing ?: return
        val i = p.cards.value.indexOfLast { it.key == key }
        val c = p.cards.value.getOrNull(i) ?: return
        val busy = p.generating.value || c.live || c.nodeId == null
        val after = p.after(i)
        val sub = when {
            busy -> "正在写回复，写完才能改"
            c.versions > 1 -> "第 ${c.version + 1} 个版本，共 ${c.versions} 个"
            else -> null
        }
        menu = Menu("第 ${c.number} 条消息", sub, buildList {
            if (c.attachments.isNotEmpty()) add(MenuItem("看附件（${c.attachments.size}）") { page = Page.Files("第 ${c.number} 条消息的附件", c.attachments) })
            if (!c.processOnly) {
                if (c.markdown.isNotBlank()) add(MenuItem("全屏阅读") { page = Page.Reading(c.number, c.markdown) })
                add(MenuItem("编辑", enabled = !busy) { page = Page.Edit(c.key, c.number, c.rawMarkdown, c.suit == Suit.USER, after) })
                val versionId = c.candidateIds.getOrNull(c.version)
                if (c.nodeId != null && versionId != null) add(MenuItem("编辑发言方与思考", enabled = !busy) {
                    page = Page.MessageDetails(p.chatId, c.nodeId, versionId)
                })
                if (c.rawMarkdown != c.markdown) add(MenuItem("复制原文") {
                    clipboard.setText(AnnotatedString(c.rawMarkdown))
                    info = "已复制第 ${c.number} 条消息的原文"
                })
                if (c.markdown.isNotBlank()) add(MenuItem("复制正文") { clipboard.setText(AnnotatedString(c.markdown)); info = "已复制第 ${c.number} 条消息" })
            }
            if (c.suit != Suit.SYSTEM) add(MenuItem(
                if (c.suit == Suit.CHARACTER) "从这里重新生成" else "从这里请求回复",
                if (after > 0) "后面的 $after 条消息会先删掉" else null, enabled = !busy,
                confirm = if (after > 0) "删掉后面 $after 条消息，再生成" else null,
            ) {
                if (ready()) change { if (!p.regenerateFrom(p.indexOf(c.key))) notice = "现在不能重新生成" }
            })
            add(MenuItem("从这里分叉", "保留到此处的消息，分叉不带入情景记忆", enabled = !busy) {
                change { val id = p.fork(p.indexOf(c.key)); switchTo(id) }
            })
            if (c.nodeId != null && !c.live) add(MenuItem("查看此处的分支") {
                page = Page.Lineage(p.chatId, c.nodeId)
            })
            add(MenuItem(if (c.contextStart) "取消上下文起点" else "从这里开始上下文",
                if (c.contextStart) "之前的消息重新发给模型" else "之前的消息留着，不再发给模型", enabled = !busy) {
                change { p.setContextStart(if (c.contextStart) null else p.indexOf(c.key)) }
            })
            if (c.versions > 1) add(MenuItem("删掉这个版本", danger = true, enabled = !busy, confirm = "确认删掉第 ${c.version + 1} 个版本") {
                change { p.deleteVersion(p.indexOf(c.key)) }
            })
            add(MenuItem("删掉这条消息", "只删这一条，后面的不动", danger = true, enabled = !busy && p.cards.value.size > 1, confirm = "确认删掉第 ${c.number} 条消息") {
                change { p.delete(p.indexOf(c.key)) }
            })
        })
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(Ledger.paper)) {
        val wide = maxWidth >= 760.dp && maxHeight >= 460.dp
        val compactChat = !wide && maxWidth >= 560.dp && maxHeight <= 440.dp
        val data = library
        val visibleChatId = chatId
        val inSession = visibleChatId != null
        val session = data?.chats?.find { it.id == visibleChatId }
        val selected = if (session?.isGroup == true) data?.groupOwner(session)
            else data?.charactersById?.get(selectedId)
        val progress = session?.let { rounds[it.id] }
        val pureAi by produceState(session?.overrides?.pureAiMode == true, session) {
            value = session?.let { core.effectivePureAiMode(it) } ?: false
        }
        val p = playing?.takeIf { it.chatId == visibleChatId }
        val pad = if (wide) 16.dp else 8.dp
        fun targetFor(chat: ChatSession?) = when {
            chat == null -> BackgroundTarget.Global
            chat.isGroup -> BackgroundTarget.group(chat)
            else -> data?.charactersById?.get(chat.characterId)?.let { BackgroundTarget.character(it) }
                ?: BackgroundTarget.Global
        }
        val target = remember(inSession, session, data) {
            if (inSession && session == null) null else targetFor(session)
        }
        LaunchedEffect(target?.key, backgrounds.revision) { if (target != null) backgrounds.display(target) }
        val frame = backgrounds.current?.takeIf { target != null && backgrounds.scopeKey == target.key && it.visible }
        if (frame != null) PageWallpaper(frame, fade = true)
        val hidden = backgroundEdit != null || page != null || panel || menu != null || (question != null && deferred == null)
        CompositionLocalProvider(LocalHasBackdrop provides (frame != null)) {
            Row(Modifier.fillMaxSize().safeDrawingPadding().padding(pad)
                .then(if (hidden) Modifier.clearAndSetSemantics { } else Modifier), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (data != null && (wide || !inSession)) {
                    val drafted by core.draftIndicators.collectAsStateWithLifecycle()
                    LibraryPane(data, selected, chatId, storyNames, drafted = drafted, rounds = rounds, showGroups = showGroups,
                        onGroups = { showGroups = it },
                        onCreateGroup = { page = Page.Group(initial = selectedId) },
                        onCharacter = { selectedId = it.id; if (inSession && (session?.characterId != it.id || session.isGroup)) switchTo(null) },
                        onCharacterMenu = ::characterMenu, onOpen = ::switchTo, onChatMenu = ::chatMenu,
                        onNew = { selected?.let { start(it) } },
                        onAdd = {
                            if (selected == null) page = Page.Character(null)
                            else menu = Menu("添加角色", null, listOf(
                                MenuItem("新建角色") { page = Page.Character(null) },
                                MenuItem("导入角色卡", "SillyTavern PNG 或 JSON") { page = Page.ImportCard },
                            ))
                        },
                        onPersona = { page = Page.Personas(PersonaFor.Manage) },
                        onCard = { page = Page.ImportCard }, onImport = { page = Page.Data }, onModel = { page = Page.Presets },
                        onSearch = { globalSearch = GlobalSearchState(); page = Page.GlobalSearch }, onSettings = { page = Page.Settings },
                        modifier = if (wide) Modifier.width(320.dp).fillMaxHeight() else Modifier.fillMaxSize())
                }
                when {
                    session != null && p != null && selected != null && (session.isGroup || session.characterId == selected.id) -> key(session.id) {
                        val cards by p.cards.collectAsStateWithLifecycle()
                        val liveBusy by p.generating.collectAsStateWithLifecycle()
                        val busy = liveBusy || progress != null
                        val older by p.hasOlder.collectAsStateWithLifecycle()
                        val paging by p.loadingOlder.collectAsStateWithLifecycle()
                        LaunchedEffect(p, find, jumpNode) {
                            if (find != null || jumpNode != null) try { p.loadHistory() }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { jumpNode = null; notice = "未能读取更早的消息，可以重试" }
                        }
                        val summaryTask by remember(session.id) {
                            core.observeActiveTasks().map { tasks ->
                                tasks.firstOrNull { it.kind == TaskKind.MEMORY_SUMMARY && it.chatId == session.id }?.let { it.status to (it.resultSummary == "history compression preview") }
                            }.distinctUntilChanged()
                        }.collectAsStateWithLifecycle(initialValue = null)
                        val summary = summaryTask?.first
                        val compressing = summaryTask?.second == true
                        var summarizing by remember { mutableStateOf(false) }
                        LaunchedEffect(summary) {
                            if (summary == null && summarizing) reload()
                            summarizing = summary != null
                        }
                        val preset = presets.find { it.id == choice?.presetId }
                        val model = if (preset != null) choice?.model ?: preset.models.firstOrNull() ?: preset.name
                            else if (choice?.presetId == null && session.sourceNamespace == null && localConnection?.usable == true)
                                choice?.model ?: localConnection!!.model
                            else "选择模型"
                        val persona = if (pureAi) null else data.personas.find { it.id == session.userPersonaId } ?: data.defaultPersona?.takeUnless { session.isGroup }
                        Conversation(session, selected, persona, cards, busy, draft, files, active.copying, model,
                            storyNames[session.overrides.scenarioId], summary, active.recoverable, find, ChatActions(
                                back = ::leaveChat, backLabel = if (returnChat == null) "返回会话列表" else "返回上一会话", settings = { page = Page.Session(session.id) },
                                search = { globalSearch = null; find = FindRequest() },
                                closeSearch = { globalSearch = null; find = null },
                                results = if (globalSearch == null) null else ({ find = null; page = Page.GlobalSearch }),
                                resumeQuestion = { later = null },
                                memory = { page = if (compressing) Page.Compression(session.id, Page.Memory(session.id, true)) else Page.Memory(session.id, direct = true) },
                                editDraft = { draft = it }, expand = { if (active.expanded == null) active.expand(draft); page = Page.ComposeDraft }, recover = active::recover,
                                submit = { submit(busy, progress?.taskId) }, model = { panel = true },
                                webAccess = { page = Page.WebAccess(session.id) }, webEnabled = p.searchChoice != null,
                                groupEdit = { page = Page.Group(edit = session.id) },
                                rounds = { single -> page = Page.Rounds(session.id, single, progress?.taskId) },
                                pause = { task, resume ->
                                    if (rounds[session.id]?.taskId == task) change {
                                        if (resume) core.resumeGroupGeneration(task) else core.pauseGroupGeneration(task)
                                    }
                                },
                                add = {
                                    if (active.copying) info = "请等当前附件添加完成"
                                    else if (files.size >= 20) notice = "每条消息最多添加 20 个附件"
                                    else menu = Menu("添加附件", null, listOf(
                                        MenuItem("从设备选择", enabled = !active.copying) {
                                            attachingTo = session.id
                                            try { pickFile.launch(arrayOf("*/*")) }
                                            catch (_: android.content.ActivityNotFoundException) {
                                                attachingTo = null
                                                notice = "未找到可用的文件管理器"
                                            }
                                        },
                                        MenuItem("从工作区选择") { page = Page.WorkspaceFiles(session.id) },
                                        MenuItem("复用附件", "从已有会话选择") { page = Page.ReuseFiles(session.id) },
                                    ))
                                }, quick = { page = Page.QuickMessages(true) },
                                remove = { files = files - it }, menu = ::messageMenu,
                                version = { key, v -> change { p.swipe(p.indexOf(key), v) } }, retry = { if (ready()) p.retry() },
                                attachments = { page = Page.Files("消息附件", it.attachments) },
                                previewFile = { page = Page.Files("预览附件", listOf(it)) },
                                loadOlder = { change { if (find == null) p.loadOlder() else p.loadHistory() } },
                                retrySave = { active.saveSoon() },
                                retryDelivery = { change { active.retryDelivery() } }
                            ), members = if (session.isGroup) data.charactersById else emptyMap(), pureAi = pureAi,
                            stateStrip = {
                                if (session.overrides.assistant == null) {
                                    StateStrip(core, session.id) { address ->
                                        states.open(core, session.id, session.title, address)
                                    }
                                }
                            },
                            progress = progress, hasOlder = older, loadingOlder = paging, saveFailed = active.saveFailed,
                            deferredTool = deferred?.toolName, compact = compactChat,
                            delivering = active.delivering, uncertain = active.uncertain,
                            compressing = compressing, jumpNodeId = jumpNode, onJumped = { found ->
                                jumpNode = null
                                if (!found) notice = "来源消息已变化，已打开会话"
                            },
                            modifier = Modifier.weight(1f).fillMaxHeight().graphicsLayer {
                                val progress = backProgress.value
                                translationX = size.width * .12f * progress
                                scaleX = 1f - .04f * kotlin.math.abs(progress)
                                scaleY = scaleX
                                alpha = 1f - .2f * kotlin.math.abs(progress)
                            })
                    }
                    failed -> Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                        LedgerButton("重新加载", onClick = ::reload)
                    }
                    inSession || data == null -> Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                        LedgerNote("正在加载…", Modifier.captionSurface())
                    }
                    wide -> Column(Modifier.weight(1f).fillMaxHeight(), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center) {
                        if (showGroups && data.characters.size >= 2) {
                            BasicText("群聊", Modifier.padding(16.dp).captionSurface(), Ledger.title)
                            LedgerButton("新建群聊", selected = true) { page = Page.Group(initial = selectedId) }
                        } else if (selected != null) {
                            Avatar(selected.name, selected.avatarRelativePath, 76)
                            BasicText(selected.name, Modifier.padding(16.dp).captionSurface(), Ledger.title)
                            LedgerButton("新建会话", selected = true) { start(selected) }
                            LedgerButton("编辑角色") { page = Page.Character(selected.id) }
                        } else BasicText("SimpleTavern", style = Ledger.title)
                    }
                }
            }
        }
        menu?.let { m -> OptionMenu(m.title, m.subtitle, m.items, onDismiss = { if (menu === m) menu = null }) }
        if (backgroundEdit != null) BackgroundPage(backgrounds, backgroundEdit)
        else when (val pg = page) {
            null -> {}
            Page.Bench -> TestBench(core, onClose = { page = null })
            Page.Settings -> SettingsPage(onGo = { go ->
                page = when (go) {
                    SettingsGo.PERSONAS -> Page.Personas(PersonaFor.Manage)
                    SettingsGo.NEW_CHARACTER -> Page.Character(null)
                    SettingsGo.TEST_BENCH -> Page.Bench
                    SettingsGo.PRESETS -> Page.Presets
                    SettingsGo.DEFAULT_CONNECTION -> Page.DefaultConnection
                    SettingsGo.BACKGROUND -> Page.Settings.also { backgrounds.open(BackgroundTarget.Global) }
                    SettingsGo.WEB_SEARCH -> Page.SearchServices
                    SettingsGo.CONTENT_REGEX -> Page.Settings.also { rules.open(core, ContentRegexScope.GLOBAL) }
                    SettingsGo.WORLD_BOOKS -> Page.WorldBooks
                    SettingsGo.DATA -> Page.Data
                    SettingsGo.SEARCH -> Page.GlobalSearch.also { globalSearch = GlobalSearchState() }
                    SettingsGo.HTTP_LOG -> Page.HttpLog
                    SettingsGo.INJECTIONS -> Page.Injections
                    SettingsGo.USAGE -> Page.Usage(null)
                    SettingsGo.CLEAN_FILES -> Page.CleanFiles
                    SettingsGo.QUICK_MESSAGES -> Page.QuickMessages(false)
                    SettingsGo.IMPORT_CARD -> Page.ImportCard
                }
            }, onClose = { page = null })
            Page.Injections -> PromptInjectionLibraryPage(core, onClose = { page = Page.Settings })
            is Page.PromptCache -> SessionCachePage(core, pg.chatId) { page = Page.Session(pg.chatId) }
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
                draft = draft.insertQuickMessage(text)
                page = null
            }, onClose = { page = if (pg.picking) null else Page.Settings })
            Page.ImportCard -> CharacterCardImportPage(core, onDone = { id ->
                page = null
                selectedId = id; reload()
            }, onClose = { page = Page.Settings }, onAvatarDone = {
                page = null
                reload()
                info = "头像已更新"
            })
            is Page.Workspace -> WorkspacePage(core, pg.chatId, onClose = { page = Page.Session(pg.chatId) })
            is Page.WorkspaceFiles -> WorkspaceFilesPage(core, pg.chatId, onPick = { f -> active.attach(f); page = null }, onClose = { page = null })
            is Page.ReuseFiles -> ReuseFilesPage(core, pg.chatId, attached = files, onPick = { f -> active.attach(f); page = null }, onClose = { page = null })
            Page.HttpLog -> HttpLogPage(core, onClose = { page = null })
            Page.GlobalSearch -> GlobalSearchPage(core, requireNotNull(globalSearch), onGo = { chat, candidate, query ->
                page = null
                if (session?.id != chat) switchTo(chat, fromSearch = true)
                find = FindRequest(query, candidate)
            }, onClose = { page = null; globalSearch = null })
            Page.SearchServices -> WebSearchSettingsPage(core, null) { page = Page.Settings }
            is Page.WebAccess -> {
                val session = playing?.takeIf { it.chatId == pg.chatId }
                if (session == null) LaunchedEffect(pg) { page = null }
                else WebAccessPage(core, session) { page = null }
            }
            Page.DefaultConnection -> DefaultConnectionPage(core) { page = Page.Settings; reload() }
            Page.Presets -> ModelPanel(core, null, null, onChoice = {}, onPresets = { presets = it }, onDismiss = { page = null; reload() })
            Page.WorldBooks -> WorldBookLibraryPage(core, onClose = { page = Page.Settings; reload() })
            Page.Data -> DataPage(core, onChanged = {
                globalSearch = null
                chatId = null
                playing = null
                reload()
            }, onClose = { page = null; reload() })
            is Page.SessionBooks -> SessionWorldBooksPage(core, pg.chatId, onClose = { page = Page.Session(pg.chatId) })
            is Page.Lineage -> LineagePage(core, pg.chatId, pg.anchor, onOpen = { target, node ->
                switchTo(target)
                returnChat = pg.chatId.takeIf { it != target }
                jumpNode = node
            }, onClose = { page = if (pg.anchor == null) Page.Session(pg.chatId) else null })
            is Page.Compression -> CompressionPage(core, pg.chatId, onClose = {
                page = pg.fromMemory ?: Page.Session(pg.chatId)
            }, onApplied = { updated ->
                if (chatId == updated.id) {
                    page = null
                    change { playing?.takeIf { it.chatId == updated.id }?.refresh(); reload() }
                } else {
                    switchTo(updated.id)
                    returnChat = pg.chatId.takeIf { it != updated.id }
                }
            })
            is Page.Memory -> MemoryPage(core, pg.chatId, onCompress = { page = Page.Compression(pg.chatId, pg) }, onClose = {
                page = if (pg.direct) null else Page.Session(pg.chatId)
                reload()
            })
            is Page.Reading -> ReadingPage(pg.number, pg.text) { page = null }
            Page.ComposeDraft -> FullEditor("编辑草稿", draft.text, restored = active.expanded, onField = active::expand,
                onDone = { active.closeEditor(true); page = null },
                onClose = { active.closeEditor(false); page = null })
            is Page.Files -> AttachmentsPage(core, pg.title, pg.files, onClose = { page = null })
            is Page.Character -> CharacterPage(core, pg.id, onClose = { page = null; reload() },
                onRules = { rules.open(core, ContentRegexScope.CHARACTER, it.id, it.name) },
                onSaved = { id ->
                    selectedId = id; reload()
                },
                onDeleted = { page = null; reload() })
            is Page.Personas -> PersonaPage(core, pg.purpose, onClose = { page = null; reload() }, onOpen = { id -> page = null; switchTo(id) })
            is Page.Group -> GroupEditorPage(core, pg.initial, pg.source, pg.edit, onSaved = { updated ->
                if (pg.edit == null) {
                    switchTo(updated.id)
                    returnChat = pg.source
                } else {
                    page = if (pg.fromSettings) Page.Session(updated.id) else null
                    reload()
                    playing?.takeIf { it.chatId == updated.id }?.let { live -> change {
                        live.refresh()
                        val refreshed = ModelSettings.choiceOf(core, updated.id)
                        if (playing === live) choice = refreshed
                    } }
                }
            }, onClose = {
                page = if (pg.fromSettings) (pg.edit ?: pg.source)?.let { Page.Session(it) } else null
            })
            is Page.Rounds -> if (p != null && session?.id == pg.chatId && session.isGroup) {
                val generating by p.generating.collectAsStateWithLifecycle()
                GroupRoundsPage(session, data.charactersById, pg.single, progress, pg.watching,
                    generating || progress != null, start = { options, one ->
                        if (chatId == pg.chatId && playing === p && !p.generating.value &&
                            rounds[pg.chatId] == null && ready(options.memberIds)) {
                            if (p.startGroupTurn(options, one)) page = null
                            else notice = "现在不能安排发言，请稍后再试"
                        }
                    }, close = { page = null })
            } else LaunchedEffect(pg) { page = null }
            is Page.Session -> SessionPage(core, pg.chatId, onGo = { go ->
                when (go) {
                    SessionGo.Settings -> page = Page.Settings
                    SessionGo.Background -> {
                        val owner = targetFor(data?.chats?.find { it.id == pg.chatId })
                        if (owner == BackgroundTarget.Global) notice = "会话资料已变化，请重新打开。"
                        else backgrounds.open(owner)
                    }
                    SessionGo.Group -> page = Page.Group(edit = pg.chatId, fromSettings = true)
                    SessionGo.Promote -> page = Page.Group(source = pg.chatId, fromSettings = true)
                    SessionGo.ModeChanged -> {
                        reload()
                        playing?.takeIf { it.chatId == pg.chatId }?.let { live -> change { live.refresh() } }
                    }
                    is SessionGo.Personas -> page = Page.Personas(go.purpose)
                    is SessionGo.Open -> { page = null; switchTo(go.chatId) }
                    SessionGo.Deleted -> {
                        data?.chats?.find { it.id == pg.chatId && it.isGroup }?.let { backgrounds.forget(targetFor(it)) }
                        drafts.remove(pg.chatId)
                        page = null
                        if (chatId == pg.chatId) switchTo(null) else reload()
                    }
                    SessionGo.Graph -> states.openGraph(core, pg.chatId, true)
                    SessionGo.StatePanel -> states.open(core, pg.chatId,
                        data?.chats?.find { it.id == pg.chatId }?.title.orEmpty(), fromSettings = true)
                    SessionGo.ContentRegex -> rules.open(core, ContentRegexScope.SESSION, pg.chatId,
                        data?.chats?.find { it.id == pg.chatId }?.title.orEmpty())
                    SessionGo.WorldBooks -> page = Page.SessionBooks(pg.chatId)
                    SessionGo.Lineage -> page = Page.Lineage(pg.chatId)
                    SessionGo.Compression -> page = Page.Compression(pg.chatId)
                    SessionGo.Memory -> page = Page.Memory(pg.chatId)
                    SessionGo.Workspace -> page = Page.Workspace(pg.chatId)
                    SessionGo.PromptCache -> page = Page.PromptCache(pg.chatId)
                    SessionGo.Context -> page = Page.SessionContext(pg.chatId)
                    SessionGo.Append -> page = Page.Append(pg.chatId)
                    SessionGo.ExportSome -> page = Page.ExportSome(pg.chatId)
                    SessionGo.Usage -> page = Page.Usage(pg.chatId)
                    SessionGo.Search -> { page = null; find = FindRequest() }
                    SessionGo.Cleaned -> playing?.takeIf { it.chatId == pg.chatId }?.let { p -> change { p.refresh() } }
                }
            }, onClose = { page = null; reload() }, playing = playing?.chatId == pg.chatId,
                knownGroup = data?.chats?.find { it.id == pg.chatId }?.isGroup)
            is Page.Error -> ErrorPage(pg.text, onModel = if (inSession) ({ panel = true }) else null, onClose = { page = null })
            is Page.MessageDetails -> MessageDetailsPage(core, pg.chatId, pg.node, pg.candidate,
                onSaved = {
                    page = null
                    change { playing?.takeIf { it.chatId == pg.chatId }?.refresh(); reload() }
                }, onClose = { page = null })
            is Page.Edit -> FullEditor("编辑第 ${pg.number} 条消息", pg.text, onDone = { text ->
                val p = playing
                if (p == null || text == pg.text) page = null
                else change { p.edit(p.indexOf(pg.key), text); if (page === pg) page = null }
            }, onClose = { page = null },
                sendLabel = if (pg.sendable) "保存并发送" else null,
                sendConfirm = if (pg.after > 0) "保存，删掉后面 ${pg.after} 条消息，再要回复？" else null,
                onSend = { text ->
                    val p = playing
                    if (p != null && ready()) change {
                        p.editAndSend(p.indexOf(pg.key), text)
                        if (page === pg) page = null
                    }
                })
        }
        if (panel && chatId != null) ModelPanel(core, chatId, choice,
            onChoice = { c ->
                if (choice != c && playing?.searchChoice != null && playing?.chooseSearch(null) == true)
                    notice = "模型已更改，联网搜索已关闭。"
                choice = c
                keepChoice(c)
            },
            onPresets = { presets = it }, onDismiss = { panel = false; reload() })
        // A tool call waiting on the player (X14) comes up over everything, until answered or put away.
        if (session != null && question != null && deferred == null) {
            ToolRequestPage(core, question, onLater = { later = question.id })
        }
        notice?.let { n -> Notice(n) { notice = null; page = Page.Error(n) } } ?: info?.let { Notice(it) }
        val devBusy by DevTools.busy.collectAsState()
        devBusy?.let { Notice("$it…") }
    }
}

@Composable
private fun BoxScope.Notice(text: String, onClick: (() -> Unit)? = null) {
    BasicText(text, Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(12.dp)
        .widthIn(max = 520.dp).background(Ledger.field, RoundedCornerShape(12.dp))
        .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
        .padding(16.dp), style = Ledger.body, maxLines = 4)
}
