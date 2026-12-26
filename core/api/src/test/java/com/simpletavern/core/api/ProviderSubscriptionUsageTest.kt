package com.simpletavern.core.api

import android.app.Application
import androidx.room.Room
import com.simpletavern.core.data.*
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.model.ModelPreset
import com.simpletavern.core.model.StError
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Only synthetic, already stored credentials. No browser, callback, token exchange or account API. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class ProviderSubscriptionUsageTest {
    private lateinit var db: AppDatabase
    private lateinit var content: ContentRepository
    private lateinit var credentials: CredentialStore
    private lateinit var auth: ProviderOAuthService
    private lateinit var subscription: SubscriptionAuthService
    private val requests = AtomicInteger()

    @Before fun open() {
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        content = ContentRepository(db)
        credentials = CredentialStore(app)
        val gate = DataOperationGate()
        val offline = ProviderAuthHttp(OkHttpClient.Builder().addInterceptor {
            requests.incrementAndGet()
            throw java.io.IOException("usage must be local")
        }.build())
        subscription = SubscriptionAuthService(content, credentials, gate, offline)
        auth = ProviderOAuthService(content, CopilotAuthService(content, credentials, gate, offline),
            CodexAuthService(content, credentials, gate, offline), VertexAuthService(content, credentials, gate, ChatRepository(db)),
            subscription)
    }

    @After fun close() {
        db.close()
        assertEquals(0, requests.get())
    }

    private suspend fun preset(id: String, provider: String) {
        val at = "2026-12-20T00:00:00Z"
        val config = buildJsonObject {
            put("providerId", provider)
            put("plan", "untrusted-plan")
            put("manageUrl", "https://example.invalid")
            if (provider == "xai-oauth") putJsonObject("providerParams") { put("client_id", "test-client") }
        }
        content.savePreset(ModelPreset(id, "Test", config.toString(), at, at))
    }

    private fun record(provider: String, scope: String = "openid") = """{
        "provider":"$provider","clientId":"test-client","access":"fixture-access","refresh":"fixture-refresh",
        "expires":1,"scope":"$scope","subject":"fixture-account","email":"fixture@example.invalid"}"""

    private fun checkUsage(result: ProviderSubscriptionUsage, provider: String, loggedIn: Boolean, manage: String?) {
        assertEquals(provider, result.provider)
        assertEquals(if (loggedIn) "unsupported" else "not_logged_in", result.state)
        assertEquals(if (loggedIn) "quota_api_not_documented" else "oauth_login_required", result.errorCode)
        assertEquals(manage, result.manageUrl)
        assertNull(result.plan)
        assertTrue(result.windows.isEmpty())
        Instant.parse(result.checkedAt)
        val payload = Jsonx.encode(result)
        assertFalse("fixture" in payload || "untrusted" in payload || "example.invalid" in payload)
        assertEquals(result, Jsonx.decode<ProviderSubscriptionUsage>(payload))
    }

    @Test fun expiredLoginsStayLocalAndDoNotImplyAnyQuotaOrPlan() = runBlocking(Dispatchers.IO) {
        val links = mapOf("openai-chatgpt" to "https://chatgpt.com/settings/usage", "xai-oauth" to "https://grok.com")
        for ((provider, link) in links) {
            val id = "preset-$provider"
            preset(id, provider)
            credentials.putSecret(id, "fixture-ordinary-key")
            checkUsage(auth.usage(id), provider, false, link)
            val key = SubscriptionAuthService.key(provider, id)
            val raw = record(provider, if (provider == "openai-chatgpt") "openid chatgpt.tokens.use.direct" else "openid")
            credentials.putSecret(key, raw)
            assertTrue(auth.status(id).needsRefresh)
            checkUsage(auth.usage(id), provider, true, link)
            assertEquals(raw, credentials.getOAuthSecret(key))
            credentials.remove(key)
            checkUsage(auth.usage(id), provider, false, link)
        }
    }

    @Test fun changingThePresetDoesNotCarryThePreviousAccountsStatusOrManagementLink() = runBlocking(Dispatchers.IO) {
        val id = "used-by-two-providers"
        preset(id, "openai-chatgpt")
        credentials.putSecret(SubscriptionAuthService.key("openai-chatgpt", id), record("openai-chatgpt"))
        assertEquals(false, auth.status(id).subscriptionAuthorized)
        checkUsage(auth.usage(id), "openai-chatgpt", true, "https://chatgpt.com/settings/usage")
        preset(id, "xai-oauth")
        checkUsage(auth.usage(id), "xai-oauth", false, "https://grok.com")
        assertTrue(runCatching { subscription.usage(id, "openai-chatgpt") }.exceptionOrNull() is StError.Conflict)
        val key = SubscriptionAuthService.key("xai-oauth", id)
        credentials.putSecret(key, record("xai-oauth").replace("test-client", "another-client"))
        checkUsage(auth.usage(id), "xai-oauth", false, "https://grok.com")
        credentials.putSecret(key, record("xai-oauth"))
        checkUsage(auth.usage(id), "xai-oauth", true, "https://grok.com")
    }

    @Test fun otherLoginsAndOrdinaryKeysCannotBorrowTheChatGptManagementPage() = runBlocking(Dispatchers.IO) {
        val id = "non-subscription"
        for (provider in listOf("openai-codex", "github-copilot")) {
            preset(id, provider)
            checkUsage(auth.usage(id), provider, false, null)
        }
        val at = "2026-12-20T00:00:00Z"
        content.savePreset(ModelPreset(id, "Vertex",
            """{"providerId":"google-vertex","googleVertex":{"projectId":"sample-project"}}""", at, at))
        checkUsage(auth.usage(id), "google-vertex", false, null)
        preset(id, "openai")
        assertTrue(runCatching { auth.usage(id) }.exceptionOrNull() is StError.Unsupported)
        assertTrue(runCatching { auth.usage("missing") }.exceptionOrNull() is StError.NotFound)
    }

    @Test fun corruptOrMismatchedRecordsNeverBecomeAUsageReport() = runBlocking(Dispatchers.IO) {
        val id = "mismatched-record"
        preset(id, "xai-oauth")
        val key = SubscriptionAuthService.key("xai-oauth", id)
        for (raw in listOf("fixture-unreadable", record("openai-chatgpt"))) {
            credentials.putSecret(key, raw)
            val error = runCatching { auth.usage(id) }.exceptionOrNull()
            assertTrue(error is StError)
            assertFalse("fixture" in error.toString())
        }
    }
}
