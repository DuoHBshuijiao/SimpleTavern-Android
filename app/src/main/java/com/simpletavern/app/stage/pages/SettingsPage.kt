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
import com.simpletavern.core.api.SimpleTavernCore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant

/** The reader's own settings, kept on the phone (not in the backend's settings, which the desktop shares). */
object ReaderPrefs {
    private const val PREFS = "stage"
    private const val KEY_SCALE = "text_scale"
    /** Body type sizes offered, 1 being the card's own (feature G06). */
    val SCALES = listOf(0.85f to "小", 1f to "标准", 1.15f to "大", 1.3f to "特大")

    /** Puts the stored type size into effect; at start-up. */
    fun load(context: Context) {
        CardPrint.textScale = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getFloat(KEY_SCALE, 1f)
    }

    fun setScale(context: Context, scale: Float) {
        CardPrint.textScale = scale
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putFloat(KEY_SCALE, scale).apply()
    }
}

/** Where the settings page sends the player. */
enum class SettingsGo { PERSONAS, NEW_CHARACTER, TEST_BENCH, PRESETS, WORLD_BOOKS, DATA }

/**
 * The settings page (feature G14): from the 「设置」 chip on the floor, or this session's page: model presets,
 * Personas, world books, the type size, a new character, and importing and backing up.
 */
@Composable
fun SettingsPage(onGo: (SettingsGo) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    var scale by remember { mutableFloatStateOf(CardPrint.textScale) }
    LedgerPage("设置", null, onClose) {
        LedgerSection("模型")
        LedgerRow("模型预设…", "新建（可从供应商目录选）、编辑、复制、测试、删除；Vertex 服务账号") { onGo(SettingsGo.PRESETS) }
        LedgerNote("每一局用哪个模型，在会话里右下角的模型按钮选。")

        LedgerSection("身份")
        LedgerRow("管理身份…", "新建、编辑、头像、默认身份") { onGo(SettingsGo.PERSONAS) }

        LedgerSection("世界书")
        LedgerRow("世界书…", "书库、导入、看条目") { onGo(SettingsGo.WORLD_BOOKS) }

        LedgerSection("牌面字号")
        LedgerButtons {
            for ((s, label) in ReaderPrefs.SCALES) {
                LedgerButton(if (s == scale) "【$label】" else label) { scale = s; ReaderPrefs.setScale(context, s) }
            }
        }
        LedgerNote("牌上的正文、全屏阅读和输入牌都跟着变。")

        LedgerSection("角色")
        LedgerRow("新建角色…", "写好后出现在牌桌最后一行") { onGo(SettingsGo.NEW_CHARACTER) }
        LedgerNote("编辑已有角色：在牌桌上长按它的角色牌组（每行最左边那副）。")

        LedgerSection("数据")
        LedgerRow("导入与备份…", "从桌面或 RikkaHub 导入；备份、恢复") { onGo(SettingsGo.DATA) }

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
    /** Only from the session being played, whose cards a hit goes to. */
    data object Search : SessionGo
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
    var messages by remember { mutableStateOf(0L) }
    var line by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var branched by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(chatId) {
        runCatching {
            withContext(Dispatchers.IO) {
                val chat = core.getChat(chatId)
                val who = (chat.userPersonaId ?: core.getSettings().selectedPersonaId)?.let { id -> runCatching { core.getPersona(id).name }.getOrNull() }
                listOf(chat.title, chat.characterId, who, core.messageCount(chatId))
            }
        }.onSuccess { (t, c, who, n) -> title = t as String; savedTitle = title; characterId = c as String; persona = who as String?; messages = n as Long }
            .onFailure { e -> line = (e.message ?: "读不出这一局") to true }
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
    LedgerPage("这一局", "$messages 条消息", onClose, dirty = title != savedTitle, onSave = { saveTitle() }) {
        line?.let { (text, bad) -> BasicText(text, style = if (bad) Ledger.error else Ledger.note, modifier = Modifier.padding(top = 6.dp)) }
        LedgerField("名称", title, { title = it }, singleLine = true)
        if (title != savedTitle) LedgerButtons { LedgerButton("保存名称", enabled = !busy) { saveTitle() } }

        LedgerSection("身份")
        LedgerRow(persona ?: "未指定", "点一下换身份") { onGo(SessionGo.Personas(PersonaFor.Session(chatId, characterId, savedTitle, messages > 0))) }

        LedgerSection("资料")
        LedgerRow("世界书…", "这一局正在用的书，卸下或加挂") { onGo(SessionGo.WorldBooks) }
        LedgerRow("记忆…", "看、改长期记忆，手动总结") { onGo(SessionGo.Memory) }
        if (playing) LedgerRow("搜索这一局…", "找到的消息点一下就翻到那张牌") { onGo(SessionGo.Search) }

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
