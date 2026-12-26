package com.simpletavern.app.stage.pages

import android.app.Application
import android.os.Looper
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
class GraphPageTest : CoreDatabaseTest() {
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

    private val owner = CharacterCard("lin", "林岚", mvuEnabled = true, mvuMode = "directive",
        createdAt = at, updatedAt = at)
    private val lantern = KgEntity("beacon", "北岸灯塔", "地点", mapOf("区域" to "雾港", "状态" to "停用"))
    private val people = listOf(KgEntity("lin", "林岚", "人物", mapOf("身份" to "守塔人")), lantern,
        KgEntity("radio", "旧电台", "物品", mapOf("频率" to "103.6 MHz")),
        KgEntity("guard", "海防队", "势力"), KgEntity("storm", "暴风之夜", "事件"))
    private val links = listOf(KgRelation("lin", "驻守", "beacon"), KgRelation("radio", "位于", "beacon"),
        KgRelation("lin", "使用", "radio"), KgRelation("guard", "雇用", "lin"),
        KgRelation("storm", "影响", "beacon"), KgRelation("beacon", "始建于", "1912 年"))
    private val draft get() = checkNotNull(sessions.graph)
    private fun icon(name: String) = compose.onNodeWithContentDescription(name).performClick()
    private fun input(text: String) = compose.onNode(hasSetTextAction()).performTextReplacement(text)
    private fun seed() = io { core.saveGraph(core.loadGraph(chat.id), KnowledgeGraph(chat.id, people, links)) }
    private fun open() {
        compose.runOnIdle { sessions.openGraph(core, chat.id, true) }
        waitFor("知识图谱")
        await { sessions.graph?.read != null }
    }

    @Test fun stateToDirectoryFindsPropertiesAndLinksToTheirSourceAndLiteral() {
        seed()
        mount()
        tap("港口电台")
        waitFor("窗外传来")
        await { compose.onAllNodesWithContentDescription("查看会话状态").fetchSemanticsNodes().isNotEmpty() }
        icon("查看会话状态")
        waitFor("5 个实体")
        tap("知识图谱")
        waitFor("守塔人")
        shot("graph-list")
        input("雾港")
        waitFor("找到 1 项")
        tap("北岸灯塔")
        waitFor("从这里出发")
        shot("graph-entity")
        tap("北岸灯塔  →  1912 年")
        waitFor("文字客体")
        tap("关闭")
        waitFor("实体详情")
        tap("关闭")
        waitFor("找到 1 项")
        tap("关系")
        input("雇用")
        waitFor("海防队  →  林岚")
        tap("海防队  →  林岚")
        waitFor("主体")
        tap("林岚")
        waitFor("实体详情")
        tap("图谱定位")
        waitFor("守塔人")
        await { draft.selection == "lin" }
        shot("graph-map")
        tap("林岚")
        waitFor("实体详情")
        tap("关闭")
        tap("关闭")
        waitFor("会话状态")
        assertEquals(1, io { core.getKg(chat.id)!!.version })
    }

