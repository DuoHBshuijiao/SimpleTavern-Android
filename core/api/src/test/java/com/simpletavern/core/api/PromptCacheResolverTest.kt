package com.simpletavern.core.api

import android.app.Application
import androidx.room.Room
import com.simpletavern.core.data.*
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Resolve plans only. These tests never construct a generation or a cloud cache operation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class PromptCacheResolverTest {
    private lateinit var db: AppDatabase
    private lateinit var content: ContentRepository
    private lateinit var resolver: ProviderResolver
    private val at = "2026-10-29T00:00:00Z"
    private val chat = ChatSession("chat", "lin", overrides = ChatOverrides(presetId = "p"), createdAt = at, updatedAt = at)

    @Before fun open() {
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        content = ContentRepository(db)
        val credentials = CredentialStore(app)
        val gate = DataOperationGate()
        val oauth = ProviderOAuthService(content, CopilotAuthService(content, credentials, gate),
            CodexAuthService(content, credentials, gate), VertexAuthService(content, credentials, gate, ChatRepository(db)),
            SubscriptionAuthService(content, credentials, gate))
        resolver = ProviderResolver(content, credentials, oauth)
        runBlocking(Dispatchers.IO) { credentials.putSecret("p", "fixture-key") }
    }

    @After fun close() = db.close()

    @Test fun manualGeminiBindingIsRetainedButSuppressedByNonExplicitPolicies() = runBlocking(Dispatchers.IO) {
        val gemini = """{"baseUrl":"https://generativelanguage.googleapis.com/v1beta","model":"gemini-2.5-flash","protocol":"gemini_generate_content"}"""
        content.savePreset(ModelPreset("p", "Gemini", gemini, at, at))
        val manual = GeminiCacheGenerationSelection("manual")
        resolver.selectCache(chat.id, null, manual)
        assertNull(resolver.preview(chat).promptCache)
        assertEquals(manual, resolver.resolve(chat).cachePlan?.selection)
        for (mode in listOf("off", "auto", "implicit", "best_effort", "explicit")) {
            val override = """{"promptCache":{"mode":"$mode"}}"""
            val current = chat.copy(overrides = chat.overrides.copy(paramsJson = override))
            val preview = resolver.preview(current).promptCache!!
            assertEquals(mode, preview.requestedMode)
            assertEquals(if (mode == "auto") "implicit" else mode, preview.mode)
            val resolved = resolver.resolve(current)
            if (mode == "explicit") assertEquals(manual, resolved.cachePlan?.selection)
            else assertNull(resolved.cachePlan)
            assertEquals(manual, resolver.selectedCache(chat.id, null))
        }
        assertEquals(manual, resolver.resolve(chat).cachePlan?.selection)
        assertNull(resolver.resolveTestConnection("p").cachePlan)
    }

    @Test fun dashScopeMarkersReachOnlyTheChosenSessionAndNeverTheConnectionProbe() = runBlocking(Dispatchers.IO) {
        val preset = """{"baseUrl":"https://dashscope.aliyuncs.com/compatible-mode/v1","model":"qwen-plus",
            "protocol":"openai_compatible_chat","promptCache":{"mode":"best_effort","explicitMarkers":true,
            "breakpoints":["system","history_tail"]}}"""
        content.savePreset(ModelPreset("p", "百炼", preset, at, at))
        val resolved = resolver.resolve(chat)
        assertEquals(setOf("system", "history_tail"), resolved.chatCacheBreakpoints)
        assertTrue(resolved.extra.keys.none { "cache" in it.lowercase() })
        assertTrue(resolver.resolveTestConnection("p").chatCacheBreakpoints.isEmpty())
        val disabled = chat.copy(overrides = chat.overrides.copy(paramsJson = """{"promptCache":{"mode":"off"}}"""))
        assertTrue(resolver.resolve(disabled).chatCacheBreakpoints.isEmpty())
        assertEquals("off", resolver.preview(disabled).promptCache?.mode)
    }
}
