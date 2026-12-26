package com.simpletavern.core.api

import android.app.Application
import android.net.Uri
import androidx.room.Room
import com.simpletavern.core.data.*
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import java.net.Socket
import java.net.URI
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/** All provider requests end in an application interceptor. Only the callback listener uses loopback. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class ProviderAuthLifecycleTest {
    private lateinit var db: AppDatabase
    private lateinit var content: ContentRepository
    private lateinit var credentials: CredentialStore
    private lateinit var auth: ProviderOAuthService
    private val at = "2026-12-03T00:00:00Z"
    private val calls = ConcurrentLinkedQueue<String>()
    private val replies = ConcurrentLinkedQueue<() -> Pair<Int, String>>()
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        calls.add(request.url.host + request.url.encodedPath)
        val (status, body) = replies.poll()?.invoke() ?: (503 to "{}")
        Response.Builder().request(request).code(status).protocol(Protocol.HTTP_1_1)
            .message("test").body(body.toResponseBody()).build()
    }.build()
    private val metadata = """{"issuer":"https://auth.x.ai","device_authorization_endpoint":"https://auth.x.ai/device",
        "token_endpoint":"https://auth.x.ai/token"}"""
    private val device = """{"device_code":"fake-device","verification_uri":"https://accounts.x.ai/activate",
        "user_code":"USER-123","expires_in":60,"interval":2}"""
    private val token = """{"access_token":"sample-access","refresh_token":"sample-refresh","expires_in":3600,"token_type":"Bearer"}"""

    @Before fun open() {
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        content = ContentRepository(db)
        credentials = CredentialStore(app)
        val gate = DataOperationGate()
        val mock = ProviderAuthHttp(client)
        auth = ProviderOAuthService(content, CopilotAuthService(content, credentials, gate, mock),
            CodexAuthService(content, credentials, gate, mock), VertexAuthService(content, credentials, gate, ChatRepository(db)),
            SubscriptionAuthService(content, credentials, gate, mock))
    }
    @After fun close() {
        client.dispatcher.cancelAll()
        client.dispatcher.executorService.shutdownNow()
        db.close()
    }
    private fun scenario(block: suspend CoroutineScope.() -> Unit) = runBlocking(Dispatchers.IO) { withTimeout(15_000, block) }
    private fun reply(body: String, code: Int = 200) { replies.add { code to body } }
    private fun advance(seconds: Long) = ShadowSystemClock.advanceBy(Duration.ofSeconds(seconds))
    private suspend fun preset(provider: String, id: String = "p") =
        ModelPreset(id, "test", """{"providerId":"$provider"}""", at, at).also { content.savePreset(it) }
    private fun ProviderBrowserLogin.param(name: String) = requireNotNull(Uri.parse(authorizeUrl).getQueryParameter(name))
    private suspend fun startXai(id: String = "p"): ProviderDeviceLogin {
        preset("xai-oauth", id)
        reply(metadata); reply(device)
        return auth.start(id)
    }

    private suspend fun scopeId(): String {
        val current = auth.connection("p")
        val id = requireNotNull(current.loginScope)
        assertEquals(id, UUID.fromString(id).toString())
        assertFalse(current.toString().contains(id))
        assertFalse(current.headers.containsValue(id))
        assertFalse(current.privateMaterials.contains(id))
        return id
    }

    @Test fun xaiHonoursPollingIntervalsRefreshAndProviderIsolation() = scenario {
        val login = startXai()
        assertFalse(login.toString().contains(login.userCode))
        assertEquals("pending", auth.poll(login.loginId).state)
        assertEquals(2, calls.size)
        advance(2)
        reply(metadata); reply("""{"error":"slow_down"}""", 400)
        assertEquals(7, auth.poll(login.loginId).intervalSeconds)
        advance(6)
        auth.poll(login.loginId)
        assertEquals(4, calls.size)
        advance(1)
        reply(metadata); reply(token)
        assertEquals("completed", auth.poll(login.loginId).state)
        assertTrue(auth.status("p").loggedIn)
        assertEquals("completed", auth.poll(login.loginId).state)
        val scope = scopeId()
        reply(metadata); reply("""{"access_token":"new-access","expires_in":3600,"token_type":"bearer"}""")
        val connection = auth.connection("p", forceRefresh = true)
        assertEquals(scope, connection.loginScope)
        assertEquals("new-access", connection.token)
        assertEquals("sample-refresh", connection.privateMaterials.single())
        assertFalse(connection.toString().contains(connection.token))
        preset("xai-oauth", "other")
        assertFalse(auth.status("other").loggedIn)
        assertTrue(runCatching { auth.connection("p", expectedProvider = "openai-codex") }.exceptionOrNull() is StError.Conflict)
        auth.logout("p")
        assertFalse(auth.status("p").loggedIn)
        assertEquals(8, calls.size)
        val next = startXai()
        reply(metadata); reply(token)
        advance(2)
        assertEquals("completed", auth.poll(next.loginId).state)
        assertNotEquals(scope, scopeId())
        val p = content.getPreset("p")!!
        content.savePreset(p.copy(configJson = """{"providerId":"xai-oauth","providerParams":{"client_id":"new-client"}}"""))
        assertFalse(auth.status("p").loggedIn)
        assertTrue(runCatching { auth.connection("p") }.exceptionOrNull() is StError.Validation)
    }

    @Test fun oldRecordsWithoutLoginScopeRemainReadableAndRefreshDoesNotInventOne() = scenario {
        preset("xai-oauth")
        val key = SubscriptionAuthService.key("xai-oauth", "p")
        credentials.putSecret(key, """{"provider":"xai-oauth","clientId":"existing-client","access":"old-access",
            "refresh":"old-refresh","scope":"","expires":${System.currentTimeMillis() + 3_600_000}}""")
        assertNull(auth.connection("p").loginScope)
        reply(metadata); reply(token)
        assertNull(auth.connection("p", forceRefresh = true).loginScope)
        assertNull(auth.connection("p").loginScope)
    }

    @Test fun cancellationInterruptsPendingExchangeAndLogoutStopsRefreshBeforeStorage() = scenario {
        val login = startXai()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        reply(metadata)
        replies.add { entered.countDown(); release.await(8, TimeUnit.SECONDS); 200 to token }
        advance(3)
        val poll = async(Dispatchers.IO) { auth.poll(login.loginId) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals("cancelled", withTimeout(2500) { auth.cancel(login.loginId) }.state)
        } finally { release.countDown() }
        poll.join()
        assertTrue(poll.isCancelled)
        assertFalse(auth.status("p").loggedIn)
        val next = startXai()
        advance(3)
        reply(metadata); reply(token)
        assertEquals("completed", auth.poll(next.loginId).state)
        val refreshing = CountDownLatch(1)
        val stop = CountDownLatch(1)
        reply(metadata)
        replies.add { refreshing.countDown(); stop.await(8, TimeUnit.SECONDS); 200 to token }
        val request = async(Dispatchers.IO) { auth.connection("p", forceRefresh = true) }
        try {
            assertTrue(refreshing.await(5, TimeUnit.SECONDS))
            withTimeout(2500) {
                content.transaction {
                    assertTrue(auth.status("p").loggedIn)
                    assertEquals("sample-access", auth.connection("p", allowRefresh = false).token)
                }
            }
            withTimeout(2500) { auth.logout("p") }
        } finally { stop.countDown() }
        request.join()
        assertTrue(request.isCancelled)
        assertFalse(auth.status("p").loggedIn)
    }

    @Test fun aPresetEditDuringExchangeRejectsTheLateTokenEvenAtTheSameProvider() = scenario {
        val login = startXai()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        reply(metadata)
        replies.add { entered.countDown(); release.await(8, TimeUnit.SECONDS); 200 to token }
        advance(3)
        val operation = async(Dispatchers.IO) { runCatching { auth.poll(login.loginId) }.exceptionOrNull() }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val initial = content.getPreset("p")!!
            content.savePreset(initial.copy(name = "edited"))
        } finally { release.countDown() }
        assertTrue(operation.await() is StError.Conflict)
        assertNull(credentials.getOAuthSecret(SubscriptionAuthService.key("xai-oauth", "p")))
        assertEquals("failed", auth.poll(login.loginId).state)
    }

    @Test fun chatGptUsesVerifiedLocalFixtureAndRetainsOnlyTheClientRegistrationOnLogout() = scenario {
        // Ephemeral test issuer. Its public key is only served by the in-process HTTP interceptor.
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val publicKey = pair.public as RSAPublicKey
        val encoder = Base64.getUrlEncoder().withoutPadding()
        fun encoded(bytes: ByteArray) = encoder.encodeToString(bytes)
        val header = encoded("""{"alg":"RS256","kid":"demo"}""".toByteArray())
        val now = System.currentTimeMillis() / 1000
        fun respond(nonce: String, subject: String) {
            val claims = """{"iss":"https://auth.openai.com","aud":"demo-client","iat":$now,"exp":${now + 3600},
                "nonce":"$nonce","sub":"$subject"}"""
            val payload = "$header.${encoded(claims.toByteArray())}"
            val signature = Signature.getInstance("SHA256withRSA").apply {
                initSign(pair.private); update(payload.toByteArray(Charsets.US_ASCII))
            }.sign()
            reply("""{"access_token":"test-access","refresh_token":"test-refresh","token_type":"Bearer","expires_in":3600,
                "id_token":"$payload.${encoded(signature)}","scope":"chatgpt.tokens.use.direct"}""")
            reply("""{"issuer":"https://auth.openai.com","jwks_uri":"https://auth.openai.com/test-keys"}""")
            reply("""{"keys":[{"kid":"demo","kty":"RSA","alg":"RS256","use":"sig",
                "n":"${encoded(publicKey.modulus.toByteArray())}","e":"${encoded(publicKey.publicExponent.toByteArray())}"}]}""")
        }
        preset("openai-chatgpt")
        val login = auth.startBrowser("p")
        val callback = login.redirectUri + "?state=${login.param("state")}&client_id=demo-client&code=sample"
        try {
            respond(login.param("nonce"), "local-account")
            assertEquals("completed", auth.completeBrowser(login.loginId, callback).state)
            assertTrue(auth.connection("p").chatgptSubscription)
            assertTrue(auth.status("p").subscriptionAuthorized == true)
            assertEquals("local-account", auth.status("p").accountId)
            val scope = scopeId()
            reply(token)
            assertEquals(scope, auth.connection("p", forceRefresh = true).loginScope)
            respond(login.param("nonce"), "another-account")
            assertTrue(runCatching { auth.connection("p", forceRefresh = true) }.exceptionOrNull() is StError.Validation)
            assertEquals("local-account", auth.status("p").accountId)
            auth.logout("p")
            assertFalse(auth.status("p").loggedIn)
            val second = auth.startBrowser("p")
            assertEquals("demo-client", second.param("client_id"))
            respond("not-the-request-nonce", "local-account")
            val other = second.redirectUri + "?state=${second.param("state")}&code=sample"
            assertTrue(runCatching { auth.completeBrowser(second.loginId, other) }.exceptionOrNull() is StError.Validation)
            assertFalse(auth.status("p").loggedIn)
        } finally { auth.logout("p") }
    }

    @Test fun deviceTimeoutDenialChangedPresetAndUnsafeVerificationLinksNeverPublishTokens() = scenario {
        val expired = startXai()
        advance(61)
        assertEquals("expired", auth.poll(expired.loginId).state)
        assertEquals(2, calls.size)
        val changed = startXai()
        val p = content.getPreset("p")!!
        content.savePreset(p.copy(sourceNamespace = "other", sourceId = "changed"))
        assertEquals("preset_changed", auth.poll(changed.loginId).errorCode)
        for (bad in listOf("user@accounts.x.ai", "accounts.x.ai:8080", "not-a-provider.invalid")) {
            reply(metadata); reply(device.replace("accounts.x.ai", bad))
            assertTrue(runCatching { auth.start("p") }.exceptionOrNull() is StError.Provider)
        }
        val denied = startXai()
        advance(2)
        reply(metadata); reply("""{"error":"access_denied"}""", 400)
        assertEquals("denied", auth.poll(denied.loginId).state)
        assertFalse(auth.status("p").loggedIn)
    }

    @Test fun chatGptCallbackBindsStateAndLoopbackAndRejectsIncompleteRegistration() = scenario {
        preset("openai-chatgpt")
        val login = auth.startBrowser("p")
        try {
            val state = login.param("state")
            assertFalse(login.toString().contains(state))
            val valid = login.redirectUri + "?state=$state"
            for (bad in listOf(valid + "&client_id=placeholder", valid + "&state=$state&error=access_denied",
                valid.replace(state, "other") + "&error=access_denied", valid.replace("127.0.0.1", "localhost"))) {
                assertTrue(runCatching { auth.completeBrowser(login.loginId, bad) }.exceptionOrNull() is StError.Validation)
            }
            assertNull(credentials.getOAuthSecret(SubscriptionAuthService.key("openai-chatgpt", "p") + ":registration"))
            assertEquals("pending", auth.poll(login.loginId).state)
            val endpoint = URI(login.redirectUri)
            Socket(endpoint.host, endpoint.port).use { socket ->
                socket.soTimeout = 2500
                socket.getOutputStream().write(("GET /auth/callback?state=$state&error=access_denied HTTP/1.1\r\n" +
                    "Host: ${endpoint.authority}\r\n\r\n").toByteArray())
                assertTrue(socket.getInputStream().bufferedReader().readLine().contains("200"))
            }
            withTimeout(3000) { while (auth.poll(login.loginId).state == "pending") delay(20) }
            assertEquals("denied", auth.poll(login.loginId).state)
            assertTrue(calls.isEmpty())
        } finally { auth.logout("p") }
    }

    @Test fun codexManualCallbackUsesItsOwnPresetAndDoesNotReplayConsumedCodes() = scenario {
        val p = preset("openai-codex")
        val first = auth.startBrowser("p")
        assertEquals("pending", auth.poll(first.loginId).state)
        content.savePreset(p.copy(name = "changed"))
        assertEquals("preset_changed", auth.completeBrowser(first.loginId,
            first.redirectUri + "?state=${first.param("state")}&code=sample").errorCode)
        assertTrue(calls.isEmpty())
        val login = auth.startBrowser("p")
        val url = login.redirectUri + "?state=${login.param("state")}&code=sample"
        assertTrue(runCatching { auth.completeBrowser(login.loginId, "$url&code=second") }.exceptionOrNull() is StError.Validation)
        // The compatibility adapter only reads this synthetic routing label; it makes no identity assertion.
        fun result(label: String): String {
            val routing = """{"https://api.openai.com/auth":{"chatgpt_account_id":"$label"}}"""
            val fixture = Base64.getUrlEncoder().withoutPadding().encodeToString(routing.toByteArray())
            return token.replace("sample-access", "sample.$fixture.fixture")
        }
        reply(result("local-a"))
        assertEquals("completed", auth.completeBrowser(login.loginId, url).state)
        assertEquals("completed", auth.completeBrowser(login.loginId, url).state)
        assertEquals(1, calls.size)
        val status = auth.status("p")
        assertEquals("local-a", status.accountId)
        assertFalse(status.toString().contains("local-a"))
        val scope = scopeId()
        reply(result("local-a"))
        assertEquals(scope, auth.connection("p", forceRefresh = true).loginScope)
        reply(result("local-b"))
        assertTrue(runCatching { auth.connection("p", true) }.exceptionOrNull() is StError.Validation)
        assertEquals("local-a", auth.status("p").accountId)
        auth.logout("p")
        assertFalse(auth.status("p").loggedIn)
    }

    @Test fun codexDeviceDenialIsTerminalAndAnExpiredCodeCannotReachExchange() = scenario {
        preset("openai-codex")
        val authorization = """{"device_auth_id":"local-auth","user_code":"LOCAL-CODE","interval":"2"}"""
        reply(authorization)
        val first = auth.start("p")
        assertEquals("pending", auth.poll(first.loginId).state)
        advance(2)
        reply("""{"error":{"code":"access_denied"}}""", 403)
        assertEquals("denied", auth.poll(first.loginId).state)
        assertEquals("denied", auth.poll(first.loginId).state)
        assertEquals(2, calls.size)
        reply(authorization)
        val next = auth.start("p")
        advance(2)
        replies.add {
            advance(901)
            200 to """{"authorization_code":"sample-code","code_verifier":"sample-verifier"}"""
        }
        assertEquals("expired", auth.poll(next.loginId).state)
        assertEquals(4, calls.size)
        assertFalse(auth.status("p").loggedIn)
        assertFalse(calls.any { it.endsWith("/oauth/token") })
    }

    @Test fun reservedPresetIdsCannotCollideWithHostOrAnExistingRegistration() = scenario {
        val provider = SubscriptionAuthService.CHATGPT
        val host = CredentialStore.OAUTH_PREFIX + "$provider:host"
        val registration = SubscriptionAuthService.key(provider, "p") + ":registration"
        val installation = "urn:uuid:" + UUID.randomUUID()
        credentials.putSecret(host, installation)
        credentials.putSecret(registration, "registration-fixture")
        for (id in listOf("host", "p:registration")) {
            preset(provider, id)
            assertFalse(auth.status(id).loggedIn)
            auth.logout(id)
        }
        assertEquals(installation, credentials.getOAuthSecret(host))
        assertEquals("registration-fixture", credentials.getOAuthSecret(registration))
        assertTrue(calls.isEmpty())
    }

    @Test fun copilotHonoursDeviceDenialAndCompletesThroughFixedService() = scenario {
        preset("github-copilot")
        val github = device.replace("https://accounts.x.ai/activate", "https://github.com/login/device")
        reply(github)
        val login = auth.start("p")
        reply("""{"error":"access_denied"}""", 400)
        advance(2)
        assertEquals("denied", auth.poll(login.loginId).state)
        reply(github)
        val again = auth.start("p")
        advance(2)
        reply("""{"access_token":"github-fixture"}""")
        reply("""{"token":"copilot-fixture","expires_at":${System.currentTimeMillis() / 1000 + 3600}}""")
        assertEquals("completed", auth.poll(again.loginId).state)
        assertEquals("copilot-fixture", auth.connection("p").token)
        assertEquals("api.github.com/copilot_internal/v2/token", calls.last())
        val scope = scopeId()
        reply("""{"token":"copilot-refreshed","expires_at":${System.currentTimeMillis() / 1000 + 3600}}""")
        assertEquals(scope, auth.connection("p", forceRefresh = true).loginScope)
        auth.logout("p")
        assertFalse(auth.status("p").loggedIn)
    }
}
