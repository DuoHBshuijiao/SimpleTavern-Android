package com.simpletavern.app.stage.pages

import android.app.Application
import com.simpletavern.app.CoreDatabaseTest
import android.os.ResultReceiver
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.runtime.CompositionLocalProvider
import com.simpletavern.app.ui.LocalCore
import kotlinx.coroutines.flow.SharedFlow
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
class GlobalStreamingTest : CoreDatabaseTest() {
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
            return fake.requests.last().body
        } finally { sent.cancel() }
    }

    private fun waitForStatus(status: String) {
        compose.waitUntil(12_000) { compose.onAllNodesWithText(status).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun deltas() = (core.observeGeneration(id) as SharedFlow<StreamEvent>).replayCache
        .filterIsInstance<StreamEvent.Delta>().filter { !it.reasoning && it.text.isNotEmpty() }

    @Test fun settingsToggleChangesTheActualWireAndSurvivesLeavingThePage() {
        compose.setContent {
            CompositionLocalProvider(LocalCore provides core) {
                if (visible.value) SettingsPage({}, { visible.value = false })
            }
        }
        waitForStatus("边生成边显示")
        compose.onNodeWithText("流式传输").assertIsOn().performClick()
        waitForStatus("生成完成后一次显示")
        compose.onNodeWithText("流式传输").assertIsOff()
        compose.runOnIdle { visible.value = false }
        compose.onNodeWithText("流式传输").assertDoesNotExist()
        io {
            assertFalse(core.getSettings().streamEnabled)
            assertFalse(core.previewProvider(id).streaming)
        }
        val single = request()
        assertFalse(single.getBoolean("stream"))
        assertFalse(single.has("stream_options"))
        val first = io { core.pageMessages(id, 100, 0).last().selected!! }
        // The loopback server answers the non-SSE route with one 40-character JSON response.
        assertEquals(40, first.content.length)
        assertEquals(first.content, deltas().single().text)
        assertTrue(first.reasoningContent.isNullOrEmpty())

        compose.runOnIdle { visible.value = true }
        waitForStatus("生成完成后一次显示")
        compose.onNodeWithText("流式传输").assertIsOff().performClick()
        waitForStatus("边生成边显示")
        compose.onNodeWithText("流式传输").assertIsOn()
        io {
            assertTrue(core.getSettings().streamEnabled)
            assertTrue(core.previewProvider(id).streaming)
        }
        val streaming = request()
        assertTrue(streaming.getBoolean("stream"))
        assertTrue(streaming.getJSONObject("stream_options").getBoolean("include_usage"))
        val second = io { core.pageMessages(id, 100, 0).last().selected!! }
        assertTrue(second.content.length > 40)
        assertFalse(second.reasoningContent.isNullOrEmpty())
        assertTrue(deltas().size > 2)
        assertEquals(listOf(false, true), fake.requests.map { it.stream })
    }

    @Test fun desktopFlagWinsAndOnlyNativeStreamKeysAreCanonicalized() {
        val fields = JSONObject("""{
            "stream":true,"streamOutput":true,"streamEnabled":false,
            "generationConfig":{"stream":true,"topK":5},
            "generationDefaults":{"streamOutput":true,"maxTokens":192,"generationConfig":{"stream":true,"temperature":0.2}},
            "llm":{"stream":false,"vendorField":"retained"},"other":{"stream":"protected"}
        }""")
        io {
            core.saveSettingsJson(fields.toString())
            assertFalse(core.globalStreaming())
            assertFalse(core.previewProvider(id).streaming)
            core.saveSettingsJson(fields.put("unrelated", 3).toString())
            assertTrue(core.saveGlobalStreaming(enabled = true, expected = false))
            assertTrue(core.previewProvider(id).streaming)
            val saved = JSONObject(core.getSettingsJson()!!)
            assertTrue(saved.getBoolean("streamEnabled"))
            assertFalse(saved.has("stream"))
            assertFalse(saved.has("streamOutput"))
            assertEquals(3, saved.getInt("unrelated"))
            assertEquals(5, saved.getJSONObject("generationConfig").getInt("topK"))
            assertFalse(saved.getJSONObject("generationConfig").has("stream"))
            val defaults = saved.getJSONObject("generationDefaults")
            assertEquals(192, defaults.getInt("maxTokens"))
            assertFalse(defaults.has("streamOutput"))
            assertEquals(.2, defaults.getJSONObject("generationConfig").getDouble("temperature"), .0001)
            assertFalse(defaults.getJSONObject("generationConfig").has("stream"))
            assertFalse(saved.getJSONObject("llm").getBoolean("stream"))
            assertEquals("retained", saved.getJSONObject("llm").getString("vendorField"))
            assertEquals("protected", saved.getJSONObject("other").getString("stream"))
            val stale = runCatching { core.saveGlobalStreaming(enabled = false, expected = false) }
            assertTrue(stale.exceptionOrNull() is StError.Conflict)
            assertTrue(core.globalStreaming())
            for (legacy in listOf("""{"stream":false}""", """{"streamOutput":false}""",
                """{"generationDefaults":{"generationConfig":{"streamOutput":false}}}""")) {
                core.saveSettingsJson(legacy)
                assertFalse(core.globalStreaming())
                assertFalse(core.previewProvider(id).streaming)
                core.saveGlobalStreaming(enabled = true, expected = false)
                assertTrue(core.previewProvider(id).streaming)
            }
            val chat = core.getChat(id)
            core.saveChat(chat.copy(overrides = chat.overrides.copy(presetId = null)))
            val connection = JSONObject(core.getPreset("p").configJson)
                .put("credentialId", "p").put("streamOutput", false)
            core.saveSettingsJson(JSONObject().put("streamEnabled", true).put("llm", connection).toString())
            assertTrue(core.globalStreaming())
            assertFalse(core.previewProvider(id).streaming)
            // Flat settings double as the connection in legacy backups. Do not apply aliases twice.
            core.saveSettingsJson(connection.put("stream", false).put("streamEnabled", true).toString())
            assertTrue(core.globalStreaming())
            assertTrue(core.previewProvider(id).streaming)
        }
    }

    @Test fun aliasesRespectThePresetAndChatBoundariesInActualRequests() {
        io {
            core.saveGlobalStreaming(enabled = false, expected = true)
            val preset = core.getPreset("p")
            val config = JSONObject(preset.configJson)
            config.getJSONObject("generationDefaults").put("streamOutput", true)
            core.savePreset(preset.copy(configJson = config.toString()))
            assertFalse(core.globalStreaming())
            assertTrue(core.previewProvider(id).streaming)
        }
        assertTrue(request().getBoolean("stream"))
        io {
            val preset = core.getPreset("p")
            val config = JSONObject(preset.configJson).put("streamEnabled", false).put("streamOutput", true)
            core.savePreset(preset.copy(configJson = config.toString()))
            assertFalse(core.previewProvider(id).streaming)
            core.savePreset(preset.copy(configJson = config.put("stream", true).toString()))
            assertTrue(core.previewProvider(id).streaming)
            core.savePreset(preset.copy(configJson = config.put("stream", false).toString()))
            assertFalse(core.previewProvider(id).streaming)
            val chat = core.getChat(id)
            core.saveChat(chat.copy(overrides = chat.overrides.copy(paramsJson = """{"streamOutput":true}""")))
            assertTrue(core.previewProvider(id).streaming)
        }
        assertTrue(request().getBoolean("stream"))
        assertEquals(listOf(true, true), fake.requests.map { it.stream })
    }

    @Test fun importedPresetReadsItsSourceEvenWhenTheNativeDefaultChanges() {
        val namespace = "desktop:g03"
        val source = AssistantConfig("source", """{"streamEnabled":false}""", at, sourceNamespace = namespace)
        val nativeId = id
        io {
            core.saveAssistantConfig(source)
            val imported = core.getPreset("p").copy(id = "import", sourceNamespace = namespace, sourceId = "desktop-preset")
            core.savePreset(imported)
            core.setProviderCredential("import", FakeLlmServer.KEY)
            val chat = core.createChat("a", useOpeningMessage = false)
            core.saveChat(chat.copy(sourceNamespace = namespace, overrides = chat.overrides.copy(presetId = "import")))
            id = chat.id
            assertTrue(core.previewProvider(nativeId).streaming)
            assertFalse(core.previewProvider(id).streaming)
            core.saveGlobalStreaming(enabled = false, expected = true)
            core.saveGlobalStreaming(enabled = true, expected = false)
            assertTrue(core.previewProvider(nativeId).streaming)
            assertFalse(core.previewProvider(id).streaming)
            assertEquals(source, core.getAssistantConfig("source"))
            assertEquals(imported, core.getPreset("import"))
        }
        assertFalse(request().getBoolean("stream"))
    }

    @Test fun assistantWithoutAnOverrideUsesTheSameNativePreference() {
        io {
            core.saveAssistantConfig(AssistantConfig("helper", """{"presetId":"p","systemPrompt":"私人助手"}""", at))
            id = core.createAssistantChat(AssistantChatBinding("helper")).id
            core.saveGlobalStreaming(enabled = false, expected = true)
            assertFalse(core.previewProvider(id).streaming)
        }
        assertFalse(request().getBoolean("stream"))
        io { core.saveGlobalStreaming(enabled = true, expected = false) }
        assertTrue(request().getBoolean("stream"))
    }
}
