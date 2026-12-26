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
import com.simpletavern.app.stage.session.CardStats
import com.simpletavern.app.stage.ledger.Palette
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.ChatRole
import com.simpletavern.core.model.ChatSession
import com.simpletavern.core.model.StError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.simpletavern.app.stage.ledger.MenuItem
import com.simpletavern.app.stage.ledger.OptionMenu

/** The reader's own settings, kept on the phone (not in the backend's settings, which the desktop shares). */
object ReaderPrefs {
    var textScale by mutableFloatStateOf(1f)
    var theme by mutableStateOf("system")
    internal var palette by mutableStateOf(Palette.ROSE)
        private set
    internal fun choosePalette(context: Context, next: Palette) {
        palette = next
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("palette", next.key).apply()
    }
    var typeface by mutableStateOf("sans")
        private set
    var spacing by mutableFloatStateOf(1f)
        private set
    fun setReading(context: Context, face: String = typeface, leading: Float = spacing) {
        typeface = face
        spacing = leading
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("reading_font", face).putFloat("reading_spacing", leading).apply()
    }
    fun setThemeMode(context: Context, mode: String) {
        theme = mode
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("theme", mode).apply()
    }
    private const val PREFS = "stage"
    private const val KEY_SCALE = "text_scale"
    private const val KEY_STATS = "card_stats"
    /** Body type sizes offered, 1 being the card's own (feature G06). */
    val SCALES = listOf(0.85f to "小", 1f to "标准", 1.15f to "大", 1.3f to "特大")

    /** Puts the stored type size into effect; at start-up. */
    fun load(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        theme = prefs.getString("theme", "system") ?: "system"
        val key = prefs.getString("palette", "rose")
        palette = Palette.entries.find { it.key == key } ?: Palette.ROSE
        ReaderPrefs.textScale = prefs.getFloat(KEY_SCALE, 1f)
        typeface = prefs.getString("reading_font", "sans") ?: "sans"
        spacing = prefs.getFloat("reading_spacing", 1f)
        prefs.getString(KEY_STATS, null)?.let { saved ->
            val on = saved.split(',').toSet()
            CardStats.show = CardStats.Show("reasoning" in on, "answer" in on, "total" in on, "cached" in on,
                "speed" in on, "chars" in on, written = "written" in on, fast = "hideFast" !in on)
        }
    }

    fun setStats(context: Context, show: CardStats.Show) {
        CardStats.show = show
        val on = listOfNotNull("reasoning".takeIf { show.reasoning }, "answer".takeIf { show.answer }, "total".takeIf { show.total },
            "cached".takeIf { show.cached }, "speed".takeIf { show.speed }, "chars".takeIf { show.inChars },
            "written".takeIf { show.written }, "hideFast".takeUnless { show.fast })
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_STATS, on.joinToString(",")).apply()
    }

    fun setScale(context: Context, scale: Float) {
        ReaderPrefs.textScale = scale
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putFloat(KEY_SCALE, scale).apply()
    }
}

/** Where the settings page sends the player. */
enum class SettingsGo { PERSONAS, NEW_CHARACTER, TEST_BENCH, PRESETS, DEFAULT_CONNECTION, WEB_SEARCH, WORLD_BOOKS, DATA, SEARCH, HTTP_LOG, INJECTIONS, USAGE, CLEAN_FILES, QUICK_MESSAGES, IMPORT_CARD, BACKGROUND, CONTENT_REGEX }

/**
 * The settings page (feature G14): from the 「设置」 chip on the floor, or this session's page: model presets,
 * Personas, world books, the type size, a new character, and importing and backing up.
 */
