package com.simpletavern.core.api

import android.app.Application
import android.os.Looper
import android.os.ResultReceiver
import com.simpletavern.core.data.CredentialStore
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.data.db.AssistantEntity
import com.simpletavern.core.data.db.IdMapEntity
import com.simpletavern.core.llm.ProviderConfig
import com.simpletavern.core.model.*
import com.simpletavern.core.tools.WebSearchService
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import com.simpletavern.testing.fakes.FakeLlmServer
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Loopback model plus an in-process interception of search HTTP. No external DNS, redirects or sockets. */
abstract class WebSearchFixture {
    protected lateinit var core: SimpleTavernCore
    protected lateinit var resolver: WebSearchResolver
    protected val fake = FakeLlmServer(port = 0, charsPerSecond = 40_000.0)
    protected val searches = CopyOnWriteArrayList<String>()
    @Volatile protected var searchStatus = 200
    protected val at = "2026-11-02T00:00:00Z"
    protected val enabled = WebSearchOptions(enabled = true)
    protected val independent = enabled.copy(source = "independent")
    protected val config = WebSearchConfiguration(tavily = WebSearchConnection("test-search"),
        brave = WebSearchConnection("test-brave"))

    @Before fun open() {
        FakeAndroidKeyStore.install()
        for (type in listOf(SimpleTavernCore::class.java, AppDatabase::class.java))
            type.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        fake.start()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        resolver = SimpleTavernCore::class.java.getDeclaredField("searchResolver").apply { isAccessible = true }
            .get(core) as WebSearchResolver
        val service = WebSearchResolver::class.java.getDeclaredField("service").apply { isAccessible = true }
            .get(resolver) as WebSearchService
        val replacement = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = Buffer().also { request.body?.writeTo(it) }.readUtf8()
            searches += request.url.toString() + body
            val json = """{"results":[{"title":"测试资料","url":"https://example.invalid/one","content":"一条模拟结果"}],"usage":{"credits":1}}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(searchStatus).message("fixture")
                .body(json.toResponseBody("application/json".toMediaType())).build()
        }.build()
        val http = WebSearchService::class.java.getDeclaredField("http").apply { isAccessible = true }
        http.set(service, replacement)
        assertSame(replacement, http.get(service))
        scenario {
            core.onProcessStart()
            val credentials = CredentialStore(app)
            credentials.putSecret("test-search", "local-secret-for-tests")
            credentials.putSecret("test-brave", "local-brave-for-tests")
            core.saveCharacter(CharacterCard("one", "甲", createdAt = at, updatedAt = at))
            core.saveCharacter(CharacterCard("two", "乙", createdAt = at, updatedAt = at))
            preset("chat", "openai_compatible_chat", "fake-fast")
            preset("g", "gemini_generate_content", "gemini-2.5-flash", "native")
            preset("a", "anthropic_messages", "claude-test", "native")
            configure(config)
        }
    }

    @After fun close() {
        try {
            if (::core.isInitialized) runBlocking(Dispatchers.IO) {
                try { withTimeout(10_000) { core.scope.coroutineContext.job.cancelAndJoin() } }
                finally { AppDatabase.get(RuntimeEnvironment.getApplication()).close() }
            }
        } finally { fake.stop() }
    }

    protected fun scenario(block: suspend () -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        val job = CoroutineScope(Dispatchers.Default).async { withTimeout(25_000) { block() } }
        while (!job.isCompleted) {
            shadowOf(app).nextStartedService?.takeIf { it.action == ForegroundTaskHost.ACTION_ENSURE_HOST }?.let {
                core.taskHost.promoted("test-host")
                @Suppress("DEPRECATION")
                it.getParcelableExtra<ResultReceiver>(ForegroundTaskHost.EXTRA_READY_RECEIVER)?.send(ForegroundTaskHost.RESULT_READY, null)
            }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(2)
        }
        runBlocking { job.await() }
    }

    protected suspend fun preset(id: String, protocol: String, model: String, source: String? = null,
                                 search: Boolean = true, fetch: Boolean = true) {
        val raw = JSONObject().put("protocol", protocol).put("model", model).put("baseUrl", fake.baseUrl)
            .put("webSearchSearchEnabled", search).put("webSearchFetchEnabled", fetch)
        if (source != null) raw.put("webSearchSource", source)
        core.savePreset(ModelPreset(id, id, raw.toString(), at, at))
        core.setProviderCredential(id, FakeLlmServer.KEY)
    }

    protected suspend fun chat(preset: String, secondPreset: String? = null): ChatSession {
        val initial = if (secondPreset != null) core.createChat("one", isGroup = true, memberIds = listOf("one", "two"))
            else core.createChat("one")
        core.saveChat(initial.copy(overrides = initial.overrides.copy(presetId = preset), groupDelayMs = 0,
            memberSettings = if (secondPreset != null) mapOf("two" to GroupMemberSettings(presetId = secondPreset)) else emptyMap()))
        return core.getChat(initial.id)
    }

    protected suspend fun confirm(chat: ChatSession, options: WebSearchOptions): WebSearchOptions {
        val members = if (chat.isGroup) chat.memberIds else listOf(null)
        return confirmedWebSearch(members.map { core.previewWebSearch(chat.id, it, options) })
    }

    protected suspend fun configure(next: WebSearchConfiguration) {
        core.saveWebSearchConfiguration(next, core.getWebSearchConfiguration().version)
    }

    protected suspend fun conflict(block: suspend () -> Unit) {
        try { block(); fail("Expected stale confirmation to be rejected") } catch (_: StError.Conflict) {}
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class WebSearchRoutingTest : WebSearchFixture() {
    @Test fun explicitGeminiChoiceOverridesNativePresetAndDoesNotAffectOtherSpeakers() = scenario {
        val group = chat("g", "a")
        val byMember = enabled.copy(geminiSearch = "independent")
        val google = core.previewWebSearch(group.id, "one")
        assertEquals("google", google.provider)
        assertEquals("native", google.presetSource)
        assertTrue(google.available && google.viaGateway && !google.canFetch)
        assertEquals("127.0.0.1", google.modelHost)
        val external = core.previewWebSearch(group.id, "one", byMember)
        assertEquals("tavily", external.provider)
        assertTrue(external.available && external.mode == "independent")
        val other = core.previewWebSearch(group.id, "two", byMember)
        assertEquals("anthropic", other.provider)
        assertTrue(other.canSearch && other.canFetch)
        val bound = confirmedWebSearch(listOf(external, other))
        core.validateWebSearch(group.id, bound)
        assertEquals("tavily", core.previewWebSearch(group.id, "two", independent).provider)
        assertTrue(fake.requests.isEmpty() && searches.isEmpty())
    }

    @Test fun officialDeepSeekDefaultsToNativeAfterPreviewOnlyAndRespectsExplicitThirdParty() = scenario {
        val config = """{"protocol":"openai_compatible_chat","model":"deepseek-flash","baseUrl":"https://api.deepseek.com/v1"}"""
        core.savePreset(ModelPreset("deep", "本地预览", config, at, at))
        core.setProviderCredential("deep", FakeLlmServer.KEY)
        val session = chat("deep")
        val model = ProviderConfig("deep", LlmProtocol.OPENAI_COMPATIBLE, "https://api.deepseek.com/v1",
            FakeLlmServer.KEY, "deepseek-flash", presetId = "deep")
        val row = core.previewWebSearch(session.id)
        assertNull(row.presetSource)
        assertEquals("deepseek", row.provider)
        assertTrue(row.available && !row.viaGateway)
        assertTrue(resolver.forGeneration(session, model, confirmedWebSearch(listOf(row))).deepSeek)
        assertEquals("tavily", resolver.forGeneration(session, model, enabled).session?.provider)
        assertEquals("tavily", resolver.forGeneration(session, model, confirm(session, independent)).session?.provider)
        assertTrue(fake.requests.isEmpty() && searches.isEmpty())
    }

    @Test fun existingGeminiIndependentPreferenceOutranksANativePresetUntilExplicitlyChanged() = scenario {
        val session = chat("g")
        configure(config.copy(geminiSearch = "independent"))
        assertEquals("tavily", core.previewWebSearch(session.id).provider)
        assertEquals("google", core.previewWebSearch(session.id, options = enabled.copy(geminiSearch = "native")).provider)
        assertTrue(fake.requests.isEmpty() && searches.isEmpty())
    }

    @Test fun searchAndFetchRequireBothACompatibleToolAndThePresetsPermission() = scenario {
        val query = enabled.copy(fetchEnabled = false)
        val fetch = enabled.copy(searchEnabled = false)
        val a = chat("a")
        val read = core.previewWebSearch(a.id, options = fetch)
        assertTrue(read.available && read.fetchEnabled && !read.searchEnabled)
        val onlySearch = core.previewWebSearch(a.id, options = query)
        assertTrue(onlySearch.available && onlySearch.searchEnabled && !onlySearch.fetchEnabled)
        preset("a", "anthropic_messages", "claude-test", "native", search = false)
        val denied = core.previewWebSearch(a.id, options = query)
        assertFalse(denied.available || denied.presetSearchEnabled)
        assertTrue(denied.reason!!.contains("预设"))
        assertFalse(core.previewWebSearch(a.id, options = independent).available)
        assertFalse(core.previewWebSearch(chat("g").id, options = fetch).available)
        assertFalse(core.previewWebSearch(chat("chat").id, options = enabled.copy(source = "native")).available)
        val ds = ProviderConfig("d", LlmProtocol.OPENAI_COMPATIBLE, "https://api.deepseek.com/v1", "fixture", "deepseek-flash")
        val plan = resolver.forGeneration(chat("chat"), ds, fetch.copy(source = "native"))
        assertTrue(plan.native && plan.deepSeek && plan.fetchEnabled && !plan.searchEnabled)
        assertTrue(fake.requests.isEmpty() && searches.isEmpty())
    }

    @Test fun approvalCannotMoveToAnotherChatModelMemberOrServiceAndNoDraftIsConsumed() = scenario {
        val current = chat("chat")
        val other = chat("chat")
        val options = confirm(current, independent)
        core.validateWebSearch(current.id, options)
        conflict { core.validateWebSearch(other.id, options) }
        conflict { core.startGeneration(other.id, "不得写入", webSearch = options) }
        val picked = current.copy(overrides = current.overrides.copy(presetId = "g"))
        core.saveChat(picked)
        conflict { core.startGeneration(current.id, "切换模型", webSearch = options) }
        core.saveChat(current)
        val group = chat("g", "chat")
        val partial = confirmedWebSearch(listOf(core.previewWebSearch(group.id, "one", independent)))
        conflict { core.startGroupGeneration(group.id, "成员遗漏", GroupGenerationOptions(respectProbability = false), partial) }
        configure(config.copy(provider = "brave"))
        conflict { core.validateWebSearch(current.id, options) }
        conflict { core.startGeneration(current.id, "切换服务", webSearch = options) }
        assertTrue(fake.requests.isEmpty() && searches.isEmpty())
        for (id in listOf(current.id, other.id, group.id))
            assertTrue(core.pageMessages(id, 20, 0).none { it.selected?.role == ChatRole.user })
    }

    @Test fun desktopChatUsesItsImportedSettingsInsteadOfAnUnrelatedAssistant() = scenario {
        val namespace = "simple_tavern:backup"
        val db = AppDatabase.get(RuntimeEnvironment.getApplication())
        db.config().upsertAssistant(AssistantEntity("settings", "{}", at, namespace))
        db.config().upsertAssistant(AssistantEntity("other", "{}", at, namespace))
        val mapping = IdMapEntity("${namespace.length}:$namespace:source_settings", "0::settings", "settings", "source_settings")
        db.imports().upsertIdMap(mapping)
        core.saveCharacter(CharacterCard("role", "导入", createdAt = at, updatedAt = at, sourceNamespace = namespace, sourceId = "actor"))
        core.saveWebSearchConfiguration(config.copy(provider = "brave"), core.getWebSearchConfiguration("settings").version, "settings")
        val initial = core.createChat("role")
        core.saveChat(initial.copy(overrides = initial.overrides.copy(presetId = "chat")))
        val row = core.previewWebSearch(initial.id, options = independent)
        assertTrue(row.reason, row.available)
        assertEquals("settings", row.assistantId)
        assertEquals("brave", row.provider)
        db.imports().upsertIdMap(mapping.copy(targetId = "missing"))
        assertFalse(core.previewWebSearch(initial.id, options = independent).available)
        assertTrue(fake.requests.isEmpty() && searches.isEmpty())
    }

    @Test fun importedGroupScopesAreMappedBySpeakerEvenWhenTheArchiveContainsSeveralAssistants() = scenario {
        val namespace = "rikka_hub:backup"
        val db = AppDatabase.get(RuntimeEnvironment.getApplication())
        // RikkaImport stores archive defaults separately from the per-assistant mappings below.
        db.config().upsertAssistant(AssistantEntity("archive-defaults", "{}", at, namespace))
        db.imports().upsertIdMap(IdMapEntity("${namespace.length}:$namespace:source_settings",
            "0::settings", "archive-defaults", "source_settings"))
        val members = listOf("left", "right")
        for (id in members) {
            val owner = "assistant-$id"
            db.config().upsertAssistant(AssistantEntity(owner, """{"id":"$id","chatDefaults":{}}""", at, namespace))
            db.imports().upsertIdMap(IdMapEntity("${namespace.length}:$namespace:assistant", "0::$id", owner, "assistant"))
            core.saveCharacter(CharacterCard(id, id, createdAt = at, updatedAt = at, sourceNamespace = namespace, sourceId = id))
            val selected = if (id == "left") config else config.copy(provider = "brave")
            core.saveWebSearchConfiguration(selected, core.getWebSearchConfiguration(owner).version, owner)
        }
        val initial = core.createChat("left", isGroup = true, memberIds = members)
        core.saveChat(initial.copy(overrides = initial.overrides.copy(presetId = "chat")))
        val routes = members.map { core.previewWebSearch(initial.id, it, independent) }
        assertEquals(listOf("assistant-left", "assistant-right"), routes.map { it.assistantId })
        assertEquals(listOf("tavily", "brave"), routes.map { it.provider })
        val bound = confirmedWebSearch(routes)
        core.validateWebSearch(initial.id, bound)
        core.saveWebSearchConfiguration(config, core.getWebSearchConfiguration("assistant-right").version, "assistant-right")
        conflict { core.validateWebSearch(initial.id, bound) }
        assertTrue(fake.requests.isEmpty() && searches.isEmpty())
    }

    @Test fun assistantScopeNeverBorrowsGlobalAndNativeIsNotSubstitutedForMissingIndependentKey() = scenario {
        core.saveAssistantConfig(AssistantConfig("private", """{"presetId":"g"}""", at))
        val chat = core.createAssistantChat(AssistantChatBinding("private"))
        val missing = core.previewWebSearch(chat.id, options = independent)
        assertFalse(missing.available)
        assertEquals("private", missing.assistantId)
        assertEquals("independent", missing.mode)
        assertEquals("tavily", missing.provider)
        val version = core.getWebSearchConfiguration("private").version
        core.saveWebSearchConfiguration(config.copy(provider = "brave"), version, "private")
        val local = core.previewWebSearch(chat.id, options = independent)
        assertTrue(local.reason, local.available)
        assertEquals("brave", local.provider)
        assertEquals("google", core.previewWebSearch(chat.id).provider)
        assertFalse(core.previewWebSearch(chat.id, options = independent.copy(assistantId = "other")).available)
        assertTrue(fake.requests.isEmpty() && searches.isEmpty())
    }
}
