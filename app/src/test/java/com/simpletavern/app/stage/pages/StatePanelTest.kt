package com.simpletavern.app.stage.pages

import android.app.Application
import android.os.Looper
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.CoreDatabaseTest
import com.simpletavern.app.stage.ledger.*
import androidx.lifecycle.ViewModelProvider
import com.simpletavern.app.ui.Workspace
import com.simpletavern.app.ui.LocalCore
import com.simpletavern.core.api.*
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w360dp-h780dp-xhdpi")
class StatePanelTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun waitFor(text: String) {
        try {
            compose.waitUntil(8_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (error: ComposeTimeoutException) {
            throw AssertionError("未找到 $text · " + compose.onRoot().printToString().take(4300), error)
        }
    }
    private fun tap(text: String) = compose.onNodeWithText(text).performClick()
    private fun shot(name: String, dialog: Boolean = false) {
        compose.waitForIdle()
        val node = if (dialog) compose.onNode(isDialog()) else compose.onRoot()
        node.captureRoboImage("build/outputs/roborazzi/$name.png")
    }

    private lateinit var core: SimpleTavernCore
    private lateinit var sessions: StatePanels
    private lateinit var chat: ChatSession
    private val at = "2026-11-02T00:00:00Z"
    private fun <T> io(block: suspend () -> T): T = runBlocking(Dispatchers.IO) { block() }
    private fun row(label: String) = compose.onNodeWithText(label).performScrollTo().performClick()
    private fun await(check: () -> Boolean) {
        compose.waitUntil(12_000) { shadowOf(Looper.getMainLooper()).idle(); check() }
    }

    @Before fun setup() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        io {
            core.onProcessStart()
            core.saveCharacter(owner)
            chat = core.createChat("lin", "港口电台", useOpeningMessage = false)
            core.appendMessage(chat.id, MessageCandidate("wind", ChatRole.assistant, "窗外传来短促的汽笛声。", createdAt = at))
        }
        compose.runOnIdle { sessions = ViewModelProvider(compose.activity)[StatePanels::class.java] }
    }

    private fun mount(dark: Boolean = false, scale: Float = 1f) {
        compose.setContent {
            CompositionLocalProvider(LocalDark provides dark, LocalCore provides core,
                LocalDensity provides Density(LocalDensity.current.density, scale)) { Workspace(core) }
        }
        waitFor("港口电台")
    }


    private val first = StatusTableDef("场景", listOf("时间", "地点", "天气"),
        listOf(StatusTableRow("当前", mapOf("时间" to "19:30", "地点" to "北岸灯塔", "天气" to "小雨"))))
    private val second = StatusTableDef("物资", listOf("状态", "位置"), listOf(
        StatusTableRow("信号灯", mapOf("状态" to "已点亮", "位置" to "塔顶")),
        StatusTableRow("电池", mapOf("状态" to "余量 60%", "位置" to "储物柜")),
    ))
    private val owner = CharacterCard("lin", "林岚", mvuEnabled = true, mvuMode = "directive",
        mvuDirective = "记录地点及物资的变化", initialStateTablesJson = Json.encodeToString(listOf(first, second)),
        createdAt = at, updatedAt = at)
    private val draft get() = checkNotNull(sessions.active)
    private fun icon(name: String) = compose.onNodeWithContentDescription(name).performClick()
    private fun input(value: String) = compose.onNode(hasSetTextAction()).performTextReplacement(value)
    private fun open() {
        tap("港口电台")
        waitFor("北岸灯塔")
    }
    private fun panel() {
        icon("查看会话状态")
        waitFor("编辑表格")
    }
    private fun stage(text: String) {
        tap("北岸灯塔")
        waitFor("编辑值")
        tap("编辑值")
        input(text)
        tap("应用")
        waitFor("未保存")
        assertTrue(draft.dirty)
    }

