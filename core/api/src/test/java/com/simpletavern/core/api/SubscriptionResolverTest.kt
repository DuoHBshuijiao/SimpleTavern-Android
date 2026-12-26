package com.simpletavern.core.api

import android.app.Application
import androidx.room.Room
import com.simpletavern.core.data.*
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class SubscriptionResolverTest {
    private lateinit var db: AppDatabase
    private lateinit var content: ContentRepository
    private lateinit var credentials: CredentialStore
    private lateinit var resolver: ProviderResolver
    private val requests = AtomicInteger()
    private val at = "2026-12-20T00:00:00Z"
    private val expires = System.currentTimeMillis() + 3_600_000
    private val chat = ChatSession("chat", "lin", overrides = ChatOverrides(presetId = "p"), createdAt = at, updatedAt = at)

    @Before fun open() {
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        content = ContentRepository(db)
        credentials = CredentialStore(app)
        val gate = DataOperationGate()
        val offline = ProviderAuthHttp(OkHttpClient.Builder().addInterceptor {
            requests.incrementAndGet()
            throw java.io.IOException("test may not contact any provider")
        }.build())
        val oauth = ProviderOAuthService(content, CopilotAuthService(content, credentials, gate, offline),
            CodexAuthService(content, credentials, gate, offline), VertexAuthService(content, credentials, gate, ChatRepository(db)),
            SubscriptionAuthService(content, credentials, gate, offline))
        resolver = ProviderResolver(content, credentials, oauth)
    }

    @After fun close() {
        db.close()
        assertEquals(0, requests.get())
    }

    private suspend fun preset(provider: String, options: String = "") {
        val config = """{"providerId":"$provider","model":"same-model","stream":false$options}"""
        content.savePreset(ModelPreset("p", "Test", config, at, at))
    }

    private suspend fun subscription(provider: String, scope: String, loginScope: String? = null) {
        val raw = """{"provider":"$provider","clientId":"test-client","access":"fixture-access","refresh":"fixture-refresh",
            "expires":$expires,"scope":"$scope","subject":"fixture-account","idToken":"fixture-id",
            "loginScope":${kotlinx.serialization.json.JsonPrimitive(loginScope)}}"""
        credentials.putSecret(SubscriptionAuthService.key(provider, "p"), raw)
    }

    @Test fun chatgptRequiresPlanPermissionForPreviewGenerationAndDirectoryAndNeverUsesOrdinaryKey() = runBlocking(Dispatchers.IO) {
        val id = "openai-chatgpt"
        preset(id, ""","protocolVariant":"chatgpt_subscription"""")
        credentials.putSecret("p", "fixture-ordinary")
        repeat(2) { step ->
            if (step == 1) subscription(id, "openid")
            assertFalse(resolver.preview(chat).hasCredential)
            assertTrue(runCatching { resolver.resolve(chat) }.exceptionOrNull() is StError.Validation)
            assertTrue(runCatching { resolver.resolveModelListing("p") }.exceptionOrNull() is StError.Validation)
        }
        subscription(id, "openid chatgpt.tokens.use.direct")
        val preview = resolver.preview(chat)
        assertTrue(preview.hasCredential)
        assertEquals("oauth_pkce", preview.authStyle)
        assertFalse("fixture-" in preview.toString())
        for (resolved in listOf(resolver.resolve(chat), resolver.resolveTestConnection("p"), resolver.resolveModelListing("p"))) {
            assertTrue(resolved.chatgptSubscription && !resolved.codexBackend)
            assertEquals("https://api.openai.com/v1", resolved.baseUrl)
            assertEquals(LlmProtocol.OPENAI_RESPONSES, resolved.protocol)
            assertEquals("fixture-access", resolved.apiKey)
            assertEquals("Bearer fixture-access", resolved.httpOptions.requestHeaders(resolved.protocol, resolved.apiKey)["authorization"])
            assertFalse("fixture-" in resolved.redact("fixture-access fixture-refresh fixture-id"))
        }
        assertFalse(resolver.resolve(chat).streaming)
    }

    @Test fun oldAndNewLoginsSeparateRoutesAndDoNotBorrowCustomHeaders() = runBlocking(Dispatchers.IO) {
        val id = "openai-chatgpt"
        val permission = "openid chatgpt.tokens.use.direct"
        val options = ""","headers":{"openai-project":"old-project"},
            "selectedModel":{"modelId":"same-model","headers":{"x-unused":{"credentialId":"old-reference"}}}"""
        preset(id, options)
        subscription(id, permission)
        val old = resolver.resolve(chat)
        assertNotNull(old.subscriptionScope)
        assertNotEquals(old.subscriptionScope, resolver.resolve(chat).subscriptionScope)
        val first = java.util.UUID.randomUUID().toString()
        subscription(id, permission, first)
        val overridden = chat.copy(overrides = chat.overrides.copy(paramsJson = """{"headers":{"openai-organization":"old-org"}}"""))
        for (resolved in listOf(resolver.resolve(overridden), resolver.resolveTestConnection("p"), resolver.resolveModelListing("p"))) {
            assertEquals(first, resolved.subscriptionScope)
            assertFalse(first in resolved.toString())
            assertTrue(resolved.httpOptions.headers.isEmpty())
        }
        assertFalse(first in resolver.preview(chat).toString())
        val next = java.util.UUID.randomUUID().toString()
        subscription(id, permission, next)
        assertEquals(next, resolver.resolve(chat).subscriptionScope)
        preset(id, ""","headers":{"Authorization":{"credentialId":"ordinary"}}""")
        assertTrue(runCatching { resolver.resolve(chat) }.exceptionOrNull() is StError.Validation)

        preset("openai", ""","baseUrl":"https://api.openai.com/v1","headers":{"openai-project":"ordinary-project"}""")
        credentials.putSecret("p", "fixture-ordinary")
        val ordinary = resolver.resolve(chat)
        assertNull(ordinary.subscriptionScope)
        assertEquals("ordinary-project", ordinary.httpOptions.headers["openai-project"])
    }

    @Test fun changingToXaiRequiresItsOwnLoginAndKeepsPlainResponses() = runBlocking(Dispatchers.IO) {
        preset("openai-chatgpt")
        subscription("openai-chatgpt", "chatgpt.tokens.use.direct")
        assertTrue(resolver.resolve(chat).chatgptSubscription)
        preset("xai-oauth", ""","headers":{"x-unrelated":"old-project"}""")
        assertFalse(resolver.preview(chat).hasCredential)
        assertTrue(runCatching { resolver.resolve(chat) }.exceptionOrNull() is StError.Validation)
        subscription("xai-oauth", "api:access")
        assertEquals("oauth_device", resolver.preview(chat).authStyle)
        for (resolved in listOf(resolver.resolve(chat), resolver.resolveModelListing("p"))) {
            assertEquals("https://api.x.ai/v1", resolved.baseUrl)
            assertEquals("oauth:xai-oauth:p", resolved.providerId)
            assertFalse("x-unrelated" in resolved.httpOptions.headers)
            assertEquals(LlmProtocol.OPENAI_RESPONSES, resolved.protocol)
            assertFalse(resolved.chatgptSubscription || resolved.codexBackend)
        }
    }

    @Test fun copilotUsesTheOfficialHostFromItsSessionForBothDirectoryAndGeneration() = runBlocking(Dispatchers.IO) {
        preset("github-copilot", ""","protocol":"openai_compatible_chat","headers":{"x-unrelated":"old-project"}""")
        val root = "https://api.business.githubcopilot.com"
        credentials.putSecret(CopilotAuthService.credentialId("p"),
            """{"accessToken":"fixture-access","githubToken":"fixture-github","expiresAt":$expires,"baseUrl":"$root"}""")
        for (resolved in listOf(resolver.resolve(chat), resolver.resolveModelListing("p"))) {
            assertEquals(LlmProtocol.OPENAI_COMPATIBLE, resolved.protocol)
            assertEquals(root, resolved.baseUrl)
            assertTrue(resolved.unversionedRoot)
            assertEquals("vscode-chat", resolved.httpOptions.headers["copilot-integration-id"])
            assertFalse("x-unrelated" in resolved.httpOptions.headers)
            assertFalse("fixture-" in resolved.redact("fixture-access fixture-github"))
        }
    }

    @Test fun legacyCodexUsesRegisteredAccountHeaderAndKeepsItOutOfDiagnostics() = runBlocking(Dispatchers.IO) {
        preset("openai-codex", ""","headers":{"x-unrelated":"old-project"}""")
        // This synthetic routing label has no authentication value.
        val routing = """{"https://api.openai.com/auth":{"chatgpt_account_id":"fixture-account"}}"""
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(routing.toByteArray())
        credentials.putSecret(CodexAuthService.credentialId("p"),
            """{"accessToken":"example.$encoded.fixture","refreshToken":"fixture-refresh","expiresAt":$expires,"accountId":"fixture-account"}""")
        val resolved = resolver.resolve(chat)
        assertTrue(resolved.codexBackend && !resolved.chatgptSubscription)
        assertEquals("https://chatgpt.com/backend-api/codex", resolved.baseUrl)
        assertEquals("fixture-account", resolved.httpOptions.headers["chatgpt-account-id"])
        assertFalse("x-unrelated" in resolved.httpOptions.headers)
        assertFalse("fixture-" in resolved.redact("fixture-account fixture-refresh"))
        assertTrue(runCatching { resolver.resolveModelListing("p") }.exceptionOrNull() is StError.Unsupported)
    }

    @Test fun subscriptionPresetsCannotRerouteToAUserSuppliedRootOrGenerationPath() = runBlocking(Dispatchers.IO) {
        for (provider in listOf("openai-chatgpt", "openai-codex", "xai-oauth", "github-copilot")) {
            for (option in listOf(",\"generationPath\":\"/other\"", ",\"generationPath\":\"\"", ",\"baseUrl\":\"https://example.invalid\"")) {
                preset(provider, option)
                assertTrue(runCatching { resolver.preview(chat) }.exceptionOrNull() is StError)
            }
        }
    }
}
