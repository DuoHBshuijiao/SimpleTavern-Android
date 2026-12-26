package com.simpletavern.app.stage.pages

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.CoreDatabaseTest
import com.simpletavern.app.stage.ledger.*
import android.content.Intent
import android.view.WindowManager
import androidx.lifecycle.ViewModelProvider
import com.simpletavern.app.ui.Workspace
import com.simpletavern.app.ui.LocalCore
import com.simpletavern.app.stage.session.ModelSettings
import com.simpletavern.core.api.*
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w360dp-h780dp-xhdpi")
class ProviderAccountPageTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun waitFor(text: String) {
        compose.waitUntil(12_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }
    private fun tap(text: String) = compose.onNodeWithText(text).performClick()
    private fun shot(name: String, dialog: Boolean = false) {
        compose.waitForIdle()
        val node = if (dialog) compose.onNode(isDialog()) else compose.onRoot()
        node.captureRoboImage("build/outputs/roborazzi/$name.png")
    }


    private lateinit var core: SimpleTavernCore
    private lateinit var accounts: AccountSessions
    private val at = "2026-11-02T00:00:00Z"
    private fun <T> io(block: suspend () -> T): T = runBlocking(Dispatchers.IO) { block() }
    private fun row(label: String) = compose.onNodeWithText(label).performScrollTo().performClick()
    private fun await(check: () -> Boolean) {
        compose.waitUntil(12_000) { shadowOf(Looper.getMainLooper()).idle(); check() }
    }
    private fun secure() = compose.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0