@Composable
fun SettingsPage(onGo: (SettingsGo) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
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
        LedgerSection("对话")
        LedgerRow("默认连接", "未选预设时使用的模型和密钥") { onGo(SettingsGo.DEFAULT_CONNECTION) }
        LedgerRow("模型预设", "供应商、连接测试、模型和密钥") { onGo(SettingsGo.PRESETS) }
        LedgerRow("联网搜索", "第三方服务、密钥与剩余额度") { onGo(SettingsGo.WEB_SEARCH) }
        com.simpletavern.app.ui.LocalCore.current?.let { GlobalStreamingRow(it) }
        LedgerRow("管理身份", "头像、描述和默认身份") { onGo(SettingsGo.PERSONAS) }
        LedgerRow("搜索全部会话", "查找消息并跳转到原文") { onGo(SettingsGo.SEARCH) }
        LedgerRow("快捷消息", "管理输入栏中的常用文本") { onGo(SettingsGo.QUICK_MESSAGES) }

        LedgerSection("角色与设定")
        LedgerRow("新建角色") { onGo(SettingsGo.NEW_CHARACTER) }
        LedgerRow("导入角色卡", "支持 SillyTavern PNG 和 JSON") { onGo(SettingsGo.IMPORT_CARD) }
        LedgerRow("全局正文正则", "为本机会话设置替换、移除和提取规则") { onGo(SettingsGo.CONTENT_REGEX) }
        LedgerRow("世界书", "书库、条目试匹配和默认扫描深度") { onGo(SettingsGo.WORLD_BOOKS) }
        LedgerRow("提示词注入", "管理角色可用的提示词片段") { onGo(SettingsGo.INJECTIONS) }

        LedgerSection("数据")
        LedgerRow("导入与备份", "桌面端、RikkaHub 和本机备份") { onGo(SettingsGo.DATA) }
        LedgerRow("清理附件", "查看并移除未引用的文件") { onGo(SettingsGo.CLEAN_FILES) }
        LedgerNote("要单独导入会话，请长按角色，选择「导入会话」。")

        LedgerSection("外观")
        LedgerButtons {
            for ((mode, label) in listOf("system" to "跟随系统", "light" to "浅色", "dark" to "深色", "background" to "跟随背景亮度")) {
                LedgerButton(label, selected = ReaderPrefs.theme == mode) { ReaderPrefs.setThemeMode(context, mode) }
            }
        }
        LedgerRow("页面背景", "图片、不透明度与模糊") { onGo(SettingsGo.BACKGROUND) }
        LedgerSection("主题色")
        LedgerButtons {
            for (scheme in Palette.entries)
                LedgerButton(scheme.label, selected = ReaderPrefs.palette == scheme) { ReaderPrefs.choosePalette(context, scheme) }
        }
        com.simpletavern.app.ui.ReadingControls()
        com.simpletavern.app.ui.Markdown("*夜色落在窗沿。*\n「这就是今夜的第一封信。」")

        LedgerSection("消息统计")
        fun stat(label: String, detail: String?, on: Boolean, next: CardStats.Show) =
            Triple(if (on) "开 · $label" else "关 · $label", detail, on) to next
        listOf(
            stat("思考", null, stats.reasoning, stats.copy(reasoning = !stats.reasoning)),
            stat("正文", null, stats.answer, stats.copy(answer = !stats.answer)),
            stat("整体", "这次请求一共用了多少 token", stats.total, stats.copy(total = !stats.total)),
            stat("缓存读取", "复用的输入 token", stats.cached, stats.copy(cached = !stats.cached)),
            stat("缓存写入", "为后续请求存入缓存的 token", stats.written, stats.copy(written = !stats.written)),
            stat("Fast 结果", "显示优先档位是否生效", stats.fast, stats.copy(fast = !stats.fast)),
            stat("速度", "每秒多少 token 或字", stats.speed, stats.copy(speed = !stats.speed)),
        ).forEach { (row, next) ->
            LedgerRow(row.first, row.second, picked = row.third) { stats = next; ReaderPrefs.setStats(context, next) }
        }
        LedgerButtons {
            for ((chars, label) in listOf(false to "按 token 算", true to "按字算")) {
                LedgerButton(label, selected = stats.inChars == chars) {
                    stats = stats.copy(inChars = chars); ReaderPrefs.setStats(context, stats)
                }
            }
        }
        LedgerNote("仅调整显示。供应商没报 token 时，思考和正文按字算。点击消息下的统计可查看原始数量和实际档位。")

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
    data object Background : SessionGo
    data object Group : SessionGo
    data object Promote : SessionGo
    data object ModeChanged : SessionGo
    data class Personas(val purpose: PersonaFor.Session) : SessionGo
    /** Open session [chatId] (a branch just made). */
    data class Open(val chatId: String) : SessionGo
    /** The session was deleted. */
    data object Deleted : SessionGo
    data object StatePanel : SessionGo
    data object Graph : SessionGo
    data object ContentRegex : SessionGo
    data object WorldBooks : SessionGo
    data object Memory : SessionGo
    data object Lineage : SessionGo
    data object Compression : SessionGo
    data object Workspace : SessionGo
    data object PromptCache : SessionGo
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
 * One session's page (from the 「会话」 chip, or a long press on its deck): its name (S04), who the player is
 * (P05), a full copy as a new session (S22), deleting it (S05).
 */
@Composable
fun SessionPage(core: SimpleTavernCore, chatId: String, onGo: (SessionGo) -> Unit, onClose: () -> Unit,
                playing: Boolean = false, knownGroup: Boolean? = null) {
    val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf("") }
    var savedTitle by remember { mutableStateOf("") }
    var session by remember(chatId) { mutableStateOf<com.simpletavern.core.model.ChatSession?>(null) }
    var pure by remember(chatId) { mutableStateOf(false) }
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
                val who = (chat.userPersonaId ?: core.getSettings().selectedPersonaId?.takeUnless { chat.isGroup })?.let { id -> runCatching { core.getPersona(id).name }.getOrNull() }
                Triple(chat, who, core.messageCount(chatId) to core.effectivePureAiMode(chat))
            }
        }.onSuccess { (chat, who, summary) ->
            session = chat; title = chat.title; savedTitle = title; characterId = chat.characterId
            persona = who; messages = summary.first; pure = summary.second
        }
            .onFailure { e -> line = (e.message ?: "读不出当前会话") to true }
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
    var leaving by remember(chatId) { mutableStateOf<SessionGo?>(null) }
    fun navigate(destination: SessionGo) {
        if (busy) return
        if (title != savedTitle) leaving = destination else onGo(destination)
    }
    fun saveTitle(destination: SessionGo? = null) {
        if (title.isBlank()) { line = "请填写会话名称" to true; return }
        val change = title
        val original = savedTitle
        work {
            val updated = withContext(Dispatchers.IO) { core.renameChat(chatId, original, change) }
            session = updated
            savedTitle = updated.title
            line = "已保存名称" to false
            if (title == change) {
                title = updated.title
                if (destination != null) onGo(destination)
            }
        }
    }
    val writeFile = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val format = exporting
        exporting = null
        if (uri != null && format != null) work {
            val text = withContext(Dispatchers.IO) { exportText(core, chatId, format, withReasoning) }
                ?: throw com.simpletavern.core.model.StError.NotFound("这次打开应用以来，当前会话还没发过请求。先发一句，再导出。")
            withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray(Charsets.UTF_8)) } }
            line = "导出好了（${format.label}）。" to false
        }
    }
    LedgerPage("会话设置", "$messages 条消息", onClose, dirty = title != savedTitle, onSave = { saveTitle() }) {
        line?.let { (text, bad) -> BasicText(text, style = if (bad) Ledger.error else Ledger.note, modifier = Modifier.padding(top = 6.dp)) }
        LedgerField("名称", title, { title = it }, singleLine = true)
        if (title != savedTitle) LedgerButtons { LedgerButton("保存名称", enabled = !busy) { saveTitle() } }

        val current = session
        if (current?.isGroup == true) {
            LedgerSection("群聊")
            val mode = if (pure) "纯 AI 模式" else persona ?: "未指定身份"
            LedgerRow("群聊成员与设置", "${current.memberIds.size} 位成员 · $mode") { navigate(SessionGo.Group) }
        } else if (current != null) {
            LedgerSection("身份")
            if (!pure) LedgerRow(persona ?: "未指定", "点一下换身份") {
                navigate(SessionGo.Personas(PersonaFor.Session(chatId, characterId, savedTitle, messages > 0)))
            }
            if (current.overrides.assistant == null) {
                LedgerRow("纯 AI 模式", if (pure) "已开启 · 新输入以系统身份发送，不注入用户身份" else
                    "已关闭 · 点按开启后以系统身份推动剧情", picked = pure) {
                    work {
                        val updated = core.setPureAiMode(current, !pure)
                        session = updated
                        pure = core.effectivePureAiMode(updated)
                        onGo(SessionGo.ModeChanged)
                    }
                }
            }
        }

        LedgerSection("资料")
        // Background scope is already known to the library. It does not depend on message counts or persona lookup.
        (current?.isGroup ?: knownGroup)?.let { group ->
            LedgerRow(if (group) "群聊背景" else "角色背景",
                if (group) "仅用于本群聊" else "用于该角色的所有单聊") { navigate(SessionGo.Background) }
        }
        if (current != null && current.overrides.assistant == null) {
            LedgerRow("会话状态", "状态表、更新方式与工作日志") { navigate(SessionGo.StatePanel) }
            GraphEntry(core, chatId) { navigate(SessionGo.Graph) }
        }
        LedgerRow("正文正则…", "会话规则、启用顺序与试运行") { navigate(SessionGo.ContentRegex) }
        LedgerRow("世界书…", "当前会话正在用的书，卸下或加挂") { navigate(SessionGo.WorldBooks) }
        LedgerRow("情景记忆", scenario?.let { "$it · 切换、编辑与总结" } ?: "未挂载 · 创建或选择情景") { navigate(SessionGo.Memory) }
        LedgerRow("工作区…", workspace?.let { "「$it」 · 角色的文件和命令工具在这里用" } ?: "没挂 · 角色开了工作区工具时挂一个") { navigate(SessionGo.Workspace) }
        LedgerRow("系统提示和上下文…", "当前会话自己的提示；上下文总长、从哪条消息算起") { navigate(SessionGo.Context) }
        SessionFastRow(core, chatId)
        LedgerRow("提示缓存", "查看当前策略，管理 Gemini 显式缓存") { navigate(SessionGo.PromptCache) }
        if (playing) LedgerRow("追加一条消息…", "添加到会话末尾，不请求模型回复") { navigate(SessionGo.Append) }
        LedgerRow("用量…", "当前会话用了多少 token，花了多少钱") { navigate(SessionGo.Usage) }
        if (playing) LedgerRow("搜索当前会话…", "找到的消息点击即可定位") { navigate(SessionGo.Search) }

        LedgerSection("清理")
        LedgerNote("从当前会话每条消息的每个版本里删掉思考内容、工具调用和工具结果，之后的请求就不再带上它们，省 token。删除后无法恢复。如需留底，请先创建分支。")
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
        else LedgerButtons { LedgerButton("清理当前会话…", danger = true, enabled = !busy && (cleanReasoning || cleanTools)) { cleaning = true } }

        LedgerSection("导出")
        LedgerNote("只导出每条消息正在显示的那个版本。请求 JSON 是当前会话最近一次发给模型的请求体（key 已遮住），只有这次打开应用以来发过请求才有。")
        LedgerRow(if (withReasoning) "【Markdown 带思考内容】" else "Markdown 不带思考内容", "点一下切换") { withReasoning = !withReasoning }
        LedgerButtons {
            for (f in SessionFormat.entries) LedgerButton(f.label, enabled = !busy) {
                exporting = f
                writeFile.launch("${savedTitle.ifBlank { "会话" }.replace(Regex("[\\\\/:*?\"<>|]"), "_")}${if (f == SessionFormat.REQUEST) "-请求" else ""}.${f.ext}")
            }
        }
        LedgerRow("挑几条导出…", "只导出选中的消息") { navigate(SessionGo.ExportSome) }

        LedgerSection("分支")
        if (current != null && !current.isGroup && current.overrides.assistant == null)
            LedgerRow("复制为群聊", "保留这次单聊，在副本中加入其他角色") { navigate(SessionGo.Promote) }
        LineageEntry { navigate(SessionGo.Lineage) }
        LedgerRow("压缩历史", "用摘要替换较早的消息，可保留原会话并另建分支") { navigate(SessionGo.Compression) }
        LedgerNote("复制所有消息、设置和一份独立的情景记忆。长按消息选择「从这里分叉」可只保留到该条为止的历史，分叉不会带入记忆。")
        branched?.let { id ->
            LedgerNote("复制好了。")
            LedgerButtons { LedgerButton("去新会话") { navigate(SessionGo.Open(id)) } }
        } ?: LedgerButtons {
            LedgerButton("创建分支", enabled = !busy) { work { branched = withContext(Dispatchers.IO) { core.branchChat(chatId).id } } }
        }

        LedgerSection("删除")
        if (deleting) LedgerConfirm("删除「$savedTitle」和它的 $messages 条消息。删了就找不回来。", yes = "删除当前会话",
            onYes = { deleting = false; work { withContext(Dispatchers.IO) { core.deleteChat(chatId) }; onGo(SessionGo.Deleted) } },
            onNo = { deleting = false })
        else LedgerButtons { LedgerButton("删除当前会话…", danger = true, enabled = !busy) { deleting = true } }

        LedgerSection("其他")
        LedgerRow("设置…") { navigate(SessionGo.Settings) }
    }
    leaving?.let { next ->
        OptionMenu("会话名称尚未保存", "离开前要保存新名称吗？", listOf(
            MenuItem("保存并继续", enabled = title.isNotBlank()) { saveTitle(next) },
            MenuItem("放弃改名", danger = true) { title = savedTitle; onGo(next) },
            MenuItem("继续编辑") {},
        )) { leaving = null }
    }
}

