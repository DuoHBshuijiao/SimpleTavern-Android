package com.simpletavern.app.ui

import android.app.Application
import com.simpletavern.app.CoreDatabaseTest
import android.os.Looper
import android.os.ResultReceiver
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.simpletavern.core.conversation.GroupSetup
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.stage.ledger.LocalDark
import com.simpletavern.core.api.ForegroundTaskHost
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import com.simpletavern.testing.fakes.FakeLlmServer
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w393dp-h852dp-xhdpi")
class GroupWorkflowTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var core: SimpleTavernCore
    private lateinit var id: String
    private lateinit var source: String
    private val group = GroupSetup("北岸值班室", listOf("lin", "xia"), delayMs = 60_000, presetId = "p")
    private val fake = FakeLlmServer(port = 0, charsPerSecond = 12_000.0)

    @Before fun setup() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        fake.start()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        runBlocking(Dispatchers.IO) {
            core.onProcessStart()
            val at = "2026-11-02T00:00:00Z"
            core.saveCharacter(CharacterCard("lin", "林岚", "山脊观测站的夜班记录员", firstMessage = "北岸的电台有了新消息。", createdAt = at, updatedAt = at))
            core.saveCharacter(CharacterCard("xia", "夏弦", "收集深夜电台的修理师", createdAt = at, updatedAt = at))
            core.saveCharacter(CharacterCard("wen", "温屿", "给旧地图做批注的人", createdAt = at, updatedAt = at))
            val config = JSONObject().put("protocol", "openai_compatible_chat")
                .put("baseUrl", fake.baseUrl).put("model", "fake-fast")
            core.savePreset(ModelPreset("p", "测试模型", config.toString(), at, at))
            core.setProviderCredential("p", FakeLlmServer.KEY)
            val single = core.createChat("lin", "雾线笔记")
            source = single.id
            core.saveChat(single.copy(overrides = single.overrides.copy(presetId = "p")))
            id = core.saveGroup(group).id
            core.appendManualMessage(id, ChatRole.assistant, "今晚的信号是从旧码头发出的。", "lin")
            core.appendManualMessage(id, ChatRole.assistant, "我带了收音机。要去看看吗？", "xia")
        }
    }

    @After fun end() {
        // A completed turn can still be checking for follow-up memory work on a Room executor.
        // Finish that scope before Robolectric tears down this test's SQLite connection.
        try {
            if (::core.isInitialized) runBlocking(Dispatchers.IO) {
                withTimeout(10_000) { core.scope.coroutineContext.job.cancelAndJoin() }
            }
        } finally { fake.stop() }
    }

    private fun waitFor(text: String) {
        try {
            compose.waitUntil(15_000) {
                // A Room result can post to Android's paused main looper without invalidating
                // a Compose frame yet, e.g. when returning from the new group to its source.
                shadowOf(Looper.getMainLooper()).idle()
                val app = RuntimeEnvironment.getApplication()
                shadowOf(app).nextStartedService?.let { intent ->
                    if (intent.action == ForegroundTaskHost.ACTION_ENSURE_HOST) {
                        core.taskHost.promoted("test-host")
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra<ResultReceiver>(ForegroundTaskHost.EXTRA_READY_RECEIVER)
                            ?.send(ForegroundTaskHost.RESULT_READY, null)
                    }
                }
                compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError("没有等到 $text，模型请求 ${fake.requests.size}\n" + compose.onRoot().printToString(), timeout)
        }
    }
    private fun tap(text: String) = compose.onNodeWithText(text).performClick()
    private fun row(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()
    private fun icon(label: String) = compose.onNodeWithContentDescription(label).performClick()
    private fun input() = compose.onNode(hasSetTextAction())
    private fun shot(name: String) {
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }

    private fun launch(dark: Boolean = true, fontScale: Float = 1f) {
        compose.setContent {
            CompositionLocalProvider(LocalDark provides dark, LocalCore provides core,
                LocalDensity provides Density(LocalDensity.current.density, fontScale)) { Workspace(core) }
        }
        waitFor("群聊")
    }
    private fun openGroup() {
        launch()
        tap("群聊")
        waitFor("北岸值班室")
        tap("北岸值班室")
        waitFor("指定发言")
        assertTrue(fake.requests.isEmpty())
    }

    @Test @Config(qualifiers = "zh-rCN-w1024dp-h740dp-land-mdpi")
    fun browsingGroupsOnWideScreensKeepsTheOriginalChatAndDraft() {
        launch(false)
        tap("雾线笔记")
        waitFor("发送消息…")
        input().performTextReplacement("留在单聊里的想法")
        tap("群聊")
        waitFor("北岸值班室")
        input().assertTextContains("留在单聊里的想法")
        tap("北岸值班室")
        waitFor("指定发言")
        shot("group-wide")
        tap("角色列表")
        waitFor("雾线笔记")
        compose.onNodeWithText("指定发言").assertIsDisplayed()
        tap("雾线笔记")
        waitFor("留在单聊里的想法")
        input().assertTextContains("留在单聊里的想法")
        assertTrue(fake.requests.isEmpty())
    }

    @Test fun longGroupListsKeepNavigationVisibleAndOpeningSettingsProtectsUnsavedTitles() {
        runBlocking(Dispatchers.IO) { repeat(25) { core.saveGroup(group.copy(title = "群聊 $it")) } }
        launch()
        tap("群聊")
        waitFor("群聊 24")
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(25)
        compose.onNodeWithText("角色列表").assertIsDisplayed()
        compose.onNodeWithContentDescription("新建群聊").assertIsDisplayed()
        tap("北岸值班室")
        waitFor("自动轮次")
        icon("会话设置")
        waitFor("群聊成员与设置")
        input().performTextReplacement("北岸夜班")
        row("群聊成员与设置")
        waitFor("会话名称尚未保存")
        tap("继续编辑")
        input().assertTextContains("北岸夜班")
        row("群聊成员与设置")
        tap("保存并继续")
        waitFor("发言间隔")
        compose.onAllNodesWithText("北岸夜班").onFirst().assertExists()
        assertEquals("北岸夜班", runBlocking(Dispatchers.IO) { core.getChat(id).title })
        assertTrue(fake.requests.isEmpty())
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h740dp-xhdpi")
    fun groupControlsAtDoubleTextSizeRemainReachableAndHideDuringSearch() {
        launch(fontScale = 2f)
        tap("群聊")
        waitFor("北岸值班室")
        tap("北岸值班室")
        waitFor("指定发言")
        compose.onNodeWithContentDescription("群聊成员与设置").assertWidthIsAtLeast(48.dp)
        compose.onNodeWithText("自动轮次").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        shot("group-large-type")
        icon("搜索当前会话")
        waitFor("搜索当前会话")
        compose.waitForIdle()
        compose.onNodeWithText("指定发言").assertDoesNotExist()
        icon("关闭搜索")
        waitFor("指定发言")
        assertTrue(fake.requests.isEmpty())
    }

    @Test @Config(qualifiers = "zh-rCN-w740dp-h360dp-land-mdpi")
    fun landscapeGroupsKeepTheComposerAndReplyOptionsVisible() {
        openGroup()
        input().performTextReplacement("打开收音机")
        compose.onNodeWithText("发送").assertIsDisplayed()
        compose.onNodeWithText("自动轮次").assertIsDisplayed()
        shot("group-landscape")
        tap("指定发言")
        waitFor("选择成员")
        row("夏弦")
        row("取消")
        waitFor("指定发言")
        input().assertTextContains("打开收音机")
        assertTrue(fake.requests.isEmpty())
    }

    @Test fun interjectionSendsOnlyTheSelectedMemberWithoutTouchingMyDraft() {
        openGroup()
        shot("group-chat")
        input().performTextReplacement("下一封信留在草稿里")
        tap("指定发言")
        waitFor("选择成员")
        compose.onNodeWithText("请求发言").assertIsNotEnabled()
        row("夏弦")
        shot("group-single-turn")
        row("请求发言")
        waitFor("第 1 次回复")
        waitFor("指定发言")
        assertEquals(1, fake.requests.size)
        input().assertTextContains("下一封信留在草稿里")
        assertFalse(fake.requests.single().messages.toString().contains("下一封信"))
        val results = runBlocking(Dispatchers.IO) { core.pageMessages(id, 10, 0).map { it.selected!! } }
        assertEquals(3, results.size)
        assertEquals("xia", results.last().characterId)
        assertEquals("夏弦", results.last().senderName)
        assertFalse(results.last().content.contains("下一封信"))
    }

    @Test fun orderedTurnsCanPauseBetweenMembersLeaveAndResumeWithoutPostingAnotherMessage() {
        openGroup()
        tap("自动轮次")
        waitFor("发言顺序")
        row("清空")
        compose.onNodeWithText("开始轮次").assertIsNotEnabled()
        row("夏弦")
        row("林岚")
        row("按成员概率发言")
        shot("group-schedule")
        row("开始轮次")
        waitFor("第 1 次回复")
        waitFor("下一位")
        tap("暂停")
        waitFor("已暂停")
        shot("group-paused")
        tap("已暂停")
        waitFor("等待发言")
        compose.onAllNodesWithText("第 1 轮 · 夏弦").onFirst().assertIsDisplayed()
        tap("关闭")
        waitFor("继续")
        assertEquals(1, fake.requests.size)
        icon("返回会话列表")
        waitFor("已暂停")
        tap("北岸值班室")
        waitFor("继续")
        assertEquals(1, fake.requests.size)
        tap("继续")
        waitFor("第 2 次回复")
        waitFor("自动轮次")
        assertEquals(2, fake.requests.size)
        val rows = runBlocking(Dispatchers.IO) { core.pageMessages(id, 10, 0) }
        assertEquals(listOf("lin", "xia", "xia", "lin"), rows.map { it.selected?.characterId })
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h680dp-xhdpi")
    fun createAndRevisitGroupWithoutRequestsOrImplicitInheritance() {
        launch(false)
        tap("群聊")
        icon("新建群聊")
        waitFor("发言顺序")
        compose.onAllNodes(hasSetTextAction()).onFirst().performTextReplacement("雾港深夜电台")
        row("添加成员")
        tap("温屿")
        waitFor("已选 2 位成员")
        tap("保存")
        waitFor("指定发言")
        compose.onNodeWithText("雾港深夜电台").assertIsDisplayed()
        shot("group-compact")
        icon("返回会话列表")
        waitFor("雾港深夜电台")
        shot("group-list")
        tap("雾港深夜电台")
        waitFor("自动轮次")
        icon("群聊成员与设置")
        waitFor("发言间隔")
        tap("关闭")
        waitFor("自动轮次")
        val created = runBlocking(Dispatchers.IO) { core.listChats().single { it.title == "雾港深夜电台" } }
        assertEquals(listOf("lin", "wen"), created.memberIds)
        assertNull(created.overrides.presetId)
        assertNull(created.overrides.scenarioId)
        assertTrue(fake.requests.isEmpty())
    }

    @Test fun sendingThenStoppingPausedScheduleNeverPostsTheNextDraft() {
        openGroup()
        input().performTextReplacement("把电台搬到北窗吧。")
        tap("发送")
        waitFor("第 1 次回复")
        waitFor("下一位")
        tap("暂停")
        waitFor("已暂停")
        input().performTextReplacement("留到明天")
        tap("停止")
        waitFor("自动轮次")
        input().assertTextContains("留到明天")
        assertEquals(1, fake.requests.size)
        runBlocking(Dispatchers.IO) {
            val history = core.pageMessages(id, 20, 0)
            assertEquals(4, history.size)
            assertEquals("把电台搬到北窗吧。", history[2].selected!!.content)
            assertEquals("lin", history.last().selected!!.characterId)
            assertTrue(core.tasks.activeGeneration(id).isEmpty())
        }
    }

    @Test fun copyFromSinglePreservesSourceAndCanReturnDirectly() {
        runBlocking(Dispatchers.IO) { core.editMemory(source, "原剧情", null) }
        launch()
        tap("雾线笔记")
        waitFor("发送消息…")
        icon("会话设置")
        waitFor("复制为群聊")
        row("复制为群聊")
        waitFor("添加成员")
        row("添加成员")
        tap("夏弦")
        waitFor("已选 2 位成员")
        tap("保存")
        waitFor("指定发言")
        waitFor("北岸的电台")
        icon("返回上一会话")
        waitFor("北岸的电台")
        waitFor("发送消息…")
        assertTrue(fake.requests.isEmpty())
        runBlocking(Dispatchers.IO) {
            val copy = core.listChats().single { it.forkedFromChatId == source }
            assertTrue(copy.isGroup)
            assertNotEquals(core.getChat(source).overrides.scenarioId, copy.overrides.scenarioId)
            assertEquals("原剧情", core.getMemory(copy.id)?.content)
            assertEquals(1L, core.messageCount(source))
        }
    }

    @Test fun crossGroupSearchOpensAnOlderLineAndReturnsToTheOriginalQuery() {
        runBlocking(Dispatchers.IO) {
            repeat(90) { core.appendMessage(id, MessageCandidate("letter-$it", ChatRole.user, "第 $it 封信", createdAt = "2026-10-01")) }
        }
        launch()
        icon("搜索全部会话")
        input().performTextInput("旧码头")
        waitFor("已找到 1 条消息")
        shot("group-search")
        compose.onAllNodesWithText("旧码头", substring = true).onLast().performClick()
        waitFor("1 / 1")
        compose.onAllNodesWithText("今晚的信号", substring = true).onLast().assertIsDisplayed()
        icon("返回搜索结果")
        waitFor("已找到 1 条消息")
        input().assertTextContains("旧码头")
        assertTrue(fake.requests.isEmpty())
    }

    @Test fun pureModeSendsOnlyTheNewInputAsSystemAndReopensWithAnEmptyDraft() {
        launch()
        tap("雾线笔记")
        waitFor("发送消息…")
        icon("会话设置")
        waitFor("纯 AI 模式")
        row("纯 AI 模式")
        waitFor("已开启 · 新输入")
        tap("关闭")
        waitFor("以系统身份推动剧情")
        input().performTextReplacement("灯塔忽然熄灭了。")
        tap("发送")
        waitFor("第 1 次回复")
        waitFor("发送")
        val rows = runBlocking(Dispatchers.IO) { core.pageMessages(source, 10, 0).map { it.selected!! } }
        assertEquals(listOf(ChatRole.assistant, ChatRole.system, ChatRole.assistant), rows.map { it.role })
        assertTrue(rows[1].isSystemInput)
        icon("返回会话列表")
        waitFor("雾线笔记")
        tap("雾线笔记")
        waitFor("以系统身份推动剧情")
        assertEquals("", input().fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        assertEquals(1, fake.requests.size)
    }
}