    @Test fun chatCapsulesDrillDownAndPreserveDraftAcrossStateCommitAndLog() {
        mount()
        open()
        compose.onNode(hasSetTextAction()).performTextInput("还没发出的电报")
        shot("state-chat")
        tap("北岸灯塔")
        waitFor("编辑表格")
        waitFor("已开启 · 暂无实体")
        shot("state-overview")
        stage("东堤码头")
        assertEquals(first, io { core.getMvu(chat.id)!!.tables.first() })
        tap("保存")
        await { !draft.busy && !draft.dirty }
        assertEquals("东堤码头", io { core.getMvu(chat.id)!!.tables.first().rows.first().cells["地点"] })
        assertNull(draft.editing)
        assertEquals(2, draft.latest.data?.version)
        waitFor("东堤码头")
        tap("工作日志")
        waitFor("状态工作记录")
        waitFor("手动保存")
        shot("state-records")
        tap("关闭")
        waitFor("编辑表格")
        tap("关闭")
        waitFor("东堤码头")
        compose.onNode(hasSetTextAction()).assertTextContains("还没发出的电报")
        val state = io { core.loadMvuPanel(chat.id) }
        assertEquals(2, state.version)
        assertEquals("东堤码头", state.tables[0].rows[0].cells["地点"])
        assertEquals(second, state.tables[1])
        assertEquals(owner, io { core.getCharacter(owner.id) })
        assertNull(io { core.getChat(chat.id).overrides.scenarioId })
    }

    @Test fun backgroundCommitPreservesDraftUntilExplicitReloadAndThenFeedsTheChat() {
        mount()
        open()
        panel()
        stage("船厂")
        val before = io { core.loadMvuPanel(chat.id) }
        io { core.saveMvuTables(before, listOf(first.replaceCell(0, 1, "西堤码头"))) }
        waitFor("已有新版本")
        tap("保存")
        waitFor("已保留你的草稿")
        assertEquals("船厂", draft.staged!!.first().rows.first().cells["地点"])
        tap("重新读取")
        tap("取消")
        assertTrue(draft.dirty)
        tap("重新读取")
        tap("放弃草稿")
        waitFor("西堤码头")
        tap("关闭")
        waitFor("西堤码头")
        assertEquals(2, io { core.loadMvuPanel(chat.id).version })
    }