    @Test fun quickSwitchRequiresConfirmationAndKeepsTheGraphAndOtherSettings() {
        val before = seed()
        io { core.saveGraphSettings(before, GraphSettings(position = "depth", depth = 7)) }
        mount()
        tap("港口电台")
        waitFor("窗外传来")
        icon("会话设置")
        waitFor("知识图谱")
        val toggle = compose.onNodeWithContentDescription("本会话知识图谱")
        toggle.performScrollTo().performClick()
        waitFor("确认关闭")
        tap("取消")
        toggle.assertIsOn()
        toggle.performClick()
        await { compose.onAllNodes(hasText("确认关闭") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        tap("确认关闭")
        waitFor("已关闭 · 5 个实体")
        toggle.assertIsOff()
        val disabled = io { core.loadGraph(chat.id) }
        assertEquals(GraphSettings(false, "depth", 7), disabled.settings)
        assertEquals(before.graph, disabled.graph)
        toggle.performClick()
        waitFor("额外费用")
        await { compose.onAllNodes(hasText("确认开启") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        tap("确认开启")
        waitFor("5 个实体 · 6 条关系")
        toggle.assertIsOn()
        assertEquals(GraphSettings(true, "depth", 7), io { core.loadGraph(chat.id).settings })
        assertTrue(io { core.listStateMaintenance(chat.id).isEmpty() })
    }

    @Test fun fullDirectorySearchStaysScopedToTheLiveGraphAndIncludesLiteralTargets() {
        val entries = List(2_000) { i -> KgEntity("id$i", "档案 $i", if (i == 1999) "事件" else "物品",
            mapOf("记录" to if (i == 1999) "潮汐表" else "旧")) }
        val edges = List(5_000) { i -> KgRelation("id${i % 1999}", "关联 $i", if (i == 4999) "最后记录" else "id1999") }
        val index = GraphIndex(KnowledgeGraph(chat.id, entries, edges))
        assertEquals(4999, index.incoming["id1999"]?.size)
        assertEquals(listOf(1999), io { index.search("潮汐", "事件", false) })
        assertEquals(emptyList<Int>(), io { index.search("潮汐", "物品", false) })
        assertEquals(listOf(4999), io { index.search("最后记录", null, true) })
        assertEquals(4999, io { index.search("档案 1999", null, true) }.size)
        val retired = GraphIndex(index.graph.copy(entities = entries.dropLast(1) + entries.last().copy(deleted = true)))
        assertEquals(listOf(4999), retired.edges)
        assertTrue(io { retired.search("潮汐", null, false) }.isEmpty())
    }

    @Test fun directEntryCanCreateAnEntityAndReturnToSettingsWithoutSending() {
        mount()
        tap("港口电台")
        waitFor("窗外传来")
        icon("会话设置")
        waitFor("知识图谱")
        row("知识图谱")
        waitFor("还没有实体")
        tap("添加实体")
        waitFor("新建实体")
        compose.onNode(hasContentDescription("实体名称") and hasSetTextAction()).performTextReplacement("守夜人")
        tap("保存")
        waitFor("实体详情")
        assertEquals("守夜人", io { core.getKg(chat.id)!!.entities.single().name })
        tap("关闭")
        waitFor("守夜人")
        tap("关闭")
        waitFor("1 个实体")
        await { sessions.graph == null }
        assertTrue(io { core.listStateMaintenance(chat.id).isEmpty() })
    }

    @Test fun previewUsesCurrentDraftAndTogglingDoesNotDeleteTheGraph() {
        val before = seed()
        mount()
        open()
        icon("图谱设置")
        waitFor("末条助手消息后")
        shot("graph-settings")
        row("指定角色的最新消息前")
        row("用户")
        row("预览上下文")
        waitFor("未插入图谱")
        tap("关闭")
        row("系统提示词前")
        row("预览上下文")
        waitFor("以下是本次组装")
        waitFor("北岸灯塔")
        shot("graph-preview")
        assertEquals(before.settings, io { core.loadGraph(chat.id).settings })
        tap("关闭")
        tap("保存")
        await { draft.mode == GraphPageMode.BROWSE && !draft.busy }
        assertEquals("before_system", io { core.loadGraph(chat.id).settings.position })
        icon("图谱设置")
        tap("启用知识图谱")
        tap("保存")
        await { draft.mode == GraphPageMode.BROWSE && !draft.busy }
        waitFor("已关闭")
        val now = io { core.loadGraph(chat.id) }
        assertFalse(now.enabled)
        assertEquals(before.graph, now.graph)
        assertFalse(io { core.buildContext(chat.id).injectedKg })
        assertTrue(io { core.listStateMaintenance(chat.id).isEmpty() })
    }

    @Test fun concurrentChangesProtectEditorsAndClearNeedsFreshConfirmation() {
        val before = seed()
        mount()
        open()
        waitFor("北岸灯塔")
        tap("北岸灯塔")
        tap("编辑实体")
        val name = compose.onNode(hasContentDescription("实体名称") and hasSetTextAction())
        name.performTextReplacement("草稿地点")
        io { core.saveGraph(before, before.graph.copy(entities = people + KgEntity("a", "南岸", "地点"))) }
        await { draft.stale }
        compose.onNodeWithContentDescription("实体名称").assertTextContains("草稿地点").assertIsNotEnabled()
        tap("关闭")
        waitFor("放弃草稿")
        tap("放弃草稿")
        waitFor("实体详情")
        tap("关闭")
        waitFor("6 个实体")
        icon("图谱设置")
        row("清空图谱")
        waitFor("确认清空")
        tap("取消")
        assertEquals(6, io { core.loadGraph(chat.id).graph.entities.size })
        row("清空图谱")
        waitFor("确认清空")
        val latest = io { core.loadGraph(chat.id) }
        io { core.saveGraph(latest, latest.graph.copy(entities = people + listOf(KgEntity("a", "南岸", "地点"), KgEntity("b", "西岸", "地点")))) }
        await { draft.stale }
        compose.onNodeWithText("确认清空").assertIsNotEnabled()
        tap("取消")
        tap("关闭")
        waitFor("7 个实体")
        icon("图谱设置")
        row("清空图谱")
        tap("确认清空")
        waitFor("还没有实体")
        assertEquals(4, io { core.loadGraph(chat.id).version })
        assertTrue(io { core.getKg(chat.id)!!.relations.isEmpty() })
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h670dp-xhdpi")
    fun largeDarkTypeAndNoConnectionGiveAnHonestUpdateState() {
        seed()
        mount(dark = true, scale = 1.45f)
        open()
        waitFor("北岸灯塔")
        shot("graph-list-narrow")
        icon("图谱设置")
        row("图谱更新与任务")
        waitFor("请在工作记录中选择")
        compose.onNodeWithText("更新图谱").assertIsNotEnabled()
        shot("graph-update-narrow")
        tap("工作记录")
        waitFor("状态工作记录")
        tap("关闭")
        waitFor("最近任务")
        assertTrue(io { core.listStateMaintenance(chat.id).isEmpty() })
    }

    @Test @Config(qualifiers = "zh-rCN-w1024dp-h710dp-land-xhdpi")
    fun tabletShowsBothSidesOfTheSelectedEntityAndRestoresListSearch() {
        seed()
        mount()
        open()
        waitFor("北岸灯塔")
        input("灯塔")
        waitFor("找到 1 项")
        icon("在图谱中定位北岸灯塔（地点）")
        waitFor("出边")
        waitFor("入边")
        waitFor("复位")
        shot("graph-map-wide")
        tap("实体")
        waitFor("找到 1 项")
        assertEquals("灯塔", draft.query)
    }

    @Test fun openingTheEndOfALongFilteredListKeepsTheResultsAndScrollPosition() {
        val nodes = List(500) { KgEntity("boat$it", "海船 $it", "物品") }
        io { core.saveGraph(core.loadGraph(chat.id), KnowledgeGraph(chat.id, nodes)) }
        mount()
        open()
        waitFor("海船 0")
        input("海船")
        waitFor("找到 500 项")
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(500)
        waitFor("海船 499")
        tap("海船 499")
        waitFor("实体详情")
        tap("关闭")
        waitFor("海船 499")
        compose.onAllNodesWithText("海船 0").assertCountEquals(0)
        icon("返回列表顶部")
        waitFor("海船 0")
    }

    @Test fun foreignSessionWithNativeCardHasNoMutationControls() {
        seed()
        io { core.chats.saveSession(chat.copy(sourceNamespace = "desktop:foreign")) }
        mount()
        open()
        waitFor("只读")
        waitFor("北岸灯塔")
        compose.onAllNodesWithContentDescription("新增实体").assertCountEquals(0)
        tap("北岸灯塔")
        waitFor("实体详情")
        compose.onAllNodesWithText("编辑实体").assertCountEquals(0)
        tap("关闭")
        icon("图谱设置")
        waitFor("只能查看")
        compose.onAllNodesWithText("清空图谱").assertCountEquals(0)
        compose.onAllNodesWithText("更新图谱").assertCountEquals(0)
    }
}
