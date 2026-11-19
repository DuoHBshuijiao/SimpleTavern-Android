package com.simpletavern.app.stage.pages

import android.content.Context
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.simpletavern.app.dev.DevTools
import com.simpletavern.app.stage.ledger.Ledger
import com.simpletavern.app.stage.ledger.LedgerButton
import com.simpletavern.app.stage.ledger.LedgerButtons
import com.simpletavern.app.stage.ledger.LedgerConfirm
import com.simpletavern.app.stage.ledger.LedgerField
import com.simpletavern.app.stage.ledger.LedgerNote
import com.simpletavern.app.stage.ledger.LedgerPage
import com.simpletavern.app.stage.ledger.LedgerRow
import com.simpletavern.app.stage.ledger.LedgerSection
import com.simpletavern.app.stage.scene.CardPrint
import com.simpletavern.app.stage.session.CardStats
import com.simpletavern.core.api.SimpleTavernCore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant

/** The reader's own settings, kept on the phone (not in the backend's settings, which the desktop shares). */
object ReaderPrefs {
    private const val PREFS = "stage"
    private const val KEY_SCALE = "text_scale"
    private const val KEY_STATS = "card_stats"
    /** Body type sizes offered, 1 being the card's own (feature G06). */
    val SCALES = listOf(0.85f to "小", 1f to "标准", 1.15f to "大", 1.3f to "特大")

    /** Puts the stored type size into effect; at start-up. */
    fun load(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        CardPrint.textScale = prefs.getFloat(KEY_SCALE, 1f)
        prefs.getString(KEY_STATS, null)?.let { saved ->
            val on = saved.split(',').toSet()
            CardStats.show = CardStats.Show("reasoning" in on, "answer" in on, "total" in on, "cached" in on, "speed" in on, "chars" in on)
        }
    }

    fun setStats(context: Context, show: CardStats.Show) {
        CardStats.show = show
        val on = listOfNotNull("reasoning".takeIf { show.reasoning }, "answer".takeIf { show.answer }, "total".takeIf { show.total },
            "cached".takeIf { show.cached }, "speed".takeIf { show.speed }, "chars".takeIf { show.inChars })
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_STATS, on.joinToString(",")).apply()
    }

    fun setScale(context: Context, scale: Float) {
        CardPrint.textScale = scale
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putFloat(KEY_SCALE, scale).apply()
    }
}

/** Where the settings page sends the player. */
enum class SettingsGo { PERSONAS, NEW_CHARACTER, TEST_BENCH, PRESETS, WORLD_BOOKS, DATA, SEARCH, HTTP_LOG, INJECTIONS, USAGE, CLEAN_FILES, QUICK_MESSAGES, IMPORT_CARD }

/**
 * The settings page (feature G14): from the 「设置」 chip on the floor, or this session's page: model presets,
 * Personas, world books, the type size, a new character, and importing and backing up.
 */