    @Test fun configureFromSessionAndRestoreInheritanceWithoutReplacingTheTable() {
        mount()
        open()
        icon("会话设置")
        waitFor("会话状态")
        row("会话状态")
        waitFor("编辑表格")
        tap("更新设置")
        waitFor("跟随角色")
        tap("正则提取")
        row("管理规则")
        waitFor("新建规则")
        tap("关闭")
        waitFor("会话指令")
        tap("全屏编辑")
        waitFor("应用")
        input("记录天气")
        tap("应用")
        waitFor("恢复继承指令")
        tap("保存")
        waitFor("编辑表格")
        await { io { core.loadMvuPanel(chat.id).modeOverride } == "regex" }
        assertEquals("记录天气", io { core.loadMvuPanel(chat.id).directive })
        waitFor("正则提取")
        tap("更新设置")
        waitFor("正则提取 · 已选")
        row("跟随角色")
        row("恢复继承指令")
        tap("保存")
        waitFor("编辑表格")
        val state = io { core.loadMvuPanel(chat.id) }
        assertEquals(owner.mvuMode, state.mode)
        assertEquals(owner.mvuDirective, state.directive)
        assertNull(state.directiveOverride)
        assertNull(state.modeOverride)
        assertEquals(1, state.version)
        tap("关闭")
        waitFor("会话设置")
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h680dp-xhdpi")
    fun largeFontSearchJumpsToLastRowAndCanDiscardWithoutWriting() {
        val many = second.copy(rows = List(500) { i ->
            StatusTableRow("物品 $i", mapOf("状态" to if (i == 499) "缺少接收器" else "完好", "位置" to "第 $i 号柜"))
        })
        io { core.saveMvuTables(core.loadMvuPanel(chat.id), listOf(first, many)) }
        mount(dark = true, scale = 1.35f)
        open()
        panel()
        shot("state-narrow")
        icon("搜索全部状态表")
        input("缺少")
        waitFor("找到 1 个")
        tap("缺少接收器")
        waitFor("物品 499")
        shot("state-result")
        icon("搜索全部状态表")
        waitFor("搜索状态")
        tap("关闭")
        waitFor("物品 499")
        tap("物资")
        waitFor("编辑表格")
        icon("搜索全部状态表")
        waitFor("找到 1 个")
        tap("缺少接收器")
        waitFor("物品 499")
        tap("缺少接收器")
        tap("编辑值")
        input("完好")
        tap("应用")
        waitFor("未保存")
        tap("关闭")
        tap("不保存")
        await { sessions.active == null }
        assertEquals(many, io { core.getMvu(chat.id)!!.tables.last() })
    }

    @Test @Config(qualifiers = "zh-rCN-w1024dp-h720dp-land-xhdpi")
    fun wideDrawerAndUnavailableUpdateDoNotSendAnyRequests() {
        mount()
        open()
        panel()
        tap("物资")
        waitFor("信号灯")
        shot("state-wide")
        tap("更新状态")
        waitFor("模型")
        assertTrue(io { core.listStateMaintenance(chat.id).isEmpty() })
        assertTrue(io { core.listMvuLogs(chat.id).isEmpty() })
        tap("关闭")
        waitFor("编辑表格")
        tap("关闭")
        waitFor("窗外传来")
    }

    @Test @Config(qualifiers = "zh-rCN-w780dp-h360dp-land-xhdpi")
    fun compactLandscapeCanStillReadStateAndChooseTheCorrectGroupTemplate() {
        mount()
        val group = io {
            core.saveCharacter(owner.copy(id = "mei", name = "梅越", initialStateTablesJson = Json.encodeToString(listOf(second))))
            core.createChat("lin", "值班组", useOpeningMessage = false, isGroup = true, memberIds = listOf("lin", "mei"),
                groupMvuPreset = "inherit_member", groupMvuPresetCharacterId = "mei")
        }
        run {
            tap("港口电台")
            waitFor("窗外传来")
            compose.onAllNodesWithContentDescription("查看会话状态").assertCountEquals(0)
            icon("会话设置")
            waitFor("会话状态")
            row("会话状态")
            waitFor("编辑表格")
            tap("关闭")
        }
        compose.runOnIdle { sessions.open(core, group.id, group.title) }
        waitFor("群聊模板 · 梅越")
        tap("更新设置")
        waitFor("群主 · 林岚")
        shot("state-group-wide")
        assertEquals(second, io { core.loadMvuPanel(group.id).tables.single() })
    }

    @Test fun importedChatWithALocalOwnerShowsOnlySavedValuesAndNoWriteActions() {
        io { core.chats.saveSession(chat.copy(sourceNamespace = "desktop:external")) }
        mount()
        compose.runOnIdle { sessions.open(core, chat.id, chat.title) }
        waitFor("只读")
        compose.onAllNodesWithText("编辑表格").assertCountEquals(0)
        compose.onAllNodesWithText("更新设置").assertCountEquals(0)
        compose.onAllNodesWithText("更新状态").assertCountEquals(0)
        tap("北岸灯塔")
        waitFor("复制值")
        compose.onAllNodesWithText("编辑值").assertCountEquals(0)
        tap("关闭")
        tap("工作日志")
        waitFor("状态工作记录")
        compose.onAllNodesWithText("选择模型").assertCountEquals(0)
        compose.onAllNodesWithText("更新状态").assertCountEquals(0)
        assertTrue(io { core.listStateMaintenance(chat.id).isEmpty() })
    }

    @Test fun disablingUpdatesRemovesOnlyTheStripAndSwitchingChatsCannotLeakState() {
        io {
            core.saveCharacter(owner.copy(mvuEnabled = false))
            core.createChat("lin", "空舱", useOpeningMessage = false)
        }
        mount()
        tap("港口电台")
        waitFor("窗外传来")
        compose.onAllNodesWithContentDescription("查看会话状态").assertCountEquals(0)
        icon("会话设置")
        waitFor("会话状态")
        row("会话状态")
        waitFor("自动更新已关闭")
        compose.onAllNodesWithText("更新状态").assertCountEquals(0)
        assertEquals(first, io { core.loadMvuPanel(chat.id).tables.first() })
        tap("关闭")
        tap("关闭")
        io {
            core.saveCharacter(owner)
            core.saveMvuTables(core.loadMvuPanel(chat.id), listOf(first.replaceCell(0, 1, "新锚地")))
        }
        waitFor("新锚地")
        icon("返回会话列表")
        waitFor("空舱")
        tap("空舱")
        waitFor("北岸灯塔")
        compose.onAllNodesWithText("新锚地").assertCountEquals(0)
    }
}
