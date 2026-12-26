package com.simpletavern.app.stage.pages

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.CoreDatabaseTest
import com.simpletavern.app.stage.ledger.LedgerButton
import com.simpletavern.app.stage.ledger.LocalDark
import com.simpletavern.app.ui.LocalCore
import com.simpletavern.core.api.*
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.*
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
class WebSearchSettingsPageTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var core: SimpleTavernCore
    private val secret = "fake-only-search-test"
    private val queries = mutableListOf<String>()
    private fun <T> io(block: suspend () -> T) = runBlocking(Dispatchers.IO) { block() }
    @Before fun start() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        io { core.onProcessStart() }
    }

    private fun status(provider: String) = WebSearchAccountStatus(provider, true, WebSearchAccountState.AVAILABLE,
        checkedAt = "2026-11-01T17:31:00Z", usage = if (provider == "bocha")
            WebSearchAccountUsage("provider_balance", mapOf("remaining" to "17.25"))
        else WebSearchAccountUsage("credits", mapOf("key.usage" to "120", "key.limit" to "500",
            "key.search_usage" to "120", "account.plan_usage" to "875", "account.plan_limit" to "1000",
            "account.extract_usage" to "44"), plan = secret))

    private fun page(dark: Boolean = false, scale: Float = 1f, assistant: String? = null,
        fetch: suspend (String) -> WebSearchAccountStatus = { status(it) }) {
        val visible = mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalDark provides dark, LocalCore provides core,
                LocalDensity provides Density(LocalDensity.current.density, scale)) {
                if (visible.value) WebSearchEditor(core, assistant, { visible.value = false }) { queries += it.provider; fetch(it.provider) }
                else LedgerButton("重新打开搜索服务") { visible.value = true }
            }
        }
        waitFor("第三方搜索服务")
    }
    private fun waitFor(text: String) = compose.waitUntil(14_000) {
        shadowOf(Looper.getMainLooper()).idle()
        compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }
    private fun row(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()
    private fun save() = compose.onNodeWithText("保存").assertIsEnabled().performClick()
    private fun edit(label: String, value: String) = compose.onNodeWithContentDescription(label)
        .performScrollTo().performTextReplacement(value)
    private fun shot(name: String) {
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }
    private fun seed() = io {
        val first = core.loadSearchSettings()
        core.saveSearchSettings(first, SearchSettingsEdit("tavily", first.options,
            mapOf("tavily" to secret, "bocha" to "separate-test-token")))
    }

    @Test fun activeAccountIsFetchedOnlyAfterAnExplicitTapAndNeverMixedWithOtherResults() {
        seed()
        page()
        assertTrue(queries.isEmpty())
        compose.onNodeWithText(secret, substring = true).assertDoesNotExist()
        shot("search-settings")
        row("查询额度")
        waitFor("剩余 380")
        waitFor("账户明细 · 提取 44")
        assertEquals(listOf("tavily"), queries)
        compose.onNodeWithText(secret, substring = true).assertDoesNotExist()
        compose.onNodeWithText("剩余 125", substring = true, useUnmergedTree = true).assertIsDisplayed()
        shot("search-tavily")
        row("博查")
        compose.onNodeWithText("剩余 380", substring = true).assertDoesNotExist()
        compose.onNodeWithText("查询额度").assertDoesNotExist()
        save()
        waitFor("搜索设置已保存")
        row("查询额度")
        waitFor("17.25")
        assertEquals(listOf("tavily", "bocha"), queries)
        row("Brave")
        waitFor("控制台")
        compose.onNodeWithText("17.25", substring = true).assertDoesNotExist()
        compose.onNodeWithText("查询额度").assertDoesNotExist()
        assertEquals(2, queries.size)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h740dp-xhdpi")
    fun narrowAssistantCanSaveAndRemoveItsOwnKeyWithoutTouchingGlobalSearch() {
        seed()
        io { core.saveAssistant(AssistantConfig("chat-helper", "{}", "2026-10-01T00:00:00Z")) }
        page(true, 1.45f, assistant = "chat-helper")
        row("博查")
        row("api.bochaai.com")
        edit("博查 API Key", "bocha-assistant-test")
        edit("结果上限（1–50）", "51")
        save()
        waitFor("1 到 50")
        edit("结果上限（1–50）", "25")
        save()
        waitFor("搜索设置已保存")
        row("查询额度")
        waitFor("17.25")
        compose.onNodeWithText("17.25", useUnmergedTree = true).assertIsDisplayed()
        shot("search-bocha-narrow")
        row("移除密钥")
        row("确认移除")
        save()
        waitFor("搜索设置已保存")
        assertFalse(io { core.loadSearchSettings("chat-helper").configured.getValue("bocha") })
        assertTrue(io { core.loadSearchSettings().configured.getValue("bocha") })
        assertEquals("tavily", io { core.loadSearchSettings().provider })
    }

    @Test fun editingCancelsAnInFlightQuotaReadAndConflictsKeepTypedOptions() {
        val initial = seed()
        val reply = CompletableDeferred<Unit>()
        page { provider -> withContext(NonCancellable) { reply.await(); status(provider) } }
        row("查询额度")
        waitFor("停止查询")
        row("深入")
        reply.complete(Unit)
        edit("结果上限（0–20）", "7")
        compose.onNodeWithText("剩余 380", substring = true).assertDoesNotExist()
        io { core.saveSearchSettings(initial, SearchSettingsEdit("brave", initial.options)) }
        save()
        compose.waitUntil(14_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodesWithText("处理中…").fetchSemanticsNodes().isEmpty()
        }
        shot("search-conflict")
        compose.onNodeWithText("已在别处更改", substring = true, useUnmergedTree = true).assertExists()
        compose.onNodeWithContentDescription("结果上限（0–20）").assertTextEquals("7")
        assertEquals("brave", io { core.loadSearchSettings().provider })
        row("Tavily")
        compose.onNodeWithText("重新读取").performClick()
        compose.onNodeWithText("放弃并读取").performClick()
        waitFor("Brave Subscription Token")
        assertEquals(1, queries.size)
    }

    @Test fun geminiPreferenceSurvivesReopeningWithoutSendingAnythingOrEnablingSearch() {
        val start = seed()
        page()
        waitFor("预设未指定时使用 Google 搜索")
        row("第三方")
        save()
        waitFor("搜索设置已保存")
        compose.onNodeWithText("关闭").performClick()
        compose.onNodeWithText("重新打开搜索服务").performClick()
        waitFor("联网搜索默认关闭。启用后优先使用 Tavily")
        assertEquals("independent", io { core.loadSearchSettings().geminiSearch })
        compose.onNodeWithText("保存").assertIsNotEnabled()
        row("Google 搜索")
        save()
        waitFor("搜索设置已保存")
        val restored = io { core.loadSearchSettings() }
        assertEquals(start.geminiSearch, restored.geminiSearch)
        assertEquals(start.configured, restored.configured)
        assertEquals(start.options, restored.options)
        assertTrue(queries.isEmpty())
    }

    @Test fun aRemoteFailureIsSanitizedAndDoesNotDiscardSettings() {
        seed()
        page { throw IllegalStateException(secret) }
        row("查询额度")
        waitFor("本次查询未完成")
        compose.onNodeWithText(secret, substring = true).assertDoesNotExist()
        assertTrue(io { core.loadSearchSettings().configured.getValue("tavily") })
    }
}