    @Before fun setup() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        io {
            core.onProcessStart()
            core.saveCharacter(CharacterCard("lin", "林岚", createdAt = at, updatedAt = at))
            core.createChat("lin", "港口电台")
        }
        compose.runOnIdle { accounts = ViewModelProvider(compose.activity)[AccountSessions::class.java] }
    }

    private fun mount(dark: Boolean = false, scale: Float = 1f) {
        compose.setContent {
            CompositionLocalProvider(LocalDark provides dark, LocalCore provides core,
                LocalDensity provides Density(LocalDensity.current.density, scale)) { Workspace(core) }
        }
        waitFor("港口电台")
    }

    private fun manage() {
        compose.onNodeWithContentDescription("设置").performClick()
        waitFor("模型预设")
        row("模型预设")
        waitFor("新建预设")
    }

    private inner class Demo(val kind: AccountKind) : AccountBackend(core) {
        var loggedIn = false
        var allow = true
        var cancelled = false
        var refreshed = 0
        var submitted = false
        var polled = 0
        var completeNow = false
        var quota = true
        private lateinit var preset: String

        override suspend fun status(id: String) = ProviderOAuthStatus(id, kind.id, loggedIn,
            accountId = "private-person@example.org", subscriptionAuthorized = allow)
        override suspend fun refresh(id: String): ProviderOAuthStatus { refreshed++; return status(id) }
        override suspend fun logout(id: String) { loggedIn = false }
        override suspend fun usage(id: String) = ProviderSubscriptionUsage(kind.id,
            if (quota) "available" else "unsupported", at, windows = if (!quota) emptyList() else listOf(
                SubscriptionUsageWindow("sample", "示例窗口", 300, 25.0, 75.0)),
            manageUrl = if (kind == AccountKind.CHATGPT) "https://chatgpt.com/settings/usage" else "https://grok.com")
        override suspend fun browser(id: String): ProviderBrowserLogin {
            preset = id
            return ProviderBrowserLogin("test", id, kind.id,
                if (kind == AccountKind.CODEX) "https://auth.openai.com/oauth/authorize" else "https://auth.openai.com/api/accounts/authorize",
                "http://127.0.0.1:54321/auth/callback", System.currentTimeMillis() + 90_000)
        }
        private fun result(state: String) = ProviderDeviceLogin("test", preset, kind.id, "TEST-ONLY",
            "https://auth.x.ai/device", System.currentTimeMillis() + 90_000, 1, 0, state)
        override suspend fun device(id: String): ProviderDeviceLogin { preset = id; return result("pending") }
        override suspend fun cancel(login: String): ProviderDeviceLogin { cancelled = true; return result("cancelled") }
        override suspend fun complete(login: String, callback: String): ProviderDeviceLogin {
            submitted = callback.endsWith("fake-test")
            loggedIn = submitted
            return result(if (loggedIn) "completed" else "failed")
        }
        override suspend fun poll(login: String): ProviderDeviceLogin {
            polled++
            if (completeNow) loggedIn = true
            return result(if (loggedIn) "completed" else "pending")
        }
    }

    @Test fun accountPresetCanBeCreatedFromSettingsWithoutAnApiKeyAndManagedAfterReopening() {
        mount()
        manage()
        tap("订阅登录")
        waitFor("选择服务")
        shot("account-chooser")
        tap("ChatGPT")
        waitFor("保存并浏览器登录")
        compose.onNodeWithText("API Key", substring = true).assertDoesNotExist()
        shot("account-new")
        compose.onAllNodes(hasSetTextAction())[1].performTextInput("demo-a\ndemo-b")
        tap("保存")
        // The closing editor also contains an account heading and the model input.
        // Wait for the saved preset's action and model summary on the list.
        val account = hasText("账号") and hasClickAction()
        await { compose.onAllNodes(account).fetchSemanticsNodes().size == 1 }
        waitFor("demo-a · demo-b")
        val saved = io { ModelSettings.presets(core).single() }
        assertEquals("openai-chatgpt", saved.config.getString("providerId"))
        assertEquals(listOf("demo-a", "demo-b"), saved.models)
        assertNull(io { core.getProviderCredential(saved.id) })
        compose.onNode(account).performClick()
        waitFor("未登录")
        row("复制一份")
        waitFor("已复制预设")
        tap("关闭")
        waitFor("ChatGPT（副本）")
        assertEquals(2, io { core.listPresets().size })
    }

    @Test fun browserHandoffKeepsOnlyMaskedIdentityInTheUiAndSupportsRevocation() {
        mount()
        val backend = Demo(AccountKind.CHATGPT)
        compose.runOnIdle { accounts.open(backend, backend.kind) }
        row("保存并浏览器登录")
        waitFor("重新打开浏览器")
        val intent = shadowOf(compose.activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("auth.openai.com", intent.data?.host)
        assertTrue(secure())
        assertTrue(backend.polled > 0)
        compose.runOnIdle { backend.completeNow = true }
        waitFor("订阅用量")
        waitFor("剩余 75%")
        assertFalse(secure())
        compose.onNodeWithText("private-person", substring = true).assertDoesNotExist()
        row("刷新授权")
        waitFor("已刷新登录状态")
        assertEquals(1, backend.refreshed)
        row("管理订阅")
        assertEquals("https://chatgpt.com/settings/usage", shadowOf(compose.activity).nextStartedActivity.dataString)
        row("退出登录")
        tap("确认退出")
        waitFor("已退出当前预设")
        compose.onNodeWithText("订阅用量").assertDoesNotExist()
        assertFalse(backend.loggedIn)
        assertEquals(1, io { core.listPresets().size })
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-xhdpi")
    fun narrowDeviceCodeReturnsToSamePresetAndDoesNotOpenTheBrowserUntilAsked() {
        mount(dark = true, scale = 1.45f)
        val backend = Demo(AccountKind.GROK)
        compose.runOnIdle { accounts.open(backend, backend.kind) }
        row("保存并设备码登录")
        waitFor("TEST-ONLY")
        assertTrue(secure())
        assertNull(shadowOf(compose.activity).nextStartedActivity)
        row("打开授权页")
        assertEquals("https://auth.x.ai/device", shadowOf(compose.activity).nextStartedActivity.dataString)
        row("取消登录")
        await { backend.cancelled && accounts.editor?.busy == false }
        waitFor("设备码登录")
        compose.onNodeWithText("example.org", substring = true).assertDoesNotExist()
        assertFalse(secure())
        assertEquals(1, io { core.listPresets().size })
        shot("account-narrow")
        backend.quota = false
        backend.completeNow = true
        row("设备码登录")
        waitFor("暂不提供可核实")
        compose.onNodeWithText("暂不提供可核实", substring = true).performScrollTo()
        shot("account-usage-dark")
        assertEquals(1, io { core.listPresets().size })
    }

    @Test @Config(qualifiers = "zh-rCN-w780dp-h360dp-land-xhdpi")
    fun legacyBrowserCallbackIsNeverRetainedInThePresetOrRenderedAfterCompletion() {
        mount()
        val backend = Demo(AccountKind.CODEX)
        backend.quota = false
        compose.runOnIdle { accounts.open(backend, backend.kind) }
        row("保存并浏览器登录")
        waitFor("回调地址")
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("http://localhost:1455/auth/callback?code=fake-test")
        row("提交回调")
        waitFor("订阅用量")
        assertTrue(backend.submitted)
        assertFalse(secure())
        compose.onNodeWithText("fake-test", substring = true).assertDoesNotExist()
        assertFalse(io { core.listPresets().single().configJson }.contains("fake-test"))
        row("退出登录")
        compose.onNodeWithText("确认退出").performScrollTo()
        shot("account-signout-land")
        tap("取消")
        assertTrue(backend.loggedIn)
    }

    @Test fun unsignedModelLeavesExistingChoiceAndUnsentDraftAlone() {
        val preset = io {
            AccountBackend(core).save(AccountKind.CHATGPT, null, AccountFields("夜间观察", "demo-model"))
        }
        mount()
        tap("港口电台")
        waitFor("发送消息…")
        compose.onNode(hasSetTextAction()).performTextInput("未寄出的记录")
        tap("选择模型")
        waitFor("demo-model")
        waitFor("ChatGPT · 未登录")
        shot("account-session")
        tap("demo-model")
        waitFor("账号与模型")
        assertEquals(preset.id, accounts.editor?.saved?.id)
        tap("关闭")
        waitFor("会话模型")
        tap("完成")
        waitFor("未寄出的记录")
        compose.onNodeWithText("选择模型").assertExists()
    }

    @Test fun catalogAccountSavesOnlyItsOwnFieldsAndLeavesTheUnrelatedKeyDraftOpen() {
        mount()
        manage()
        tap("新建预设")
        waitFor("从供应商目录选")
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("未保存的独立连接")
        row("从供应商目录选…")
        waitFor("搜索供应商")
        compose.onAllNodes(hasSetTextAction())[0].performTextInput("ChatGPT")
        row("ChatGPT 订阅（官方登录）")
        waitFor("保存并浏览器登录")
        compose.onNodeWithText("未保存的独立连接").assertDoesNotExist()
        tap("保存")
        waitFor("未保存的独立连接")
        val account = io { core.listPresets().single() }
        assertEquals("ChatGPT", account.name)
        assertFalse(account.configJson.contains("未保存的独立连接"))
        // Both the sign-in method and the separate key field must still be in the draft.
        compose.onAllNodesWithText("API Key").assertCountEquals(2)
    }

    @Test fun returningFromBrowserResumesTheSameAttemptWithoutOpeningAnotherTab() {
        mount()
        val backend = Demo(AccountKind.CHATGPT)
        compose.runOnIdle { accounts.open(backend, backend.kind) }
        row("保存并浏览器登录")
        await { backend.polled > 0 }
        assertNotNull(shadowOf(compose.activity).nextStartedActivity)
        val attempt = accounts.editor!!.pending
        val activity = compose.activityRule.scenario
        activity.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
        val polled = backend.polled
        backend.completeNow = true
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(8))
        assertEquals(polled, backend.polled)
        assertSame(attempt, accounts.editor!!.pending)
        activity.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        waitFor("订阅用量")
        assertNull(shadowOf(compose.activity).nextStartedActivity)
        assertFalse(secure())
        assertEquals(1, io { core.listPresets().size })
    }

    @Test fun copilotCanPersistAndReopenTheSelectedProtocolWithoutCredentials() {
        mount()
        compose.runOnIdle { accounts.open(AccountBackend(core), AccountKind.COPILOT) }
        waitFor("请求协议")
        row("请求协议")
        row("Claude Messages")
        compose.onAllNodes(hasSetTextAction())[1].performTextInput("claude-fixture")
        tap("保存")
        await { accounts.editor == null }
        val first = io { ModelSettings.presets(core).single() }
        assertEquals("anthropic_messages", first.protocol)
        assertEquals(AccountKind.COPILOT.base, first.baseUrl)
        compose.runOnIdle { accounts.open(AccountBackend(core), first.account, first) }
        await { accounts.editor?.busy == false }
        row("请求协议")
        row("自动选择")
        shot("account-copilot")
        tap("保存")
        await { accounts.editor == null }
        val second = io { ModelSettings.presets(core).single() }
        assertEquals("auto", second.protocol)
        assertEquals(first.models, second.models)
        assertEquals(first.id, second.id)
        assertEquals(first.account, second.account)
        assertNull(io { core.getProviderCredential(second.id) })
    }
}
