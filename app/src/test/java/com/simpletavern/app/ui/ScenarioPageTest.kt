package com.simpletavern.app.ui

import android.app.Application
import com.simpletavern.app.CoreDatabaseTest
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.stage.ledger.LocalDark
import com.simpletavern.app.stage.pages.MemoryPage
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.CharacterCard
import com.simpletavern.core.model.Scenario
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w393dp-h852dp-xhdpi")
class ScenarioPageTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var core: SimpleTavernCore
    private lateinit var current: String
    private lateinit var peer: String
    private lateinit var other: String
    private lateinit var mountain: Scenario
    private lateinit var port: Scenario

    @Before fun setup() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        runBlocking(Dispatchers.IO) {
            core.onProcessStart()
            val at = "2026-11-02T00:00:00Z"
            core.saveCharacter(CharacterCard("lin", "林岚", "夜班记录员", createdAt = at, updatedAt = at))
            current = core.createChat("lin", "深夜来信").id
            peer = core.createChat("lin", "雾线笔记").id
            other = core.createChat("lin", "旧船票").id
            mountain = core.createScenario("lin", "山脊观测站", "林岚在夜班时收到了十二年前的信号。两人约好，今晚十一点十七分再听一次北窗的录音。")
            port = core.createScenario("lin", "旧港灯塔", "船票背面写着灯塔的坐标。")
            core.mountScenario(current, mountain.id)
            core.mountScenario(peer, mountain.id)
            core.mountScenario(other, port.id)
        }
    }

    private fun launch(dark: Boolean = true) {
        compose.setContent {
            CompositionLocalProvider(LocalDark provides dark) { MemoryPage(core, current) {} }
        }
        waitFor("2 个会话共享")
    }

    private fun waitFor(text: String) {
        compose.waitUntil(12_000) {
            compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodesWithText("正在处理…").fetchSemanticsNodes().isEmpty()
        }
    }

    private fun tap(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()
    private fun shot(name: String) {
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }

    @Test fun switchEditAndDeleteAStorySharedAcrossChats() {
        launch()
        shot("scenario")
        tap("切换情景")
        tap(port.name)
        compose.onNodeWithText("总结进度将重置", substring = true).assertExists()
        tap("取消")
        compose.onNodeWithText(mountain.content).assertExists()
        tap("切换情景")
        tap(port.name)
        tap("确认挂载")
        waitFor("已挂载情景")
        waitFor("编辑记忆")
        tap("编辑记忆")
        val update = "船票背面写着灯塔的坐标和出航日期。"
        compose.onNode(hasSetTextAction()).performTextReplacement(update)
        compose.onNodeWithText("保存").performClick()
        waitFor(update)
        runBlocking(Dispatchers.IO) {
            assertEquals(update, core.getMemory(other)?.content)
            assertEquals(mountain.content, core.getMemory(peer)?.content)
        }
        tap("删除情景")
        compose.onNodeWithText("2 个会话将同时卸下情景", substring = true).assertExists()
        tap("取消")
        compose.onNodeWithText(update).assertExists()
        tap("删除情景")
        tap("确认删除")
        waitFor("尚未挂载情景")
        runBlocking(Dispatchers.IO) {
            assertNull(core.readScenarioState(current).scenario)
            assertNull(core.readScenarioState(other).scenario)
            assertEquals(mountain, core.readScenarioState(peer).scenario)
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-xhdpi")
    fun conflictingEditsKeepTheDraftUntilReviewed() {
        launch(dark = false)
        tap("从头重建")
        compose.onNodeWithText("替换 2 个会话共享的记忆", substring = true).assertExists()
        shot("scenario-rebuild")
        tap("取消")
        tap("编辑记忆")
        val draft = "林岚换了新的天线。"
        val changed = "北窗的录音已备份。"
        compose.onNode(hasSetTextAction()).performTextReplacement(draft)
        runBlocking(Dispatchers.IO) { core.editScenarioMemory(peer, changed, mountain.version, mountain.id) }
        compose.onNodeWithText("保存").performClick()
        waitFor("未保存的草稿")
        compose.onNodeWithText(draft).assertExists()
        compose.onNodeWithText(changed).assertExists()
        tap("继续编辑")
        compose.onNode(hasSetTextAction()).assertTextEquals(draft).performTextReplacement(changed + draft)
        compose.onNodeWithText("保存").performClick()
        waitFor("已保存记忆")
        runBlocking(Dispatchers.IO) { assertEquals(changed + draft, core.getMemory(peer)?.content) }
    }

    @Test fun createRenameAndUnmountAnEmptyStory() {
        launch()
        tap("新建情景")
        compose.onNode(hasSetTextAction()).performTextReplacement("观测站的早晨")
        tap("创建并挂载")
        waitFor("已创建并挂载情景")
        compose.onNodeWithText("观测站的早晨").assertExists()
        compose.onNodeWithText("暂无记忆。").assertExists()
        tap("重命名")
        compose.onNode(hasSetTextAction()).performTextReplacement("日出之前")
        tap("确认重命名")
        waitFor("已重命名")
        tap("卸下")
        tap("确认卸下")
        waitFor("尚未挂载情景")
        runBlocking(Dispatchers.IO) {
            val detached = core.readScenarioState(current)
            assertNull(detached.scenario)
            assertEquals("", detached.scenarios.single { it.name == "日出之前" }.content)
            assertEquals(mountain.content, core.getMemory(peer)?.content)
        }
    }

    @Test fun automaticSummaryIsOptInValidatedAndLocalToTheChat() {
        launch()
        val before = runBlocking(Dispatchers.IO) { core.getChat(current).overrides }
        val sibling = runBlocking(Dispatchers.IO) { core.getChat(peer) }
        assertNull(before.autoMemorySummaryEveryN)
        compose.onNodeWithText("已关闭").assertExists()
        tap("自动总结")
        tap("先询问")
        compose.onNodeWithText("保存").assertIsNotEnabled()
        val field = compose.onNode(hasSetTextAction())
        for (bad in listOf("0", "-1", "2.5", "2147483648", "abc")) {
            field.performTextReplacement(bad)
            compose.onNodeWithText("保存").assertIsNotEnabled()
            compose.onNodeWithText("请输入 1 到", substring = true).assertExists()
        }
        field.performTextReplacement("1")
        compose.onNodeWithText("保存").performClick()
        waitFor("每 1 条 · 先询问")
        runBlocking(Dispatchers.IO) {
            assertEquals(before.copy(autoMemorySummaryEveryN = 1), core.getChat(current).overrides)
            assertEquals(sibling, core.getChat(peer))
            assertEquals(0, core.listMemorySummaryJobs(current).size)
        }
        tap("自动总结")
        tap("静默总结")
        compose.onNode(hasSetTextAction()).performTextReplacement(Int.MAX_VALUE.toString())
        compose.onNodeWithText("保存").performClick()
        waitFor("每 ${Int.MAX_VALUE} 条 · 静默总结")
        runBlocking(Dispatchers.IO) {
            assertEquals(before.copy(autoMemorySummaryEveryN = Int.MAX_VALUE, autoMemorySummarySilent = true),
                core.getChat(current).overrides)
            assertEquals(sibling, core.getChat(peer))
            assertEquals(0, core.listMemorySummaryJobs(current).size)
        }
        tap("自动总结")
        tap("关闭自动总结")
        compose.onNodeWithText("保存").performClick()
        waitFor("已关闭自动总结")
        runBlocking(Dispatchers.IO) {
            assertEquals(before, core.getChat(current).overrides)
            assertEquals(sibling, core.getChat(peer))
            assertEquals(0, core.listMemorySummaryJobs(current).size)
        }
    }
}
