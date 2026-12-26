package com.simpletavern.app.stage.session

import android.app.Application
import android.os.Looper
import android.os.ResultReceiver
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.CoreDatabaseTest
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w393dp-h852dp-xhdpi")
class AdvancedConnectionTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var core: SimpleTavernCore
    private val titles = java.util.concurrent.CopyOnWriteArrayList<String?>()
    private val fake = FakeLlmServer(port = 0, charsPerSecond = 4000.0, onTitleHeader = { titles.add(it) })
    private val at = "2026-12-01T00:00:00Z"
    private val model = "fake-fast"
    private val field = "max_completion_tokens"
    private val chat = "openai_compatible_chat"
    private fun <T> io(block: suspend () -> T): T = runBlocking(Dispatchers.IO) { block() }

    @Before fun start() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        fake.start()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        io { core.onProcessStart() }
    }

    @After fun end() = fake.stop()

    private fun draft(
        id: String? = null, key: String = if (id == null) FakeLlmServer.KEY else "", base: String = fake.baseUrl,
        headers: String? = null, token: String? = null, original: String? = null,
        protocol: String = chat, clear: Boolean = false,
    ) = ModelSettings.Draft(id, "北岸服务", protocol, base, listOf(model), key, headers = headers,
        maxTokenField = token, expectedUpdatedAt = original, clearKey = clear, modelsChanged = false)

    private fun waitFor(text: String) = compose.waitUntil(12_000) {
        shadowOf(Looper.getMainLooper()).idle()
        compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }

    private fun manage(dark: Boolean = false, scale: Float = 1f) {
        compose.setContent {
            CompositionLocalProvider(LocalDark provides dark,
                LocalDensity provides Density(LocalDensity.current.density, scale)) {
                ModelPanel(core, null, null, {}, {}, {})
            }
        }
        waitFor("编辑")
        compose.onNodeWithText("编辑").performClick()
        waitFor("编辑预设")
    }
    private fun tap(text: String) = compose.onNodeWithText(text).performClick()
    private fun row(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()
    private fun edit(label: String, value: String) = compose.onNodeWithContentDescription(label)
        .performScrollTo().performTextReplacement(value)
    private fun shot(name: String) {
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }

    @Test fun publicHeadersRejectAmbiguousValuesAndNeverEchoTheInvalidLine() {
        val value = "synthetic-private-material"
        listOf(value, "Authorization: $value", "X-Title: Bearer $value", "X-Secret: $value",
            "HTTP-Referer: https://a.example?api_key=$value", "Host: $value", "X-Title: one\nx-title: $value",
            "X-Title: $value\u0001", "Cookie: $value", (1..65).joinToString("\n") { "X-$it: $value" },
            "X-Title: " + "A".repeat(16_385)).forEach { bad ->
            val error = assertThrows(StError.Validation::class.java) { ModelSettings.parseHeaders(bad) }
            assertFalse(error.message.contains(value))
        }
        val legacy = JSONObject("""{"headers":{"X-Api-Key":"$value"}}""")
        assertEquals("", ModelSettings.headersText(legacy))
        assertFalse(AdvancedConnection.editable(legacy))
        assertThrows(StError.Validation::class.java) { AdvancedConnection.apply(legacy, "X-Title: Hi", null) }
        assertEquals(value, legacy.getJSONObject("headers").getString("X-Api-Key"))
    }

    @Test fun nestedLegacyFieldsAndProtocolSpecificLimitsKeepTheirNumericValue() {
        val config = JSONObject("""{"max_token_field":"max_tokens","generationConfig":{"max_completion_tokens":200}}""")
        AdvancedConnection.apply(config, null, "max_tokens")
        val params = GenerationParameters.normalize(kotlinx.serialization.json.Json.parseToJsonElement(config.toString())
            as kotlinx.serialization.json.JsonObject)
        val extra = GenerationParameters.extras(params)
        assertEquals("max_tokens", AdvancedConnection.maxTokenField(config))
        assertEquals("200", extra["max_tokens"])
        assertEquals("max_tokens", extra["max_token_field"])
        for ((protocol, name) in listOf(LlmProtocol.OPENAI_COMPATIBLE to "max_tokens",
            LlmProtocol.OPENAI_RESPONSES to "max_output_tokens", LlmProtocol.GEMINI_GENERATE_CONTENT to "maxOutputTokens")) {
            val wire = GenerationParameters.wire(protocol, null, null, extra)
            assertEquals("200", wire[name].toString())
            assertFalse(wire.containsKey(field))
        }
        AdvancedConnection.apply(config, null, "")
        assertEquals("", AdvancedConnection.maxTokenField(config))
        assertThrows(StError.Validation::class.java) { AdvancedConnection.apply(config, null, "maxOutputTokens") }
    }

    @Test fun sourceHeadersKeepCredentialAndModelOverridesWithoutLeakingIntoTheCopy() = io {
        val config = JSONObject("""{
            "protocol":"$chat","model":"$model","baseUrl":"${fake.baseUrl}","sourceProviderId":"shared",
            "customHeaders":[{"name":"X-Title","value":"Old"},{"key":"X-Token","credentialId":"only-source","prefix":"Example "}],
            "models":[{"modelId":"$model","metadata":true}],
            "selectedModel":{"modelId":"$model","headers":{"X-Route":"base"}}
        }""")
        core.savePreset(ModelPreset("a", "导入服务", config.toString(), at, at, "rikka_hub:sample", "source"))
        core.setProviderCredential("shared", FakeLlmServer.KEY)
        core.setProviderCredential("only-source", "hidden")
        assertEquals("X-Title: Old", ModelSettings.headersText(config))
        assertTrue(AdvancedConnection.hasProtectedHeaders(config))
        for (text in listOf("X-ROUTE: override", "X-token: override")) {
            assertTrue(runCatching { ModelSettings.save(core, draft("a", headers = text)) }.exceptionOrNull() is StError.Validation)
        }
        assertTrue(runCatching { ModelSettings.save(core, draft("a", key = "new-key", base = "https://other.invalid")) }
            .exceptionOrNull() is StError.Validation)
        assertEquals(at, core.getPreset("a").updatedAt)
        ModelSettings.save(core, draft("a", headers = "X-Title: SimpleTavern", token = field, original = at))
        val updated = ModelSettings.presets(core).single()
        assertTrue(updated.imported)
        val saved = updated.config
        assertTrue(saved.getJSONArray("models").getJSONObject(0).getBoolean("metadata"))
        assertEquals("only-source", saved.getJSONObject("headers").getJSONObject("X-Token").getString("credentialId"))
        assertEquals("base", saved.getJSONObject("selectedModel").getJSONObject("headers").getString("X-Route"))
        assertEquals("X-Title: SimpleTavern", ModelSettings.headersText(saved))
        assertFalse(saved.toString().contains("hidden"))
        val copy = ModelSettings.copy(core, updated)
        val detached = ModelSettings.presets(core).single { it.id == copy }
        assertFalse(detached.imported)
        assertEquals(copy, detached.credentialId)
        assertFalse(core.hasProviderCredential(copy))
        assertFalse(detached.config.toString().contains("only-source"))
        assertEquals("X-Title: SimpleTavern", ModelSettings.headersText(detached.config))
        assertEquals(FakeLlmServer.KEY, core.getProviderCredential("shared"))
        ModelSettings.save(core, draft("a", key = "only-this-preset", original = updated.updatedAt))
        val rotated = ModelSettings.presets(core).single { it.id == "a" }
        assertNotEquals("shared", rotated.credentialId)
        assertEquals("only-this-preset", core.getProviderCredential(rotated.credentialId))
        assertEquals(FakeLlmServer.KEY, core.getProviderCredential("shared"))
        assertTrue(runCatching { ModelSettings.save(core, draft("a", headers = "X-Title: only-this-preset")) }
            .exceptionOrNull() is StError.Validation)
        assertFalse(core.getPreset("a").configJson.contains("only-this-preset"))
    }

    @Test fun editingAnotherEndpointRequiresFreshCredentialsAndRejectsStaleChanges() = io {
        val original = ModelSettings.save(core, draft())
        val before = core.getPreset(original)
        val next = "https://example.invalid"
        for (edit in listOf(draft(original, base = next), draft(original, protocol = "openai_responses"),
            draft(original, headers = "authorization: wrong"), draft(original, key = "x\nwrong", base = next))) {
            assertTrue(runCatching { ModelSettings.save(core, edit) }.exceptionOrNull() is StError.Validation)
            assertEquals(before, core.getPreset(original))
        }
        ModelSettings.save(core, draft(original, base = next, key = "standalone-key", original = before.updatedAt))
        val changed = ModelSettings.presets(core).single()
        assertNotEquals(original, changed.credentialId)
        assertEquals("standalone-key", core.getProviderCredential(changed.credentialId))
        assertFalse(changed.config.toString().contains("standalone-key"))
        val conflict = runCatching { ModelSettings.save(core, draft(original, key = "ignored-key", original = before.updatedAt)) }
        assertTrue(conflict.exceptionOrNull() is StError.Conflict)
        assertEquals(next, ModelSettings.presets(core).single().baseUrl)
        ModelSettings.save(core, draft(original, base = next, clear = true))
        assertFalse(core.hasProviderCredential(ModelSettings.presets(core).single().credentialId))
        assertTrue(fake.requests.isEmpty())
    }

    @Test fun connectionProbeRespectsGenerationDefaultsAndAnExplicitPresetOverride() = io {
        val defaults = JSONObject().put("maxTokenField", field)
        val config = JSONObject().put("generationDefaults", defaults).put("baseUrl", fake.baseUrl)
            .put("model", model).put("protocol", chat)
        core.savePresetWithCredential(ModelPreset("p", "回环测试", config.toString(), at, at), null, FakeLlmServer.KEY)
        assertTrue(core.testConnection("p").success)
        assertEquals(32, fake.requests.single().body.getInt(field))
        ModelSettings.save(core, draft("p", headers = "X-Title: Gulf", token = "max_tokens"))
        assertTrue(core.testConnection("p").success)
        assertEquals(32, fake.requests.last().body.getInt("max_tokens"))
        assertFalse(fake.requests.last().body.has(field))
        assertEquals("Gulf", titles.last())
        ModelSettings.save(core, draft("p", headers = "", token = ""))
        assertTrue(core.testConnection("p").success)
        assertNull(titles.last())
        assertEquals(32, fake.requests.last().body.getInt(field))
    }

    @Test fun editedHeaderAndMaxCompletionTokensAreActuallySentToTheLoopbackModel() {
        val id = io { ModelSettings.save(core, draft()) }
        manage()
        row("高级连接")
        row(field)
        edit("自定义请求头", "X-Title: Night-Radio")
        compose.onNodeWithText("高级连接").performScrollTo()
        compose.onNodeWithContentDescription("自定义请求头").performScrollTo()
        shot("preset-advanced")
        tap("保存")
        waitFor("修改已保存")
        assertTrue(fake.requests.isEmpty())
        val conversation = io {
            core.saveCharacter(CharacterCard("a", "阿夏", createdAt = at, updatedAt = at))
            val first = core.createChat("a", useOpeningMessage = false)
            core.saveChat(first.copy(overrides = first.overrides.copy(presetId = id, paramsJson = """{"max_tokens":513}""")))
            first.id
        }
        val sent = CoroutineScope(Dispatchers.IO).async {
            val task = core.startGeneration(conversation, "电台在什么位置？")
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
            val body = fake.requests.single().body
            assertEquals(513, body.getInt(field))
            assertFalse(body.has("max_tokens"))
            assertFalse(body.has("maxTokenField"))
            assertFalse(body.has("max_token_field"))
            assertEquals("Night-Radio", titles.single())
        } finally { sent.cancel() }
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h740dp-xhdpi")
    fun largeTextCanRejectThenCorrectAHeaderWithoutSendingOrChangingTheStoredPreset() {
        val id = io { ModelSettings.save(core, draft()) }
        manage(dark = true, scale = 1.55f)
        edit("API 地址", "https://new.invalid")
        compose.onNodeWithContentDescription("API Key").assertTextEquals("")
        row("高级连接")
        edit("自定义请求头", "X-Title: One\nx-title: Two")
        waitFor("名称重复")
        compose.onNodeWithText("名称重复", substring = true, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("保存").assertIsDisplayed()
        shot("preset-narrow")
        edit("自定义请求头", "X-Title: Two")
        tap("保存")
        waitFor("重新填写密钥或明确移除")
        tap("返回")
        waitFor("预设尚未保存")
        tap("放弃修改")
        waitFor("编辑")
        assertEquals(fake.baseUrl, io { ModelSettings.presets(core).single { it.id == id }.baseUrl })
        assertTrue(fake.requests.isEmpty())
    }
}
