package com.simpletavern.app.stage.session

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
import com.simpletavern.app.stage.ledger.LocalDark
import com.simpletavern.app.stage.pages.DefaultConnectionPage
import com.simpletavern.app.ui.LocalCore
import com.simpletavern.core.api.*
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The provider preview resolves real saved settings and request controls without issuing HTTP. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w393dp-h852dp-xhdpi")
class PromptCacheSettingsTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var core: SimpleTavernCore
    private lateinit var chat: ChatSession
    private val at = "2026-12-01T00:00:00Z"
    private val gemini = "gemini_generate_content"
    private val google = "https://generativelanguage.googleapis.com"
    private val model = "gemini-2.5-flash"
    private val openai = "https://api.openai.com/v1"
    private val secret = "only-for-offline-preview"
    private fun <T> io(block: suspend () -> T): T = runBlocking(Dispatchers.IO) { block() }

    @Before fun start() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        io {
            core.onProcessStart()
            core.saveCharacter(CharacterCard("hero", "小澄", createdAt = at, updatedAt = at))
            chat = core.createChat("hero", useOpeningMessage = false)
        }
    }

    private fun waitFor(text: String) = compose.waitUntil(15_000) {
        shadowOf(Looper.getMainLooper()).idle()
        compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }
    private fun row(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()
    private fun tap(text: String) = compose.onNodeWithText(text).performClick()
    private fun shot(name: String) {
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }
    private fun draft(id: String? = null, cache: PromptCacheChoice? = null) = ModelSettings.Draft(
        id, "青山", gemini, google, listOf(model), if (id == null) secret else "", modelsChanged = false, promptCache = cache)
    private fun connection(cache: PromptCacheChoice?, key: String? = null) =
        DefaultConnectionEdit("gpt-5.6", openai, "openai_responses", key = key, promptCache = cache)

    @Test fun presetEditsDriveActualGeminiPlanAndInheritAgain() {
        val id = io {
            core.saveSettingsJson("""{"generationDefaults":{"promptCache":{"mode":"off"}}}""")
            val saved = ModelSettings.save(core, draft())
            core.saveChat(chat.copy(overrides = chat.overrides.copy(presetId = saved)))
            assertEquals("off", core.previewProvider(chat.id).promptCache?.mode)
            saved
        }
        compose.setContent { CompositionLocalProvider(LocalDark provides false) { ModelPanel(core, null, null, {}, {}, {}) } }
        waitFor("编辑")
        tap("编辑")
        waitFor("提示词缓存")
        row("提示词缓存")
        waitFor("显式")
        row("显式")
        row("5 分钟")
        row("加入历史")
        compose.onNodeWithText("提示词缓存").performScrollTo()
        compose.onNodeWithText("加入历史").performScrollTo().assertIsDisplayed()
        shot("cache-gemini")
        tap("保存")
        waitFor("修改已保存")
        io {
            val preview = core.previewProvider(chat.id).promptCache!!
            assertEquals("explicit", preview.mode)
            assertEquals("300s", preview.ttl)
            assertEquals(listOf("system", "tools", "history_tail"), preview.breakpoints)
            val raw = JSONObject(core.getPreset(id).configJson)
            assertEquals(300, raw.getJSONObject("promptCache").getInt("ttl"))
            assertFalse(raw.toString().contains(secret))
            ModelSettings.save(core, draft(id, PromptCacheChoice()))
            assertFalse(JSONObject(core.getPreset(id).configJson).has("promptCache"))
            assertEquals("off", core.previewProvider(chat.id).promptCache?.mode)
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h740dp-xhdpi")
    fun defaultFieldCanUndoThenSaveOnlyTheSelectedRangeAtLargeFont() {
        io { core.saveDefaultConnection(core.defaultConnection(), connection(null, secret)) }
        val visible = mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalDark provides true, LocalCore provides core,
                LocalDensity provides Density(LocalDensity.current.density, 1.45f)) {
                if (visible.value) DefaultConnectionPage(core) { visible.value = false }
            }
        }
        waitFor("提示词缓存")
        row("提示词缓存")
        waitFor("显式")
        row("显式")
        row("按角色")
        row("撤销缓存修改")
        compose.onNodeWithText("保存").assertIsNotEnabled()
        assertNull(io { core.previewProvider(chat.id).promptCache })
        row("隐式")
        row("不指定")
        compose.onNodeWithText("缓存范围", useUnmergedTree = true).performScrollTo()
        compose.onNodeWithText("不指定").performScrollTo().assertIsDisplayed()
        shot("cache-narrow")
        tap("保存")
        compose.waitUntil(15_000) { shadowOf(Looper.getMainLooper()).idle(); !visible.value }
        io {
            val preview = core.previewProvider(chat.id).promptCache!!
            assertEquals("implicit", preview.mode)
            assertNull(preview.cacheKey)
            assertEquals("30m", preview.ttl)
            assertEquals("off", core.defaultConnection().promptCache.value.cacheKey)
        }
    }

    @Test fun changingOnlyCacheSettingsDetectsConflictsAndPreservesUnrelatedFlags() = io {
        val old = core.saveDefaultConnection(core.defaultConnection(), connection(null, secret))
        core.saveGlobalStreaming(false, true)
        val saved = core.saveDefaultConnection(old, connection(PromptCacheChoice("explicit", cacheKey = "per_character")))
        val preview = core.previewProvider(chat.id)
        assertFalse(preview.streaming)
        assertEquals("per_character", preview.promptCache?.cacheKey)
        assertEquals("explicit", preview.promptCache?.mode)
        assertTrue(runCatching { core.saveDefaultConnection(old, connection(PromptCacheChoice("off"))) }
            .exceptionOrNull() is StError.Conflict)
        assertEquals("explicit", core.defaultConnection().promptCache.value.mode)
        core.saveDefaultConnection(saved, connection(PromptCacheChoice()))
        assertNull(core.previewProvider(chat.id).promptCache)
    }

    @Test fun invalidOrUnsupportedOverridesDoNotReplaceThePreset() = io {
        val id = ModelSettings.save(core, draft())
        val before = core.getPreset(id)
        for (choice in listOf(PromptCacheChoice("explicit", "0"), PromptCacheChoice("explicit", "604801"),
            PromptCacheChoice("implicit", "900"), PromptCacheChoice("explicit", cacheKey = "private-material"),
            PromptCacheChoice("explicit", explicitMarkers = true), PromptCacheChoice("invalid"))) {
            val failure = runCatching { ModelSettings.save(core, draft(id, choice)) }.exceptionOrNull()
            assertTrue(failure is StError.Validation)
            assertFalse(failure.toString().contains("private-material"))
            assertEquals(before, core.getPreset(id))
        }
        ModelSettings.save(core, draft(id, PromptCacheChoice("auto")))
        core.saveChat(chat.copy(overrides = chat.overrides.copy(presetId = id)))
        assertEquals("implicit", core.previewProvider(chat.id).promptCache?.mode)
    }

    @Test fun importedNestedAndUnknownCacheFieldsStayIntactUnlessExplicitlyEditable() = io {
        val raw = """{"baseUrl":"$google","protocol":"$gemini","model":"$model","future":{"ok":true},
            "generationConfig":{"promptCache":{"futureMode":true,"cacheKey":"private-material"},"maxTokens":77}}"""
        core.savePreset(ModelPreset("src", "来源", raw, at, at, "rikka_hub:cache", "p"))
        assertTrue(PromptCacheEditor.read(raw).readOnly)
        assertTrue(runCatching { ModelSettings.save(core, draft("src", PromptCacheChoice("off"))) }
            .exceptionOrNull() is StError.Validation)
        ModelSettings.save(core, draft("src"))
        val saved = core.getPreset("src")
        assertEquals("rikka_hub:cache", saved.sourceNamespace)
        assertTrue(JSONObject(saved.configJson).getJSONObject("generationConfig").getJSONObject("promptCache").getBoolean("futureMode"))
        val known = raw.replace(""""futureMode":true,"cacheKey":"private-material"""", """"mode":"implicit"""")
        val changed = JSONObject(PromptCacheEditor.update(known, PromptCacheChoice("explicit", "604800"), model))
        assertEquals(77, changed.getJSONObject("generationConfig").getInt("maxTokens"))
        assertFalse(changed.getJSONObject("generationConfig").has("promptCache"))
        assertTrue(changed.getJSONObject("future").getBoolean("ok"))
        assertEquals(604800, changed.getJSONObject("promptCache").getInt("ttl"))
        assertTrue(PromptCacheEditor.read("""{"cache_control":{"type":"ephemeral"}}""").readOnly)
        assertEquals("1h", PromptCacheEditor.read("""{"anthropicPromptCache":"1h"}""").value.ttl)
    }

    @Test fun providerSpecificInputsAreCheckedAgainstTheActualProtocol() {
        val anthropic = PromptCacheEditor.preview("anthropic_messages", "https://api.anthropic.com", "claude-sonnet-4")
        assertNull(anthropic.problem(PromptCacheChoice("explicit", "1h", listOf("system", "tools", "history_tail"))))
        val proxy = PromptCacheEditor.preview("openai_compatible_chat", "https://proxy.invalid/v1", "gpt-5.6")
        assertNotNull(proxy.problem(PromptCacheChoice("explicit")))
        assertNull(proxy.problem(PromptCacheChoice("best_effort")))
        val dashscope = PromptCacheEditor.preview("openai_compatible_chat", "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus")
        assertNull(dashscope.problem(PromptCacheChoice("best_effort", explicitMarkers = true)))
        assertNotNull(dashscope.problem(PromptCacheChoice("explicit", breakpoints = listOf("system", "tools"))))
    }
}
