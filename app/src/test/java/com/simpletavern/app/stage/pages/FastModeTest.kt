package com.simpletavern.app.stage.pages

import android.app.Application
import android.os.ResultReceiver
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.CoreDatabaseTest
import com.simpletavern.app.stage.ledger.LocalDark
import com.simpletavern.app.stage.session.CardStats
import com.simpletavern.app.ui.LocalCore
import com.simpletavern.app.ui.Workspace
import com.simpletavern.core.api.*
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
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w360dp-h780dp-xhdpi")
class FastModeTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var core: SimpleTavernCore
    private lateinit var id: String
    private val at = "2026-11-02T00:00:00Z"
    private fun <T> io(block: suspend () -> T): T = runBlocking(Dispatchers.IO) { block() }

    @Before fun start() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        io {
            core.onProcessStart()
            // Local capability resolution only. The one generation test replaces this preset with loopback.
            val settings = """{"baseUrl":"https://api.openai.com/v1","protocol":"openai_compatible_chat","model":"gpt-5.4"}"""
            core.savePreset(ModelPreset("p", "日常", settings, at, at))
            core.setProviderCredential("p", FakeLlmServer.KEY)
            core.saveCharacter(CharacterCard("lin", "林岚", createdAt = at, updatedAt = at))
            val chat = core.createChat("lin", "港口电台", useOpeningMessage = false)
            id = chat.id
            core.saveChat(chat.copy(overrides = chat.overrides.copy(presetId = "p")))
        }
    }

    @After fun resetDisplay() { CardStats.show = CardStats.Show() }

    private fun waitFor(text: String) {
        try {
            compose.waitUntil(12_000) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError("没有等到 $text\n" + compose.onRoot().printToString(), timeout)
        }
    }

    private fun row(label: String) = compose.onNodeWithText(label).performScrollTo().performClick()
    private fun shot(name: String) {
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }

    @Test fun enablingRequiresConfirmationAndCanBeReversedOrInherited() {
        val log = core.httpLog()
        compose.setContent {
            CompositionLocalProvider(LocalDark provides false, LocalCore provides core) {
                SessionPage(core, id, {}, {})
            }
        }
        waitFor("跟随默认 · 关闭")
        row("Fast 模式")
        row("开启 Fast")
        compose.onNodeWithText("确认开启").performScrollTo()
        shot("session-fast")
        row("取消")
        assertNull(io { core.previewProvider(id).fastRequested })
        row("开启 Fast")
        row("确认开启")
        waitFor("已请求 · 可能额外计费")
        assertEquals(true, io { core.previewProvider(id).fastRequested })
        row("关闭 Fast")
        waitFor("此会话关闭")
        assertEquals(false, io { core.previewProvider(id).fastRequested })
        row("跟随默认")
        waitFor("跟随默认 · 关闭")
        assertNull(io { core.previewProvider(id).fastRequested })
        assertEquals(log, core.httpLog())
    }

    @Test fun noPaidOptInForLookalikeModelsOnCustomHostsOrMissingCredentials() {
        io {
            core.removeProviderCredential("p")
            assertFalse(core.fastModeState(id).canEnable)
            core.setProviderCredential("p", FakeLlmServer.KEY)
            val preset = """{"baseUrl":"https://models.example/v1","protocol":"openai_compatible_chat","model":"gpt-5.4"}"""
            core.savePreset(ModelPreset("p", "中转", preset, at, at))
            val state = core.fastModeState(id)
            assertFalse(state.canEnable)
            assertTrue(runCatching { core.setSessionFastMode(state, FastChoice.ON) }.exceptionOrNull() is StError.Unsupported)
            assertNull(core.getChat(id).overrides.paramsJson)
        }
        compose.setContent { androidx.compose.foundation.layout.Column { SessionFastRow(core, id) } }
        waitFor("当前模型或连接不支持")
        compose.onNodeWithText("Fast 模式").performClick()
        compose.onNodeWithText("开启 Fast").assertIsNotEnabled()
    }

    private suspend fun params(raw: String) {
        val chat = core.getChat(id)
        core.saveChat(chat.copy(overrides = chat.overrides.copy(paramsJson = raw)))
    }

    @Test fun staleConfirmationCannotChargeANewModelAndUnrelatedEditsArePreserved() = io {
        val before = core.fastModeState(id)
        params("""{"temperature":0.42,"extension":{"keep":true}}""")
        val on = core.setSessionFastMode(before, FastChoice.ON)
        assertEquals(true, on.enabled)
        val saved = JSONObject(core.getChat(id).overrides.paramsJson!!)
        assertEquals(0.42, saved.getDouble("temperature"), 0.0)
        assertTrue(saved.getJSONObject("extension").getBoolean("keep"))
        core.selectSessionModel(id, "p", null, "low")
        assertEquals(true, core.previewProvider(id).fastRequested)
        val other = core.createChat("lin", useOpeningMessage = false)
        assertNull(core.previewProvider(other.id).fastRequested)
        assertEquals(0.42, JSONObject(other.overrides.paramsJson!!).getDouble("temperature"), 0.0)
        core.selectSessionModel(id, "p", "gpt-5.4-mini", null)
        assertNull(core.previewProvider(id).fastRequested)
        assertTrue(runCatching { core.setSessionFastMode(before, FastChoice.ON) }.exceptionOrNull() is StError.Conflict)
        core.setSessionFastMode(core.fastModeState(id), FastChoice.OFF)
        core.selectSessionModel(id, "p", null, null)
        assertEquals(false, core.previewProvider(id).fastRequested)
    }

    @Test fun groupAvailabilityFollowsOnlyMembersWithoutIndividualSettings() = io {
        core.saveCharacter(CharacterCard("xia", "夏弦", createdAt = at, updatedAt = at))
        val group = core.createChat("lin", "小组", isGroup = true, memberIds = listOf("lin", "xia"))
        val individual = GroupMemberSettings(model = "custom", fastMode = false)
        val chat = group.copy(overrides = group.overrides.copy(presetId = "p"), memberSettings = mapOf("xia" to individual))
        core.saveChat(chat)
        val state = core.fastModeState(group.id)
        assertEquals(1, state.followingMembers)
        assertEquals(1, state.overriddenMembers)
        assertTrue(state.canEnable)
        core.setSessionFastMode(state, FastChoice.ON)
        assertEquals(true, core.previewProvider(group.id, "lin").fastRequested)
        assertEquals(false, core.previewProvider(group.id, "xia").fastRequested)
        core.saveChat(chat.copy(memberSettings = mapOf("xia" to individual.copy(fastMode = null))))
        assertFalse(core.fastModeState(group.id).canEnable)
    }

    @Test fun assistantCanOptOutOfAPaidDefault() = io {
        core.saveAssistantConfig(AssistantConfig("helper", """{"presetId":"p","fastMode":true}""", at))
        val assistant = core.createAssistantChat(AssistantChatBinding("helper"))
        val state = core.fastModeState(assistant.id)
        assertEquals(true, state.inherited)
        assertEquals(false, core.setSessionFastMode(state, FastChoice.OFF).enabled)
        assertEquals(false, core.previewProvider(assistant.id).fastRequested)
        assertNull(core.previewProvider(id).fastRequested)
    }

    private fun request(fake: FakeLlmServer): JSONObject {
        val sent = CoroutineScope(Dispatchers.IO).async {
            val task = core.startGeneration(id, "本轮输入")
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

    @Test fun legacyPriorityReachesLoopbackAndCanBeRemovedForTheNextRequest() {
        val fake = FakeLlmServer(port = 0, charsPerSecond = 4000.0).start()
        try {
            io {
                val preset = JSONObject().put("baseUrl", fake.baseUrl)
                    .put("protocol", "openai_compatible_chat").put("model", "fake-fast")
                core.savePreset(ModelPreset("p", "回环", preset.toString(), at, at))
                params("""{"service_tier":"priority","topP":0.6}""")
                assertTrue(core.previewProvider(id).baseUrl.startsWith("http://127.0.0.1:"))
            }
            assertEquals("priority", request(fake).getString("service_tier"))
            io {
                val usage = CardStats.usageOf(core.pageMessages(id, 10, 0).last().selected!!)!!
                assertTrue(usage.fastRequested)
                assertEquals("Fast 未确认", usage.fastStatus)
                val state = core.fastModeState(id)
                assertEquals(true, state.enabled)
                assertFalse(state.canEnable)
                assertEquals(false, core.setSessionFastMode(state, FastChoice.OFF).enabled)
            }
            val second = request(fake)
            assertEquals(2, fake.requests.size)
            assertFalse(second.has("service_tier"))
            assertEquals(0.6, second.getDouble("top_p"), 0.0)
        } finally { fake.stop() }
    }

    @Test fun usageFollowsTheSelectedCandidateAndExpandsToRawFigures() {
        val show = CardStats.Show(reasoning = false, total = true, cached = true, written = true)
        ReaderPrefs.setStats(compose.activity, show)
        CardStats.show = CardStats.Show()
        ReaderPrefs.load(compose.activity)
        assertEquals(show, CardStats.show)
        fun candidate(key: String, text: String, tier: String, write: Int) =
            MessageCandidate(key, ChatRole.assistant, text, createdAt = at,
                usageJson = """{"outputTokens":231,"totalTokens":12458,"cacheReadInputTokens":10800,
                    "cacheWriteInputTokens":$write,"fastRequested":true,"serviceTier":"$tier"}""")
        io {
            core.appendMessage(id, MessageCandidate("q", ChatRole.user, "昨晚的信号还有记录吗？", createdAt = at))
            core.appendMessage(id, candidate("a", "林岚递来一张旧海图。「零点十七分，西南方向。」", "default", 350))
            core.addCandidate(core.pageMessages(id, 10, 0).last().id,
                candidate("b", "她把收音机的音量调低。「你听，信号又来了。」", "priority", 640), select = false)
        }
        compose.setContent {
            CompositionLocalProvider(LocalDark provides true, LocalCore provides core) { Workspace(core) }
        }
        waitFor("港口电台")
        compose.onNodeWithText("港口电台").performClick()
        waitFor("Fast 未生效")
        compose.onNodeWithText("缓存写 350", substring = true).performClick()
        waitFor("缓存读取 10800")
        compose.onNodeWithText("思考 未报告", substring = true).assertDoesNotExist()
        shot("message-usage")
        compose.onNodeWithContentDescription("下一个版本").performClick()
        waitFor("Fast 已生效")
        compose.onNodeWithText("缓存写 640", substring = true).assertExists()
        compose.onNodeWithText("实际档位 default", substring = true).assertDoesNotExist()
        compose.runOnIdle { ReaderPrefs.setStats(compose.activity, show.copy(fast = false, written = false)) }
        compose.onNodeWithText("Fast 已生效", substring = true).assertDoesNotExist()
        compose.onNodeWithText("缓存写 640", substring = true).assertDoesNotExist()
    }
}
