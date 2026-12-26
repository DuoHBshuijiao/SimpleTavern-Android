package com.simpletavern.app.stage.pages

import android.app.Application
import android.os.Looper
import android.os.ResultReceiver
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.CoreDatabaseTest
import com.simpletavern.app.stage.ledger.LocalDark
import com.simpletavern.app.ui.LocalCore
import com.simpletavern.core.api.ForegroundTaskHost
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import com.simpletavern.testing.fakes.FakeLlmServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w380dp-h790dp-xhdpi")
class GraphUpdateTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val fake = FakeLlmServer(port = 0, charsPerSecond = 40_000.0)
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var core: SimpleTavernCore
    private lateinit var chat: ChatSession
    private lateinit var before: GraphSnapshot
    private val at = "2026-11-02T00:00:00Z"

    private fun <T> io(block: suspend () -> T) = runBlocking(Dispatchers.IO) { block() }

    @Before fun setup() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        fake.start()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
    }

    @After fun finish() { fake.stop() }

    private fun mount(model: String = "fake-fast", enabled: Boolean = true) {
        io {
            core.onProcessStart()
            val config = """{"protocol":"openai_compatible_chat","baseUrl":"${fake.baseUrl}","model":"$model"}"""
            core.savePreset(ModelPreset("fixture", "本机图谱测试", config, at, at))
            core.setProviderCredential("fixture", FakeLlmServer.KEY)
            core.saveCharacter(CharacterCard("lin", "林岚", mvuEnabled = true, mvuMode = "directive",
                mvuDirective = "private-directive",
                initialStateTablesJson = """[{"name":"天气","columns":["值"],"rows":[{"field":"早晨","cells":{"值":"晴"}}]}]""",
                createdAt = at, updatedAt = at))
            chat = core.createChat("lin", "港口", useOpeningMessage = false)
            core.saveChat(chat.copy(overrides = chat.overrides.copy(presetId = "fixture")))
            core.appendMessage(chat.id, MessageCandidate("source", ChatRole.assistant, "北岸看见灯塔",
                reasoningContent = "private-thought", toolRecordJson = """{"raw":"private-tool-record"}""",
                extraJson = """{"raw":"private-extension"}""", createdAt = at))
            before = core.loadGraph(chat.id)
            if (!enabled) before = core.saveGraphSettings(before, GraphSettings(false))
            assertNotNull(before.panel.state)
            assertEquals(model, before.panel.model)
        }
        compose.setContent {
            val jobs = rememberCoroutineScope()
            val draft = remember { GraphDraft(core, chat.id, false, jobs, {}, {}).apply { tasks() } }
            CompositionLocalProvider(LocalDark provides false, LocalCore provides core) { GraphPage(draft) }
        }
        waitText("最近任务")
    }

    // Acknowledge only Robolectric's foreground-host handshake. The task, Room and loopback request are real.
    private fun await(done: () -> Boolean) {
        compose.waitUntil(15_000) {
            val intent = shadowOf(app).nextStartedService
            if (intent?.action == ForegroundTaskHost.ACTION_ENSURE_HOST) {
                core.taskHost.promoted("graph-test")
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<ResultReceiver>(ForegroundTaskHost.EXTRA_READY_RECEIVER)
                    ?.send(ForegroundTaskHost.RESULT_READY, null)
            }
            shadowOf(Looper.getMainLooper()).idle()
            done()
        }
    }

    private fun waitText(text: String) = await {
        compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }
    private fun press(label: String) {
        await { compose.onAllNodes(hasText(label) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label).performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
    }
    private fun shot(name: String) {
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }

    private fun checkPrivacy() {
        val text = compose.onRoot(useUnmergedTree = true).printToString(maxDepth = 100)
        for (hidden in listOf("private-", "kg_upsert_entity", "北岸看见灯塔", FakeLlmServer.KEY, fake.baseUrl, "arguments"))
            assertFalse("任务页面暴露了请求或草稿中的字段", text.contains(hidden))
    }

    private fun requestEntity() {
        fake.enqueueStream(
            """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"private-call","type":"function","function":{"name":"kg_upsert_entity","arguments":"{\"name\":\"private-lighthouse\",\"type\":\"地点\"}"}}]}}]}""",
            """{"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""", "[DONE]",
        )
    }

    private fun isolated(status: TaskStatus) {
        val run = io { core.listStateMaintenance(chat.id).single() }
        assertEquals(TaskKind.KG_UPDATE, run.task.kind)
        assertEquals(status, run.task.status)
        assertFalse(run.progress.maintainMvu)
        assertTrue(run.progress.maintainKg)
        assertFalse(run.progress.automatic)
        assertEquals(before.panel.state, io { core.getMvu(chat.id) })
        assertTrue(io { core.listContentRegexRecords(chat.id) }.isEmpty())
        for (request in fake.requests) {
            val tools = request.body.getJSONArray("tools").toString()
            assertTrue("kg_upsert_entity" in tools)
            assertFalse("mvu_" in tools || "regex_" in tools)
            val messages = request.body.getJSONArray("messages").toString()
            assertTrue("北岸看见灯塔" in messages)
            assertFalse("private-directive" in messages || "private-thought" in messages ||
                "private-tool-record" in messages || "private-extension" in messages)
        }
    }

    @Test fun cancelThenConfirmRunsOnlyGraphToolsAndShowsSafeCommittedDetails() {
        mount()
        press("更新图谱")
        waitText("可能产生费用")
        shot("graph-update-confirm")
        press("取消")
        waitText("最近任务")
        assertTrue(fake.requests.isEmpty())
        assertTrue(io { core.listStateMaintenance(chat.id) }.isEmpty())
        requestEntity()
        fake.enqueueStream(
            """{"choices":[{"index":0,"delta":{"content":"private-model-response"}}]}""",
            """{"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""", "[DONE]",
        )
        press("更新图谱")
        press("确认更新")
        press("手动更新图谱 · 已完成")
        waitText("已提交图谱版本")
        waitText("图谱工具")
        checkPrivacy()
        shot("graph-update-done")
        isolated(TaskStatus.SUCCEEDED)
        assertEquals(2, fake.requests.size)
        val graph = io { core.loadGraph(chat.id).graph }
        assertEquals(before.version + 1, graph.version)
        assertEquals("private-lighthouse", graph.entities.single().name)
    }

    @Test fun stoppingRequiresConfirmationAndDiscardsAnAlreadyEditedGraphDraft() {
        mount("fake-hang")
        requestEntity()
        press("更新图谱")
        press("确认更新")
        await { fake.requests.size == 2 }
        waitText("本次更新")
        checkPrivacy()
        press("停止更新")
        waitText("仍可能计费")
        press("取消")
        press("停止更新")
        assertEquals(TaskStatus.RUNNING, io { core.listStateMaintenance(chat.id).single().task.status })
        press("确认停止")
        press("手动更新图谱 · 已停止")
        waitText("草稿未提交")
        waitText("重试")
        checkPrivacy()
        shot("graph-update-stopped")
        isolated(TaskStatus.STOPPED)
        assertEquals(before.graph, io { core.loadGraph(chat.id).graph })
        assertEquals(2, fake.requests.size)
    }

    @Test fun switchedOffGraphCannotSendEvenWithAConnectedStateModel() {
        mount(enabled = false)
        waitText("请先在图谱设置中开启")
        compose.onNodeWithText("更新图谱").assertIsNotEnabled()
        assertTrue(fake.requests.isEmpty())
        assertTrue(io { core.listStateMaintenance(chat.id) }.isEmpty())
    }
}