@Composable
fun SettingsPage(onGo: (SettingsGo) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    var scale by remember { mutableFloatStateOf(CardPrint.textScale) }
    var stats by remember { mutableStateOf(CardStats.show) }
    fun notificationsOn() = context.getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled()
    var notifying by remember { mutableStateOf(notificationsOn()) }
    val notificationSettings = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) {
        notifying = notificationsOn()
    }
    fun openNotificationSettings() = notificationSettings.launch(android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName))
    val askNotifications = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) {
        notifying = notificationsOn()
        // The system stops asking after a refusal or two; its own page still works.
        if (!notifying) openNotificationSettings()
    }
    LedgerPage("设置", null, onClose) {
        LedgerSection("搜索")
        LedgerRow("搜索全部会话…", "点结果直接打开那一局、翻到那张牌") { onGo(SettingsGo.SEARCH) }

        LedgerSection("模型")
        LedgerRow("模型预设…", "新建（可从供应商目录选）、编辑、复制、测试、删除；Vertex 服务账号") { onGo(SettingsGo.PRESETS) }
        LedgerNote("每一局用哪个模型，在会话里右下角的模型按钮选。")

        LedgerSection("身份")
        LedgerRow("管理身份…", "新建、编辑、头像、默认身份") { onGo(SettingsGo.PERSONAS) }

        LedgerSection("世界书")
        LedgerRow("世界书…", "书库、导入、看条目") { onGo(SettingsGo.WORLD_BOOKS) }

        LedgerSection("提示词注入")
        LedgerRow("提示词注入…", "固定放进请求的提示词片段；在角色卡上选用") { onGo(SettingsGo.INJECTIONS) }

        LedgerSection("快捷消息")
        LedgerRow("快捷消息…", "常用的一段话；写消息时点「快捷…」放进去") { onGo(SettingsGo.QUICK_MESSAGES) }

        LedgerSection("牌面字号")
        LedgerButtons {
            for ((s, label) in ReaderPrefs.SCALES) {
                LedgerButton(if (s == scale) "【$label】" else label) { scale = s; ReaderPrefs.setScale(context, s) }
            }
        }
        LedgerNote("牌上的正文、全屏阅读和输入牌都跟着变。")

        LedgerSection("牌下小字")
        fun stat(label: String, detail: String?, on: Boolean, next: CardStats.Show) =
            Triple(if (on) "开 · $label" else "关 · $label", detail, on) to next
        listOf(
            stat("思考", null, stats.reasoning, stats.copy(reasoning = !stats.reasoning)),
            stat("正文", null, stats.answer, stats.copy(answer = !stats.answer)),
            stat("整体", "这次请求一共用了多少 token", stats.total, stats.copy(total = !stats.total)),
            stat("已缓存", "写在整体后面的括号里", stats.cached, stats.copy(cached = !stats.cached)),
            stat("速度", "每秒多少 token 或字", stats.speed, stats.copy(speed = !stats.speed)),
        ).forEach { (row, next) ->
            LedgerRow(row.first, row.second, picked = row.third) { stats = next; ReaderPrefs.setStats(context, next) }
        }
        LedgerButtons {
            for ((chars, label) in listOf(false to "按 token 算", true to "按字算")) {
                LedgerButton(if (stats.inChars == chars) "【$label】" else label) {
                    stats = stats.copy(inChars = chars); ReaderPrefs.setStats(context, stats)
                }
            }
        }
        LedgerNote("只影响显示。供应商没报 token 时，思考和正文按字算。")

        LedgerSection("角色")
        LedgerRow("新建角色…", "写好后出现在牌桌最后一行") { onGo(SettingsGo.NEW_CHARACTER) }
        LedgerRow("导入角色卡…", "SillyTavern 的 PNG 或 JSON") { onGo(SettingsGo.IMPORT_CARD) }
        LedgerNote("编辑已有角色：在牌桌上长按它的角色牌组（每行最左边那副）。")

        LedgerSection("数据")
        LedgerRow("导入与备份…", "从桌面或 RikkaHub 导入；备份、恢复") { onGo(SettingsGo.DATA) }
        LedgerRow("清理附件…", "删掉没人用的文件，腾出空间") { onGo(SettingsGo.CLEAN_FILES) }
        LedgerNote("把一个文件（这里导出的 Markdown、TXT、JSON、JSONL 或请求 JSON）导成一局：在牌桌上长按角色牌组，选「导入一局…」。")

        LedgerSection("通知")
        LedgerRow(if (notifying) "后台通知开着" else "后台通知关着",
            if (notifying) "切到后台时，回复进度在通知栏" else "切到后台时看不到回复进度，点一下打开") {
            val needsAsking = android.os.Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
            if (needsAsking) askNotifications.launch(android.Manifest.permission.POST_NOTIFICATIONS) else openNotificationSettings()
        }

        LedgerSection("诊断")
        LedgerRow("用量…", "用了多少 token，花了多少钱") { onGo(SettingsGo.USAGE) }
        LedgerRow("HTTP 日志…", "最近的模型请求和返回，key 已遮住") { onGo(SettingsGo.HTTP_LOG) }

        if (DevTools.enabled) {
            LedgerSection("测试")
            LedgerRow("测试台…", "存档读档、测试数据、假模型（只在测试包里有）") { onGo(SettingsGo.TEST_BENCH) }
        }
    }
}

