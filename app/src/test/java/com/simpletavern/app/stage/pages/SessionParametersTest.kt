package com.simpletavern.app.stage.pages

import android.app.Application
import com.simpletavern.app.CoreDatabaseTest
import android.os.ResultReceiver
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.core.api.ForegroundTaskHost
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import com.simpletavern.testing.fakes.FakeLlmServer
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w360dp-h720dp-xhdpi")
class SessionParametersTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val fake = FakeLlmServer(port = 0, charsPerSecond = 4000.0)
    private lateinit var core: SimpleTavernCore
    private lateinit var id: String
    private val visible = mutableStateOf(true)
    private val at = "2026-11-02T00:00:00Z"
    private fun <T> io(block: suspend () -> T): T = runBlocking(Dispatchers.IO) { block() }

    @Before fun start() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        fake.start()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        io {
            core.onProcessStart()
            val preset = JSONObject().put("protocol", "openai_compatible_chat").put("baseUrl", fake.baseUrl)
                .put("model", "fake-think").put("models", JSONArray(FakeLlmServer.Mode.entries.map { it.model }))
                .put("temperature", .65).put("topP", .8).put("contextSize", 8192)
                .put("generationDefaults", JSONObject().put("maxTokens", 512).put("temperature", .1))
            core.savePreset(ModelPreset("p", "测试模型", preset.toString(), at, at))
            core.setProviderCredential("p", FakeLlmServer.KEY)
            core.saveCharacter(CharacterCard("a", "林岚", createdAt = at, updatedAt = at))
            val chat = core.createChat("a", useOpeningMessage = false)
            core.saveChat(chat.copy(overrides = chat.overrides.copy(presetId = "p")))
            id = chat.id
        }
    }

    @After fun end() = fake.stop()

    private fun open() {
        compose.setContent { if (visible.value) SessionContextPage(core, id) { visible.value = false } }
        compose.waitUntil(12_000) { compose.onAllNodesWithContentDescription("温度").fetchSemanticsNodes().isNotEmpty() }
    }
    private fun edit(label: String, input: String) {
        compose.onNodeWithContentDescription(label).performScrollTo().performTextReplacement(input)
    }
    private fun tap(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()

    // Exercise the application's task, provider and HTTP stack, using only the disposable loopback model.
    private fun request(): JSONObject {
        val sent = CoroutineScope(Dispatchers.IO).async {
            val task = if (core.getChat(id).overrides.assistant == null) core.startGeneration(id, "本轮输入")
                else core.startAssistantGeneration(id, "本轮输入")
            while (!core.getTask(task.id).status.isTerminal) delay(10)
            core.getTask(task.id)
        }
        try {
            compose.waitUntil(20_000) {
                shadowOf(RuntimeEnvironment.getApplication()).nextStartedService?.let { intent ->
                    if (intent.action == ForegroundTaskHost.ACTION_ENSURE_HOST) {
                        core.taskHost.promoted("test-host")
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra<ResultReceiver>(ForegroundTaskHost.EXTRA_READY_RECEIVER)
                            ?.send(ForegroundTaskHost.RESULT_READY, null)
                    }
                }
                sent.isCompleted
            }
            val result = io { sent.await() }
            assertEquals(result.errorMessage, TaskStatus.SUCCEEDED, result.status)
            return fake.requests.single().body
        } finally { sent.cancel() }
    }

    @Test fun savedControlsReachTheRequestAndLocalCutoffsStayOffTheWire() {
        io {
            repeat(7) { index ->
                core.appendMessage(id, MessageCandidate("m$index", if (index % 2 == 0) ChatRole.user else ChatRole.assistant,
                    "之前的消息$index", createdAt = at))
            }
        }
        open()
        compose.onNodeWithText("当前 0.65 · 预设").assertExists()
        edit("温度", "0.25")
        edit("Top P", "0.42")
        edit("最大输出长度", "256")
        tap("128K")
        edit("消息条数上限", "2")
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/session-parameters.png")
        tap("保存")
        compose.waitUntil(10_000) { compose.runOnIdle { !visible.value } }
        val context = io { core.buildContext(id) }
        assertTrue("context_size=128000" in context.truncationNotes)
        assertTrue("context_message_limit=2" in context.truncationNotes)
        val body = request()
        assertEquals(.25, body.getDouble("temperature"), .0001)
        assertEquals(.42, body.getDouble("top_p"), .0001)
        assertEquals(256, body.getInt("max_tokens"))
        assertFalse(body.has("context_size"))
        assertFalse(body.has("context_message_limit"))
        assertTrue(body.getJSONArray("messages").toString().contains("本轮输入"))
        assertFalse(body.getJSONArray("messages").toString().contains("之前的消息0"))
    }

    @Test fun clearRestoresPresetValuesAndPreservesUnrelatedAndNestedSettings() {
        io {
            val chat = core.getChat(id)
            core.saveChat(chat.copy(overrides = chat.overrides.copy(contextMessageLimit = 4,
                paramsJson = """{"model":"fake-think","contextSize":0,"max_completion_tokens":320,
                    "top_p":0.4,"ext":{"keep":true},"generationConfig":{"temperature":1.2,"topP":0.7,"maxOutputTokens":384,"topK":22}}""")))
            val page = SessionContextEditor.read(core, id)
            assertEquals("384", page.original.maxTokens)
            assertEquals("0.7", page.original.topP)
            assertEquals(0, page.original.budget)
            val saved = page.save(core, page.original.inherit()).overrides
            val json = JSONObject(saved.paramsJson!!)
            assertNull(saved.contextMessageLimit)
            assertEquals("fake-think", json.getString("model"))
            assertTrue(json.getJSONObject("ext").getBoolean("keep"))
            assertEquals(22, json.getJSONObject("generationConfig").getInt("topK"))
            assertEquals(1, json.getJSONObject("generationConfig").length())
            assertFalse(json.has("max_completion_tokens"))
            assertFalse(json.has("top_p"))
            assertFalse(json.has("contextSize"))
            val current = SessionContextEditor.read(core, id)
            val profile = current.parameters.profiles.single()
            assertEquals("512 · 预设默认", SessionControl.OUTPUT.effective(current.original, profile))
            assertEquals("8192 · 预设", SessionControl.CONTEXT.effective(current.original, profile))
        }
    }

    @Test fun changesMergeByFieldAndRejectAChangedAliasWithoutPartialWrites() = io {
        val page = SessionContextEditor.read(core, id)
        val chat = core.getChat(id)
        core.saveChat(chat.copy(overrides = chat.overrides.copy(paramsJson = """{"topP":0.48,"unknown":true}""")))
        val saved = page.save(core, page.original.copy(temperature = "0", messageLimit = "0"))
        val values = JSONObject(saved.overrides.paramsJson!!)
        assertEquals(.48, values.getDouble("topP"), .001)
        assertEquals(0, values.getInt("temperature"))
        assertEquals(0, saved.overrides.contextMessageLimit)
        val stale = SessionContextEditor.read(core, id)
        core.saveChat(saved.copy(overrides = saved.overrides.copy(paramsJson = """{"temperature":0,"top_p":0.6}""")))
        val current = core.getChat(id)
        val result = runCatching { stale.save(core, stale.original.copy(topP = "0.5", prompt = "不能一并写入")) }
        assertTrue(result.exceptionOrNull() is StError.Conflict)
        assertEquals(current, core.getChat(id))
    }

    @Test fun invalidNumbersBlockSaveAndDiscardRestoresTheWholeDraft() {
        open()
        edit("温度", "2.3")
        edit("Top P", "NaN")
        edit("最大输出长度", "0")
        edit("上下文总长", "-1")
        edit("消息条数上限", "100000000000")
        compose.onNodeWithText("保存").assertIsNotEnabled()
        tap("清空全部覆盖")
        compose.onNodeWithText("保存").assertIsNotEnabled()
        edit("最大输出长度", "900")
        compose.onNodeWithContentDescription("清空最大输出长度").performScrollTo().performClick()
        compose.onNodeWithText("保存").assertIsNotEnabled()
        edit("上下文总长", "0")
        edit("温度", "0.5")
        compose.onNodeWithText("有未保存的更改").assertExists()
        compose.onNodeWithText("关闭").assertIsDisplayed().performClick()
        compose.runOnIdle { assertTrue("The close button discarded the edited draft without confirmation", visible.value) }
        compose.onNodeWithText("继续编辑").assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription("温度").assertTextContains("0.5")
        compose.onNodeWithContentDescription("上下文总长").assertTextContains("0")
        compose.onNodeWithText("关闭").performClick()
        compose.onNodeWithText("放弃更改").assertIsDisplayed().performClick()
        compose.runOnIdle { assertFalse(visible.value) }
        assertNull(io { core.getChat(id).overrides.paramsJson })
    }

    @Test fun assistantUsesItsOwnDefaultsAndSessionOverridesWithoutBorrowingMainChatState() {
        io {
            val settings = """{"presetId":"p","systemPrompt":"仅助手使用的提示","temperature":0.35,
                "context_size":32768,"contextMessageLimit":8}"""
            core.saveAssistantConfig(AssistantConfig("helper", settings, at))
            id = core.createAssistantChat(AssistantChatBinding("helper")).id
            val page = SessionContextEditor.read(core, id)
            val profile = page.parameters.profiles.single()
            assertEquals("0.35 · 助手", SessionControl.TEMPERATURE.effective(page.original, profile))
            assertEquals("32768 · 助手", SessionControl.CONTEXT.effective(page.original, profile))
            assertEquals("8 · 助手", SessionControl.COUNT.effective(page.original, profile))
            page.save(core, page.original.copy(temperature = "0.55", budget = 0, messageLimit = "0"))
            val preview = core.buildContext(id)
            assertTrue("context_size=0" in preview.truncationNotes)
            assertTrue("context_message_limit=0" in preview.truncationNotes)
            assertTrue(preview.diagnosticRedacted.contains("main_chat_autoinjected=false"))
        }
        assertEquals(.55, request().getDouble("temperature"), .0001)
        io {
            val edited = SessionContextEditor.read(core, id)
            edited.save(core, edited.original.inherit())
            val restored = core.buildContext(id)
            assertTrue("context_size=32768" in restored.truncationNotes)
            assertTrue("context_message_limit=8" in restored.truncationNotes)
            assertEquals("helper", core.getChat(id).overrides.assistant?.assistantId)
        }
    }

    @Test fun groupMemberSamplingWinsWhileTheSessionCanSetSharedOutputAndContext() = io {
        core.saveCharacter(CharacterCard("b", "温屿", createdAt = at, updatedAt = at))
        val group = core.createChat("a", isGroup = true, memberIds = listOf("a", "b"), useOpeningMessage = false)
        core.saveChat(group.copy(overrides = group.overrides.copy(presetId = "p"),
            memberSettings = mapOf("b" to GroupMemberSettings(temperature = .4))))
        val page = SessionContextEditor.read(core, group.id)
        val draft = page.original.copy(temperature = ".7", maxTokens = "900", budget = 0)
        val profiles = page.parameters.profiles
        assertEquals(listOf("0.7 · 会话", "0.4 · 成员"), profiles.map { SessionControl.TEMPERATURE.effective(draft, it) })
        assertTrue(profiles.all { SessionControl.OUTPUT.effective(draft, it) == "900 · 会话" })
        assertTrue(profiles.all { SessionControl.CONTEXT.effective(draft, it) == "不限 · 会话" })
    }
}
