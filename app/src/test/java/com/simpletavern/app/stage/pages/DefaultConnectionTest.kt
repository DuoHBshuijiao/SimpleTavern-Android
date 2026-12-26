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
import com.simpletavern.core.api.ForegroundTaskHost
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import com.simpletavern.testing.fakes.FakeLlmServer
import kotlinx.coroutines.*
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsProperties
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.stage.ledger.LocalDark
import com.simpletavern.app.stage.session.ModelChoice
import com.simpletavern.app.stage.session.ModelPanel
import com.simpletavern.core.api.DefaultConnectionEdit
import com.simpletavern.app.ui.Workspace
import java.util.concurrent.CopyOnWriteArrayList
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
class DefaultConnectionTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val titles = CopyOnWriteArrayList<String?>()
    private val fake = FakeLlmServer(port = 0, charsPerSecond = 4000.0, onTitleHeader = { titles.add(it) })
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
            core.saveCharacter(CharacterCard("a", "林岚", createdAt = at, updatedAt = at))
            id = core.createChat("a", "电台值班", useOpeningMessage = false).id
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

    private fun waitFor(label: String) {
        try {
            compose.waitUntil(15_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodesWithText(label, substring = true).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (error: ComposeTimeoutException) {
            throw AssertionError("没有找到 $label\n" + compose.onRoot().printToString(), error)
        }
    }
    private fun field(i: Int = 0) = compose.onAllNodes(hasSetTextAction())[i]
    private fun tap(label: String) = compose.onNodeWithText(label).performClick()
    private fun row(label: String) = compose.onNodeWithText(label).performScrollTo().performClick()
    private fun shot(name: String) {
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }
    private fun editor(dark: Boolean = true) {
        compose.setContent {
            CompositionLocalProvider(LocalDark provides dark, LocalCore provides core) {
                if (visible.value) DefaultConnectionPage(core) { visible.value = false }
            }
        }
        waitFor("默认模型")
    }
    private fun edit(model: String = "fake-fast", key: String? = FakeLlmServer.KEY, base: String = fake.baseUrl) =
        DefaultConnectionEdit(model, base, "openai_compatible_chat", listOf("fake-think"), key,
            headers = mapOf("X-Title" to "North"), maxTokenField = "max_completion_tokens")

    @Test fun localDraftProbesOnceAndOnlyBecomesActiveAfterSave() {
        editor(false)
        field(0).performTextReplacement("fake-think")
        field(1).performTextReplacement(fake.baseUrl + "/v1")
        field(2).performTextReplacement(FakeLlmServer.KEY)
        field(2).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        row("测试连接")
        waitFor("已连接")
        assertFalse(io { core.defaultConnection().configured })
        assertEquals(0L, io { core.messageCount(id) })
        assertEquals(1L, io { core.usageSummary() }.eventCount)
        assertEquals("fake-think", fake.requests.single().model)
        assertEquals(1, fake.requests.single().messages.length())
        assertEquals(32, fake.requests.single().body.getInt("max_tokens"))
        row("候选模型")
        field(3).performScrollTo().performTextReplacement("fake-fast\nfake-think\nfake-fast")
        compose.onAllNodesWithText("已连接", substring = true).assertCountEquals(0)
        tap("保存")
        compose.waitUntil(12_000) { !visible.value }
        val saved = io { core.defaultConnection() }
        assertTrue(saved.hasCredential)
        assertEquals(listOf("fake-fast"), saved.candidates)
        assertEquals("fake-think", io { core.previewProvider(id) }.model)
        assertFalse(io { core.getSettingsJson() }.orEmpty().contains(FakeLlmServer.KEY))
        compose.runOnIdle { visible.value = true }
        waitFor("已保存 · 点此替换")
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(2)
        shot("connection")
        assertEquals(1, fake.requests.size)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h680dp-xhdpi")
    fun narrowErrorAndExitPromptKeepTheTypedDraft() {
        editor()
        field().performTextReplacement("fake-fast")
        tap("保存")
        waitFor("请填写 API 基础地址")
        field(1).performTextReplacement(fake.baseUrl)
        tap("关闭")
        tap("继续编辑")
        field(0).assertTextContains("fake-fast")
        row("高级连接")
        row("max_completion_tokens")
        shot("connection-small")
        tap("关闭")
        tap("不保存")
        assertFalse(visible.value)
        assertFalse(io { core.defaultConnection().configured })
        assertTrue(fake.requests.isEmpty())
    }

    @Test fun realProbeAndChatShareHeadersModelAndLengthFieldWithoutSharingMessages() {
        io {
            core.appendMessage(id, MessageCandidate("first", ChatRole.user, "灯塔里的秘密", createdAt = at))
            val expected = core.defaultConnection()
            val test = core.testDefaultConnection(expected, edit())
            assertTrue(test.message, test.success)
            assertFalse(fake.requests.single().messages.toString().contains("灯塔里的秘密"))
            assertFalse(core.defaultConnection().usable)
            core.saveDefaultConnection(expected, edit())
            val chat = core.getChat(id)
            core.saveChat(chat.copy(overrides = chat.overrides.copy(paramsJson = """{"maxTokens":206}""")))
        }
        val request = request()
        assertEquals("fake-fast", request.getString("model"))
        assertEquals(32, fake.requests.first().body.getInt("max_completion_tokens"))
        assertEquals(206, request.getInt("max_completion_tokens"))
        assertFalse(request.has("max_tokens"))
        assertTrue(request.getJSONArray("messages").toString().contains("灯塔里的秘密"))
        assertEquals(listOf("North", "North"), titles.toList())
        assertEquals(2, fake.requests.size)
    }

    @Test fun editsOfLegacyFlatSettingsKeepUnrelatedEditsAndDetectStaleCredentials() = io {
        core.saveSettingsJson("""{"model":"fake-fast","baseUrl":"${fake.baseUrl}","streamEnabled":true,
            "future":{"unknown":3},"modelCandidates":["fake-slow"],"credentialId":"shared"}""")
        core.setProviderCredential("shared", "legacy-key")
        val before = core.defaultConnection()
        assertEquals("fake-fast", before.model)
        assertEquals("shared", before.credentialId)
        core.saveGlobalStreaming(false, true)
        val changed = core.saveDefaultConnection(before, edit("fake-think", null))
        assertEquals("shared", changed.credentialId)
        assertFalse(core.previewProvider(id).streaming)
        val saved = JSONObject(core.getSettingsJson()!!)
        assertFalse(saved.has("llm"))
        assertEquals(3, saved.getJSONObject("future").getInt("unknown"))
        assertTrue(runCatching { core.removeDefaultConnection(before) }.exceptionOrNull() is StError.Conflict)
        core.setProviderCredential("shared", "another-key")
        assertTrue(runCatching { core.saveDefaultConnection(changed, edit()) }.exceptionOrNull() is StError.Conflict)
        assertEquals("another-key", core.getProviderCredential("shared"))
        assertEquals("fake-think", core.previewProvider(id).model)
        Unit
    }

    @Test fun changeOriginRequiresANewCredentialAndFailedTestDoesNotAffectTheOldChat() {
        val other = FakeLlmServer(port = 0).start()
        try {
            io {
                val original = core.saveDefaultConnection(core.defaultConnection(), edit())
                val next = edit("fake-401", key = null, base = other.baseUrl)
                assertTrue(runCatching { core.saveDefaultConnection(original, next) }.exceptionOrNull() is StError.Validation)
                assertTrue(runCatching { core.testDefaultConnection(original, next) }.exceptionOrNull() is StError.Validation)
                assertTrue(other.requests.isEmpty())
                val failed = core.testDefaultConnection(original, edit("fake-401", "other-key", other.baseUrl))
                assertFalse(failed.success)
                assertFalse(failed.toString().contains("other-key"))
                assertEquals(1, other.requests.size)
                assertEquals(original.credentialId, core.defaultConnection().credentialId)
                assertEquals(fake.baseUrl, core.previewProvider(id).baseUrl)
                assertEquals(FakeLlmServer.KEY, core.getProviderCredential(original.credentialId))
                assertFalse(core.getSettingsJson()!!.contains("other-key"))
            }
            assertEquals("fake-fast", request().getString("model"))
            assertEquals(1, fake.requests.size)
        } finally { other.stop() }
    }

    @Test fun explicitRemoveKeyAndConnectionDoNotEraseSharedSlotsOrGlobalPreferences() = io {
        core.saveSettingsJson("""{"llm":{"baseUrl":"${fake.baseUrl}","credentialId":"old-provider","defaultModel":"fake-think",
            "customExtension":{"a":"b"}},"themeId":"rose","streamEnabled":false}""")
        core.setProviderCredential("old-provider", "legacy-api-key")
        val initial = core.defaultConnection()
        val local = core.saveDefaultConnection(initial, edit())
        assertNotEquals(initial.credentialId, local.credentialId)
        assertEquals("legacy-api-key", core.getProviderCredential("old-provider"))
        val cleared = core.saveDefaultConnection(local, edit(key = ""))
        assertFalse(cleared.hasCredential)
        assertFalse(cleared.usable)
        assertFalse(core.hasProviderCredential(local.credentialId))
        val noAuth = core.saveDefaultConnection(cleared, DefaultConnectionEdit(
            "fake-fast", fake.baseUrl, "openai_compatible_chat", key = "", allowUnauthenticated = true))
        assertTrue(noAuth.usable)
        assertTrue(core.testDefaultConnection(noAuth, DefaultConnectionEdit(
            "fake-fast", fake.baseUrl, "openai_compatible_chat", allowUnauthenticated = true)).success)
        assertFalse(core.removeDefaultConnection(noAuth).configured)
        val root = JSONObject(core.getSettingsJson()!!)
        assertEquals("b", root.getJSONObject("llm").getJSONObject("customExtension").getString("a"))
        assertFalse(root.getBoolean("streamEnabled"))
        assertEquals("rose", root.getString("themeId"))
        assertEquals("legacy-api-key", core.getProviderCredential("old-provider"))
        Unit
    }

    @Test fun retiringAKeyDoesNotAllowSavingOrSendingItAsPlainText() = io {
        val start = core.saveDefaultConnection(core.defaultConnection(), edit())
        val original = core.getSettingsJson()
        for (key in listOf("replacement-secret", "")) {
            val invalid = DefaultConnectionEdit("fake-fast", fake.baseUrl, start.protocol,
                headers = mapOf("X-Title" to "example ${FakeLlmServer.KEY}"), key = key,
                allowUnauthenticated = key.isEmpty())
            val save = runCatching { core.saveDefaultConnection(start, invalid) }.exceptionOrNull()
            val probe = runCatching { core.testDefaultConnection(start, invalid) }.exceptionOrNull()
            for (error in listOf(save, probe)) {
                assertTrue(error is StError.Validation)
                assertFalse(error.toString().contains(FakeLlmServer.KEY))
            }
        }
        assertEquals(original, core.getSettingsJson())
        assertEquals(FakeLlmServer.KEY, core.getProviderCredential(start.credentialId))
        assertTrue(fake.requests.isEmpty())
    }

    @Test fun stoppingASlowTestKeepsTheFormWithoutSavingOrRetrying() {
        editor()
        field().performTextReplacement("fake-hang")
        field(1).performTextReplacement(fake.baseUrl)
        field(2).performTextReplacement(FakeLlmServer.KEY)
        row("测试连接")
        waitFor("停止测试")
        compose.waitUntil(10_000) { fake.requests.isNotEmpty() }
        row("停止测试")
        waitFor("测试连接")
        field().assertTextContains("fake-hang")
        assertFalse(io { core.defaultConnection().configured })
        assertEquals(1, fake.requests.size)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h680dp-xhdpi")
    fun searchFindsALateCandidateAndShowsItsConnectionWithoutSending() {
        io {
            core.saveDefaultConnection(core.defaultConnection(), DefaultConnectionEdit(
                "fake-fast", fake.baseUrl, "openai_compatible_chat",
                candidates = List(201) { "local-model-$it" }, key = FakeLlmServer.KEY))
        }
        val choice = mutableStateOf(ModelChoice(null, null, null))
        compose.setContent {
            CompositionLocalProvider(LocalDark provides false, LocalCore provides core) {
                ModelPanel(core, id, choice.value, onChoice = { choice.value = it }, onPresets = {}, onDismiss = {})
            }
        }
        waitFor("默认连接")
        compose.onNodeWithText("local-model-200").assertDoesNotExist()
        field().performTextReplacement("zz-empty")
        waitFor("没有匹配的预设或模型")
        field().performTextReplacement("MODEL-20")
        waitFor("local-model-200")
        compose.onNodeWithText("默认连接").assertIsDisplayed()
        shot("model-search")
        tap("local-model-200")
        compose.waitUntil(10_000) { choice.value.model == "local-model-200" }
        assertEquals("local-model-200", io { core.previewProvider(id) }.model)
        assertEquals("fake-fast", io { core.defaultConnection() }.model)
        assertTrue(fake.requests.isEmpty())
    }

    @Test fun unreadablePreviousOverridesDoNotLeaveAHalfCreatedChat() = io {
        preset(fake.baseUrl)
        val first = core.getChat(id)
        core.saveChat(first.copy(overrides = first.overrides.copy(presetId = "other", paramsJson = "[]")))
        val second = core.createChat("a", "第二场", useOpeningMessage = false)
        assertEquals("other", second.overrides.presetId)
        assertNull(second.overrides.paramsJson)
        assertEquals("[]", core.getChat(id).overrides.paramsJson)
        assertTrue(fake.requests.isEmpty())
    }

    private suspend fun preset(base: String, model: String = "fake-fast") {
        val json = JSONObject().put("model", model).put("baseUrl", base).put("protocol", "openai_compatible_chat")
        core.savePresetWithCredential(ModelPreset("other", "观测站", json.toString(), at, at), null, "remote-key")
    }

    @Test fun unboundGroupMemberFollowsDefaultAndSourceWithoutAPresetNeverFallsThrough() = io {
        core.saveDefaultConnection(core.defaultConnection(), edit("fake-think"))
        preset(fake.baseUrl + "/station")
        core.saveCharacter(CharacterCard("b", "夏弦", createdAt = at, updatedAt = at))
        val group = core.createChat("a", "两位角色", isGroup = true, memberIds = listOf("a", "b"))
        core.saveChat(group.copy(memberSettings = mapOf("b" to GroupMemberSettings(presetId = "other"))))
        assertEquals("fake-think", core.previewProvider(group.id, "a").model)
        assertEquals("fake-fast", core.previewProvider(group.id, "b").model)
        assertEquals("other", core.previewProvider(group.id, "b").credentialId)
        val chat = core.getChat(id)
        core.saveChat(chat.copy(sourceNamespace = "desktop:local"))
        assertTrue(runCatching { core.previewProvider(id) }.exceptionOrNull() is StError.Validation)
        assertTrue(runCatching { core.selectSessionModel(id, null, null, null) }.exceptionOrNull() is StError.Validation)
        assertTrue(fake.requests.isEmpty())
        Unit
    }

    @Test fun switchingModelsTouchesOnlyTheIntendedSessionAndOriginalDraftRemains() {
        val second = FakeLlmServer(port = 0, charsPerSecond = 4000.0).start()
        try {
            io {
                core.saveDefaultConnection(core.defaultConnection(), edit())
                preset(second.baseUrl, "fake-think")
                val chat = core.getChat(id)
                core.saveChat(chat.copy(overrides = chat.overrides.copy(paramsJson =
                    """{"maxTokens":428,"temperature":0.2,"future":"preserve-me"}""")))
                core.selectSessionModel(id, "other", null, null)
                assertEquals(second.baseUrl, core.previewProvider(id).baseUrl)
            }
            val choice = mutableStateOf<ModelChoice?>(ModelChoice("other", null, null))
            compose.setContent {
                CompositionLocalProvider(LocalDark provides true, LocalCore provides core) {
                    ModelPanel(core, id, choice.value, onChoice = { choice.value = it }, onPresets = {}, onDismiss = {})
                }
            }
            waitFor("默认连接")
            waitFor("观测站")
            shot("connection-choices")
            tap("fake-fast")
            compose.waitUntil(12_000) { choice.value?.presetId == null }
            assertNull(choice.value?.model)
            val request = request()
            assertEquals(428, request.getInt("max_completion_tokens"))
            assertEquals("fake-fast", request.getString("model"))
            assertTrue(second.requests.isEmpty())
            assertTrue(io { core.getChat(id) }.overrides.paramsJson!!.contains("preserve-me"))
            io {
                core.selectSessionModel(id, "other", null, null)
                core.saveDefaultConnection(core.defaultConnection(), edit("fake-slow", key = null))
                assertEquals(second.baseUrl, core.previewProvider(id).baseUrl)
            }
            request()
            assertEquals(1, second.requests.size)
            assertEquals(1, fake.requests.size)
        } finally { second.stop() }
    }

    @Test fun assistantUsesTheDefaultUnlessItHasItsOwnPreset() {
        io {
            core.saveDefaultConnection(core.defaultConnection(), edit("fake-think"))
            core.saveAssistantConfig(AssistantConfig("helper", """{"systemPrompt":"电台记录助手"}""", at))
            id = core.createAssistantChat(AssistantChatBinding("helper")).id
        }
        assertEquals("fake-think", request().getString("model"))
        io {
            preset(fake.baseUrl)
            core.saveAssistantConfig(AssistantConfig("helper", """{"presetId":"other","systemPrompt":"电台记录助手"}""", at))
        }
        assertEquals("fake-fast", request().getString("model"))
        assertEquals(2, fake.requests.size)
    }

    @Test fun oldGlobalChoiceDoesNotReplaceANativeDefaultWhenOpeningTheWorkspace() {
        io {
            core.saveDefaultConnection(core.defaultConnection(), edit())
            preset(fake.baseUrl, "fake-think")
        }
        RuntimeEnvironment.getApplication().getSharedPreferences("stage", 0).edit()
            .putString("model_preset", "other").putString("model_name", "fake-think").commit()
        compose.setContent {
            CompositionLocalProvider(LocalDark provides true, LocalCore provides core) { Workspace(core) }
        }
        waitFor("电台值班")
        tap("电台值班")
        waitFor("发送消息…")
        compose.onNodeWithContentDescription("会话模型，fake-fast").assertIsDisplayed()
        assertNull(io { core.getChat(id) }.overrides.presetId)
        assertTrue(fake.requests.isEmpty())
    }
}