/** What the session page sends back to the stage. */
sealed interface SessionGo {
    data object Settings : SessionGo
    data class Personas(val purpose: PersonaFor.Session) : SessionGo
    /** Open session [chatId] (a branch just made). */
    data class Open(val chatId: String) : SessionGo
    /** The session was deleted. */
    data object Deleted : SessionGo
    data object WorldBooks : SessionGo
    data object Memory : SessionGo
    data object Workspace : SessionGo
    data object Context : SessionGo
    data object Append : SessionGo
    data object ExportSome : SessionGo
    data object Usage : SessionGo
    /** Only from the session being played, whose cards a hit goes to. */
    data object Search : SessionGo
    /** Its messages changed in place (cleaned): the session being played reads them again. */
    data object Cleaned : SessionGo
}

/**
 * One session's page (from the 「本局」 chip, or a long press on its deck): its name (S04), who the player is
 * (P05), a full copy as a new session (S22), deleting it (S05).
 */
@Composable
fun SessionPage(core: SimpleTavernCore, chatId: String, onGo: (SessionGo) -> Unit, onClose: () -> Unit, playing: Boolean = false) {
    val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf("") }
    var savedTitle by remember { mutableStateOf("") }
    var characterId by remember { mutableStateOf("") }
    var persona by remember { mutableStateOf<String?>(null) }
    var scenario by remember { mutableStateOf<String?>(null) }
    var workspace by remember { mutableStateOf<String?>(null) }
    var messages by remember { mutableStateOf(0L) }
    var line by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var branched by remember { mutableStateOf<String?>(null) }
    var cleanReasoning by remember { mutableStateOf(true) }
    var cleanTools by remember { mutableStateOf(false) }
    var cleaning by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    var exporting by remember { mutableStateOf<SessionFormat?>(null) }
    var withReasoning by remember { mutableStateOf(false) }
    LaunchedEffect(chatId) {
        runCatching {
            withContext(Dispatchers.IO) {
                val chat = core.getChat(chatId)
                val who = (chat.userPersonaId ?: core.getSettings().selectedPersonaId)?.let { id -> runCatching { core.getPersona(id).name }.getOrNull() }
                listOf(chat.title, chat.characterId, who, core.messageCount(chatId))
            }
        }.onSuccess { (t, c, who, n) -> title = t as String; savedTitle = title; characterId = c as String; persona = who as String?; messages = n as Long }
            .onFailure { e -> line = (e.message ?: "读不出这一局") to true }
        runCatching {
            withContext(Dispatchers.IO) {
                val chat = core.getChat(chatId)
                chat.overrides.scenarioId?.let { runCatching { core.getScenario(it).name }.getOrNull() } to
                    chat.sandboxId?.let { id -> core.listSandboxes().firstOrNull { it.id == id }?.name ?: "工作区" }
            }
        }.onSuccess { (s, w) -> scenario = s; workspace = w }
    }
    fun work(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            runCatching { block() }.onFailure { e -> line = (e.message ?: e.javaClass.simpleName) to true }
            busy = false
        }
    }
    fun saveTitle() {
        if (title.isBlank()) { line = "名字不能空着。" to true; return }
        work {
            withContext(Dispatchers.IO) { core.getChat(chatId).let { core.saveChat(it.copy(title = title.trim(), updatedAt = Instant.now().toString())) } }
            savedTitle = title; line = "改好了" to false
        }
    }
    val writeFile = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val format = exporting
        exporting = null
        if (uri != null && format != null) work {
            val text = withContext(Dispatchers.IO) { exportText(core, chatId, format, withReasoning) }
                ?: throw com.simpletavern.core.model.StError.NotFound("这次打开应用以来，这一局还没发过请求。先发一句，再导出。")
            withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray(Charsets.UTF_8)) } }
            line = "导出好了（${format.label}）。" to false
        }
    }
    LedgerPage("这一局", "$messages 条消息", onClose, dirty = title != savedTitle, onSave = { saveTitle() }) {
        line?.let { (text, bad) -> BasicText(text, style = if (bad) Ledger.error else Ledger.note, modifier = Modifier.padding(top = 6.dp)) }
        LedgerField("名称", title, { title = it }, singleLine = true)
        if (title != savedTitle) LedgerButtons { LedgerButton("保存名称", enabled = !busy) { saveTitle() } }

        LedgerSection("身份")
        LedgerRow(persona ?: "未指定", "点一下换身份") { onGo(SessionGo.Personas(PersonaFor.Session(chatId, characterId, savedTitle, messages > 0))) }

        LedgerSection("资料")
        LedgerRow("世界书…", "这一局正在用的书，卸下或加挂") { onGo(SessionGo.WorldBooks) }
        LedgerRow("记忆…", scenario?.let { "情景「$it」 · 换情景、改记忆、手动总结" } ?: "没挂情景 · 挂一个情景、改记忆、手动总结") { onGo(SessionGo.Memory) }
        LedgerRow("工作区…", workspace?.let { "「$it」 · 角色的文件和命令工具在这里用" } ?: "没挂 · 角色开了工作区工具时挂一个") { onGo(SessionGo.Workspace) }
        LedgerRow("系统提示和上下文…", "这一局自己的提示；上下文总长、从哪张牌算起") { onGo(SessionGo.Context) }
        if (playing) LedgerRow("追加一条消息…", "放到牌堆最后，不要回复") { onGo(SessionGo.Append) }
        LedgerRow("用量…", "这一局用了多少 token，花了多少钱") { onGo(SessionGo.Usage) }
        if (playing) LedgerRow("搜索这一局…", "找到的消息点一下就翻到那张牌") { onGo(SessionGo.Search) }

        LedgerSection("清理")
        LedgerNote("从这一局每条消息的每个版本里删掉思考内容、工具调用和工具结果，之后的请求就不再带上它们，省 token。删了找不回来；想留底先「创建分支」。")
        LedgerRow(if (cleanReasoning) "【删思考内容】" else "删思考内容", "点一下切换") { cleanReasoning = !cleanReasoning }
        LedgerRow(if (cleanTools) "【删工具调用和结果】" else "删工具调用和结果", "点一下切换") { cleanTools = !cleanTools }
        if (cleaning) LedgerConfirm("清理「$savedTitle」：" + listOfNotNull("思考内容".takeIf { cleanReasoning }, "工具调用和结果".takeIf { cleanTools }).joinToString("、") + "。删了就找不回来。",
            yes = "清理", onYes = {
                cleaning = false
                work {
                    val r = withContext(Dispatchers.IO) { core.cleanChat(chatId, cleanReasoning, cleanTools) }
                    line = (if (r.versionsCleared + r.messagesRemoved == 0) "没有可清理的。" else "清理了 ${r.versionsCleared} 个版本" + if (r.messagesRemoved > 0) "，删掉 ${r.messagesRemoved} 条工具消息。" else "。") to false
                    onGo(SessionGo.Cleaned)
                }
            }, onNo = { cleaning = false })
        else LedgerButtons { LedgerButton("清理这一局…", danger = true, enabled = !busy && (cleanReasoning || cleanTools)) { cleaning = true } }

        LedgerSection("导出")
        LedgerNote("只导出每条消息正在显示的那个版本。请求 JSON 是这一局最近一次发给模型的请求体（key 已遮住），只有这次打开应用以来发过请求才有。")
        LedgerRow(if (withReasoning) "【Markdown 带思考内容】" else "Markdown 不带思考内容", "点一下切换") { withReasoning = !withReasoning }
        LedgerButtons {
            for (f in SessionFormat.entries) LedgerButton(f.label, enabled = !busy) {
                exporting = f
                writeFile.launch("${savedTitle.ifBlank { "会话" }.replace(Regex("[\\\\/:*?\"<>|]"), "_")}${if (f == SessionFormat.REQUEST) "-请求" else ""}.${f.ext}")
            }
        }
        LedgerRow("挑几条导出…", "只导出选中的消息") { onGo(SessionGo.ExportSome) }

        LedgerSection("分支")
        LedgerNote("把这一局整个复制一份，带全部历史、记忆和设置；原来的一局不变。只想从某条消息分出去，长按那张牌选「从这里分叉」。")
        branched?.let { id ->
            LedgerNote("复制好了。")
            LedgerButtons { LedgerButton("去新的一局") { onGo(SessionGo.Open(id)) } }
        } ?: LedgerButtons {
            LedgerButton("创建分支", enabled = !busy) { work { branched = withContext(Dispatchers.IO) { core.branchChat(chatId).id } } }
        }

        LedgerSection("删除")
        if (deleting) LedgerConfirm("删除「$savedTitle」和它的 $messages 条消息。删了就找不回来。", yes = "删除这一局",
            onYes = { deleting = false; work { withContext(Dispatchers.IO) { core.deleteChat(chatId) }; onGo(SessionGo.Deleted) } },
            onNo = { deleting = false })
        else LedgerButtons { LedgerButton("删除这一局…", danger = true, enabled = !busy) { deleting = true } }

        LedgerSection("其他")
        LedgerRow("设置…") { onGo(SessionGo.Settings) }
    }
}

