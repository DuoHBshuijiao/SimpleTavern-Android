package com.simpletavern.core.api

import android.app.Application
import androidx.room.Room
import com.simpletavern.core.data.*
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.model.*
import com.simpletavern.core.tools.WebSearchService
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class WebSearchSettingsTest {
    private lateinit var db: AppDatabase
    private lateinit var content: ContentRepository
    private lateinit var store: CredentialStore
    private lateinit var resolver: WebSearchResolver
    private lateinit var editor: WebSearchSettings
    private val at = "2026-10-29T00:00:00Z"
    private val secret = "synthetic-key-never-echo"

    @Before fun open() {
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        content = ContentRepository(db)
        store = CredentialStore(app)
        val service = WebSearchService(SearchUsageStore(db, DataOperationGate()))
        resolver = WebSearchResolver(db, store, service)
        editor = WebSearchSettings(db, resolver, store, service)
    }
    @After fun close() = db.close()
    private fun run(block: suspend () -> Unit) = runBlocking(Dispatchers.IO) { withTimeout(12_000) { block() } }
    private fun SearchSettingsSnapshot.edit(provider: String = this.provider, key: String? = null, count: String? = null,
        origin: String? = null, depth: String? = null): SearchSettingsEdit {
        val config = options.getValue(provider)
        return SearchSettingsEdit(provider, options + (provider to config.copy(limit = count ?: config.limit,
            origin = origin ?: config.origin, depth = depth ?: config.depth)), key?.let { mapOf(provider to it) }.orEmpty())
    }

    @Test fun savedKeysStayOutOfJsonAndRotationAndRemovalRetireOnlyDetachedLocalSlots() = run {
        val start = editor.load(null)
        val edit = start.edit(key = secret, count = "0", depth = "advanced")
        val first = editor.save(null, start, edit)
        assertFalse(edit.toString().contains(secret))
        assertFalse(first.toString().contains(secret))
        assertFalse(db.config().getSettings("web_search_v1:global")!!.settingsJson.contains(secret))
        val slot = first.source.value.configuration.tavily!!.credentialId
        assertEquals(secret, store.getSecret(slot))
        assertEquals("tavily", resolver.prepare().provider)
        val rotated = editor.save(null, first, first.edit(key = "new-token"))
        val other = rotated.source.value.configuration.tavily!!.credentialId
        assertNotEquals(slot, other)
        assertNull(store.getSecret(slot))
        assertEquals("new-token", store.getSecret(other))
        assertEquals("0", rotated.options.getValue("tavily").limit)
        val detached = editor.save(null, rotated, rotated.edit(key = ""))
        assertFalse(detached.configured.getValue("tavily"))
        assertNull(store.getSecret(other))
        assertTrue(runCatching { resolver.prepare() }.exceptionOrNull() is StError.Search)
    }

    @Test fun sourceAndAssistantRemainIndependentAndAdvancedParametersSurviveEdits() = run {
        val source = """{"webSearch":{"geminiSearch":"independent","provider":"tavily",
            "tavily":{"credentialId":"legacy","max_results":3,"topic":"news","include_usage":false},
            "brave":{"credentialId":"brave-legacy","country":"GB","count":12}}}"""
        content.saveSettingsJson(source, at)
        content.saveAssistant(AssistantConfig("assistant", source, at, "import:one"))
        store.putSecret("legacy", "inherited-key")
        val global = editor.load(null)
        val before = editor.load("assistant")
        assertTrue(runCatching { editor.save("assistant", global, global.edit(key = secret)) }.exceptionOrNull() is StError.Conflict)
        val changed = editor.save("assistant", before, before.edit(key = secret, depth = "fast", count = "20"))
        val config = changed.source.value.configuration
        assertEquals("independent", config.geminiSearch)
        assertEquals(global.source.value.configuration.brave, config.brave)
        assertTrue(config.tavily!!.parametersJson.contains("news"))
        assertTrue(config.tavily!!.parametersJson.contains("false"))
        assertEquals("legacy", editor.load(null).source.value.configuration.tavily!!.credentialId)
        assertEquals("inherited-key", store.getSecret("legacy"))
        assertEquals("tavily", resolver.prepare("assistant").provider)
        assertEquals(source, content.getSettingsJson())
    }

    @Test fun geminiPreferenceIsScopedAndPreservedWhenOnlyServiceParametersChange() = run {
        content.saveAssistant(AssistantConfig("helper", "{}", at))
        val global = editor.load(null)
        val assistant = editor.load("helper")
        assertEquals("native", assistant.geminiSearch)
        val edit = SearchSettingsEdit("tavily", assistant.options, geminiSearch = "independent")
        val saved = editor.save("helper", assistant, edit)
        assertEquals("independent", editor.load("helper").geminiSearch)
        assertTrue(saved.configured.values.none { it })
        assertEquals(global.source, editor.load(null).source)
        val changed = editor.save("helper", saved, saved.edit("brave", count = "7"))
        assertEquals("independent", changed.geminiSearch)
        val invalid = SearchSettingsEdit("brave", changed.options, geminiSearch = "unknown")
        assertTrue(runCatching { editor.save("helper", changed, invalid) }.exceptionOrNull() is StError.Validation)
        assertEquals(changed.source, editor.load("helper").source)
        val native = editor.save("helper", changed, SearchSettingsEdit("brave", changed.options, geminiSearch = "native"))
        assertEquals("native", native.geminiSearch)
        assertEquals(changed.options, native.options)
        assertEquals(global.source, editor.load(null).source)
    }

    @Test fun anExplicitlySharedLocalCredentialIsUnlinkedButNotErased() = run {
        val start = editor.load(null)
        val saved = editor.save(null, start, start.edit(key = secret))
        val slot = saved.source.value.configuration.tavily!!.credentialId
        content.saveAssistant(AssistantConfig("other", """{"webSearch":{"tavily":{"credentialId":"$slot"}}}""", at))
        editor.save(null, saved, saved.edit(key = ""))
        assertEquals(secret, store.getSecret(slot))
        assertTrue(editor.load("other").configured.getValue("tavily"))
    }

    @Test fun staleFormAndStaleQuotaRejectInPlaceCredentialChanges() = run {
        val start = editor.load(null)
        val saved = editor.save(null, start, start.edit(key = secret))
        val session = editor.account(null, saved)
        assertEquals("tavily", session.provider)
        assertFalse(session.toString().contains(secret))
        store.putSecret(saved.source.value.configuration.tavily!!.credentialId, "rotated-in-another-window")
        assertTrue(runCatching { editor.verifyAccount(null, saved) }.exceptionOrNull() is StError.Conflict)
        assertTrue(runCatching { editor.account(null, saved) }.exceptionOrNull() is StError.Conflict)
        assertTrue(runCatching { editor.save(null, saved, saved.edit(key = "")) }.exceptionOrNull() is StError.Conflict)
        val fresh = editor.load(null)
        val brave = editor.save(null, fresh, fresh.edit("brave", secret, "20"))
        // Brave's adapter explicitly returns unsupported without any outbound request.
        assertEquals(WebSearchAccountState.UNSUPPORTED, editor.account(null, brave).fetch().state)
        assertEquals("brave", resolver.prepare().provider)
    }

    @Test fun changingAnUnconfiguredBochaHostDetachesTheOriginalSlotEvenIfItIsPopulatedLater() = run {
        content.saveSettingsJson("""{"webSearch":{"bocha":{"credentialId":"external-slot"}}}""", at)
        val start = editor.load(null)
        val changed = editor.save(null, start, start.edit("bocha", origin = "https://api.bochaai.com"))
        assertNotEquals("external-slot", changed.source.value.configuration.bocha!!.credentialId)
        store.putSecret("external-slot", "for-original-address-only")
        assertFalse(editor.load(null).configured.getValue("bocha"))
        assertTrue(runCatching { resolver.prepare() }.exceptionOrNull() is StError.Search)
    }

    @Test fun unsupportedParametersAndChangedHostsDoNotDamageWorkingConfiguration() = run {
        val start = editor.load(null)
        val previous = editor.save(null, start, start.edit("bocha", secret, "50"))
        for (edit in listOf(previous.edit("bocha", origin = "https://api.bochaai.com"),
            previous.edit("bocha", secret, origin = "https://not-an-origin.invalid"), previous.edit("bocha", count = "51"),
            previous.edit("brave", secret, "0"), previous.edit("tavily", depth = secret),
            previous.edit("tavily", "bad\nkey"), previous.edit("tavily", count = "21"))) {
            val error = runCatching { editor.save(null, previous, edit) }.exceptionOrNull()
            assertTrue(error is StError.Validation)
            assertFalse(error.toString().contains(secret))
            assertEquals(previous.source, editor.load(null).source)
        }
        val updated = editor.save(null, previous, previous.edit("bocha", "changed-key", "1", "https://api.bochaai.com"))
        assertEquals("https://api.bochaai.com", updated.source.value.configuration.bocha!!.baseUrl)
        assertEquals("bocha", editor.account(null, updated).provider)
    }
}
