package com.simpletavern.app.ui

import android.app.Application
import com.simpletavern.app.CoreDatabaseTest
import android.os.ResultReceiver
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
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
class CompressionPageTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var core: SimpleTavernCore
    private lateinit var id: String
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
            core.saveCharacter(CharacterCard("lin", "林岚", firstMessage = "北窗有一张旧船票。", createdAt = at, updatedAt = at))
            val config = JSONObject().put("protocol", "openai_compatible_chat")
                .put("baseUrl", fake.baseUrl).put("model", "fake-fast")
            core.savePreset(ModelPreset("p", "测试模型", config.toString(), at, at))
            core.setProviderCredential("p", FakeLlmServer.KEY)
            val chat = core.createChat("lin", "雾线笔记")
            id = chat.id
            core.saveChat(chat.copy(overrides = chat.overrides.copy(presetId = "p")))
            for (i in 1..10) {
                val node = core.appendMessage(id, MessageCandidate("c$i", if (i % 2 == 0) ChatRole.assistant else ChatRole.user,
                    "第 $i 页，灯塔的信号。", createdAt = at))
                if (i == 1) core.addCandidate(node.id, MessageCandidate("alt", ChatRole.user, "另一封信", createdAt = at), false)
            }
        }
    }

    @After fun end() = fake.stop()

    private fun waitFor(text: String) {
        compose.waitUntil(15_000) {
            val app = RuntimeEnvironment.getApplication()
            shadowOf(app).nextStartedService?.let { intent ->
                if (intent.action == ForegroundTaskHost.ACTION_ENSURE_HOST) {
                    core.taskHost.promoted("test-host")
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<ResultReceiver>(ForegroundTaskHost.EXTRA_READY_RECEIVER)
                        ?.send(ForegroundTaskHost.RESULT_READY, null)
                }
            }
            compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodesWithText("正在处理…").fetchSemanticsNodes().isEmpty()
        }
    }
    private fun tap(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()
    private fun shot(name: String) {
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }

    private fun open() {
        compose.setContent { CompositionLocalProvider(LocalDark provides true, LocalCore provides core) { Workspace(core) } }
        waitFor("雾线笔记")
        compose.onNodeWithText("雾线笔记").performClick()
        waitFor("发送消息…")
        compose.onNodeWithContentDescription("情景记忆").performClick()
        waitFor("压缩历史")
        tap("压缩历史")
        waitFor("预览范围")
        tap("预览范围")
        waitFor("生成摘要")
        compose.onNodeWithText("5 条").assertExists()
        compose.onNodeWithText("6 条").assertExists()
        assertTrue(fake.requests.isEmpty())
    }

    @Test fun rangePreviewAndEditedBranchPreserveSourceAndReturnToIt() {
        open()
        shot("compression-range")
        tap("生成摘要")
        waitFor("创建新分支")
        assertEquals(1, fake.requests.size)
        shot("compression-review")
        compose.onAllNodes(hasSetTextAction()).onFirst().performTextReplacement("他们循着灯塔的信号寻找船票。")
        tap("重新选范围")
        waitFor("放弃修改")
        tap("取消")
        compose.onNodeWithText("他们循着灯塔的信号寻找船票。").assertExists()
        tap("核对并继续")
        tap("创建并打开分支")
        waitFor("雾线笔记 · 压缩分支")
        waitFor("发送消息…")
        runBlocking(Dispatchers.IO) {
            val child = core.listChats().single { it.id != id }
            assertEquals(11L, core.messageCount(id))
            assertEquals(7L, core.messageCount(child.id))
            assertTrue(core.pageMessages(child.id, 1, 0).single().selected!!.content.contains("寻找船票"))
        }
        compose.onNodeWithContentDescription("返回上一会话").performClick()
        waitFor("雾线笔记")
        waitFor("发送消息…")
        compose.onNodeWithContentDescription("会话设置").performClick()
        waitFor("来源与分支")
        tap("来源与分支")
        waitFor("子分支 · 1")
        shot("lineage")
        tap("雾线笔记 · 压缩分支")
        waitFor("发送消息…")
        compose.onNodeWithContentDescription("会话设置").performClick()
        waitFor("来源与分支")
        tap("来源与分支")
        waitFor("定位原消息")
        tap("雾线笔记")
        waitFor("发送消息…")
        waitFor("第 10 页")
        compose.onNodeWithText("雾线笔记").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-xhdpi")
    fun cancelReplacementThenReopenPreviewWithoutSecondCharge() {
        open()
        tap("生成摘要")
        waitFor("创建新分支")
        tap("替换原会话历史")
        tap("核对并继续")
        waitFor("确认删除并替换")
        shot("compression-confirm")
        tap("取消")
        tap("关闭")
        waitFor("压缩历史")
        tap("压缩历史")
        waitFor("创建新分支")
        assertEquals(1, fake.requests.size)
        assertEquals(11L, runBlocking(Dispatchers.IO) { core.messageCount(id) })
        tap("替换原会话历史")
        tap("核对并继续")
        tap("确认删除并替换")
        waitFor("发送消息…")
        assertEquals(7L, runBlocking(Dispatchers.IO) { core.messageCount(id) })
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(6)
        waitFor("【历史摘要】")
        compose.onNodeWithText("北窗有一张旧船票。").assertDoesNotExist()
    }

    @Test fun selectedPassageIsReplacedWithoutLosingSurroundingDraft() {
        val next = TextFieldValue("一段。再一段。", TextRange(5, 3)).insertQuickMessage("插入")
        assertEquals("一段。插入段。", next.text)
        assertEquals(TextRange(5), next.selection)
        assertEquals("第一段\n\n第二段", TextFieldValue("第一段", TextRange(3)).insertQuickMessage("第二段").text)
    }
}