/** Session [chatId] in [format]: its messages, or (for the request) the latest one it sent; null when there is none. */
/** Session [chatId]'s messages as they are written out. */
suspend fun sessionMessages(core: SimpleTavernCore, chatId: String): List<FileMessage> {
    val chat = core.getChat(chatId)
    val nodes = buildList {
        var offset = 0
        while (true) { val page = core.pageMessages(chatId, 500, offset); addAll(page); if (page.size < 500) break; offset += 500 }
    }
    val character = runCatching { core.getCharacter(chat.characterId).name }.getOrDefault("角色")
    val player = (chat.userPersonaId ?: core.getSettings().selectedPersonaId)?.let { id -> runCatching { core.getPersona(id).name }.getOrNull() } ?: "用户"
    return SessionExport.messages(nodes, character, player)
}

suspend fun exportText(core: SimpleTavernCore, chatId: String, format: SessionFormat, withReasoning: Boolean): String? {
    if (format == SessionFormat.REQUEST) return SessionExport.lastRequest(core, chatId)
    val chat = core.getChat(chatId)
    val character = runCatching { core.getCharacter(chat.characterId).name }.getOrDefault("角色")
    val messages = sessionMessages(core, chatId)
    return when (format) {
        SessionFormat.MARKDOWN -> SessionExport.markdown(chat.title, messages, withReasoning)
        SessionFormat.TXT -> SessionExport.txt(chat.title, messages)
        SessionFormat.JSON -> SessionExport.json(chat.title, character, messages)
        SessionFormat.JSONL -> SessionExport.jsonl(messages)
        SessionFormat.REQUEST -> null
    }
}