/** Session [chatId]'s messages as they are written out. */
suspend fun sessionMessages(core: SimpleTavernCore, chatId: String): List<FileMessage> = withContext(Dispatchers.IO) {
    val chat = core.getChat(chatId)
    sessionMessages(core, chat, exportCharacter(core, chat))
}

private suspend fun exportCharacter(core: SimpleTavernCore, chat: ChatSession): String =
    if (chat.isGroup) "群聊" else try { core.getCharacter(chat.characterId).name } catch (_: StError.NotFound) { "角色" }

private suspend fun sessionMessages(core: SimpleTavernCore, chat: ChatSession, character: String): List<FileMessage> {
    val personaId = when {
        !chat.isGroup -> chat.userPersonaId ?: core.getSettings().selectedPersonaId
        chat.userPersonaId == null || core.effectivePureAiMode(chat) -> null
        else -> chat.userPersonaId
    }
    val player = personaId?.let { id ->
        try { core.getPersona(id).name } catch (_: StError.NotFound) { null }
    } ?: "用户"
    // The current roster omits former members. Resolve only missing signatures, once per ID,
    // and release unselected versions and tool metadata at each page boundary.
    val names = if (chat.isGroup) mutableMapOf<String, String>() else null
    return buildList {
        var offset = 0
        while (true) {
            val page = core.pageMessages(chat.id, 500, offset)
            if (names != null) for (node in page) {
                val message = node.selected ?: continue
                val id = message.characterId ?: continue
                if (message.role != ChatRole.assistant || !message.senderName.isNullOrBlank() || id in names) continue
                names[id] = try { core.getCharacter(id).name } catch (_: StError.NotFound) { SessionExport.UNKNOWN_MEMBER }
            }
            addAll(SessionExport.messages(page, character, player, names))
            if (page.size < 500) break
            offset += page.size
        }
    }
}

/** Export the current versions, or the latest request when one is available. */
suspend fun exportText(core: SimpleTavernCore, chatId: String, format: SessionFormat, withReasoning: Boolean): String? = withContext(Dispatchers.IO) {
    if (format == SessionFormat.REQUEST) return@withContext SessionExport.lastRequest(core, chatId)
    val chat = core.getChat(chatId)
    val character = exportCharacter(core, chat)
    val messages = sessionMessages(core, chat, character)
    when (format) {
        SessionFormat.MARKDOWN -> SessionExport.markdown(chat.title, messages, withReasoning)
        SessionFormat.TXT -> SessionExport.txt(chat.title, messages)
        SessionFormat.JSON -> SessionExport.json(chat.title, character, messages)
        SessionFormat.JSONL -> SessionExport.jsonl(messages)
        SessionFormat.REQUEST -> null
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