/**
 * The first open (feature G15): nothing on the table yet. Where the player's things come from (an import or a
 * backup), a model to play on, or a first character of their own.
 */
@Composable
fun WelcomePage(onGo: (SettingsGo) -> Unit, onClose: () -> Unit) {
    LedgerPage("开张", "牌桌上还没有角色", onClose) {
        LedgerNote("先把角色和会话搬过来，或者自己写一个。要和角色说话，还得有一个模型预设。")
        LedgerSection("已经有数据")
        LedgerRow("导入或恢复…", "桌面端导出的 ZIP、RikkaHub 备份，或这个应用自己的备份") { onGo(SettingsGo.DATA) }
        LedgerSection("从头开始")
        LedgerRow("设一个模型…", "地址、模型和 API Key；可以从供应商目录选") { onGo(SettingsGo.PRESETS) }
        LedgerRow("写一个角色…", "名字和首句就够开一局") { onGo(SettingsGo.NEW_CHARACTER) }
        LedgerNote("以后这些都在牌桌右下角的「设置」里。", Modifier.padding(top = 18.dp))
    }
}

/**
 * The whole of an error (feature G11): the notice at the top shows a few lines for a few seconds; tapped, this
 * page keeps all of it, to read or copy. [onModel] (in a session) opens the model panel, where most errors are
 * put right.
 */
@Composable
fun ErrorPage(text: String, onModel: (() -> Unit)?, onClose: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    LedgerPage("报错详情", null, onClose) {
        SelectionContainer { BasicText(text, style = Ledger.body, modifier = Modifier.padding(vertical = 10.dp)) }
        LedgerButtons {
            LedgerButton(if (copied) "已复制" else "复制") { clipboard.setText(AnnotatedString(text)); copied = true }
            onModel?.let { LedgerButton("打开模型面板") { onClose(); it() } }
        }
        LedgerNote("连不上、key 不对、额度用完这类问题，多半在模型面板里改预设就能解决。")
    }
}
