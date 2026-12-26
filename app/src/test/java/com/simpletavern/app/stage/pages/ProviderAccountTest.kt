package com.simpletavern.app.stage.pages

import android.app.Application
import com.simpletavern.app.CoreDatabaseTest
import com.simpletavern.app.stage.session.ModelSettings
import com.simpletavern.app.stage.session.PresetInfo
import com.simpletavern.core.api.*
import com.simpletavern.core.model.ModelPreset
import com.simpletavern.core.model.StError
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Exercise the real preset store. Every account operation uses a local, controllable reply. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ProviderAccountTest : CoreDatabaseTest() {
    private lateinit var core: SimpleTavernCore
    private lateinit var backend: OfflineAccounts
    private var changes = 0
    private var closes = 0

    private class OfflineAccounts(core: SimpleTavernCore) : AccountBackend(core) {
        var kind = AccountKind.CHATGPT
        var identity: String? = null
        var authorized: Boolean? = null
        var statusReply: (ProviderOAuthStatus) -> ProviderOAuthStatus = { it }
        var startReply: suspend (ProviderDeviceLogin) -> ProviderDeviceLogin = { it }
        var pollReply: suspend (ProviderDeviceLogin) -> ProviderDeviceLogin = { it }
        var callbackReply: (ProviderDeviceLogin, String) -> ProviderDeviceLogin = { _, raw -> throw IOException(raw) }
        var useReply: suspend () -> ProviderSubscriptionUsage = { usageWith("A") }
        var polls = 0
        var checks = 0
        var refreshed = 0
        val attempts = CopyOnWriteArrayList<ProviderDeviceLogin>()
        val cancelled = CopyOnWriteArrayList<String>()

        override suspend fun status(id: String) = statusReply(ProviderOAuthStatus(id, kind.id, identity != null,
            accountId = identity, subscriptionAuthorized = authorized))

        override suspend fun refresh(id: String): ProviderOAuthStatus {
            refreshed++
            return status(id)
        }

        override suspend fun logout(id: String) { identity = null }

        private suspend fun attempt(id: String, link: String): ProviderDeviceLogin {
            val now = System.currentTimeMillis()
            val request = ProviderDeviceLogin("fixture-${attempts.size}", id, kind.id, "PRIVATE-CODE", link,
                now + 120_000, 5, now + 5_000)
            attempts += request
            return startReply(request)
        }

        override suspend fun browser(id: String): ProviderBrowserLogin {
            val login = attempt(id, "https://auth.openai.com/api/accounts/authorize?state=fixture-state")
            return ProviderBrowserLogin(login.loginId, login.presetId, login.providerId, login.verificationUri,
                "http://127.0.0.1:1234/auth/callback", login.expiresAt)
        }

        override suspend fun device(id: String) = attempt(id, when (kind) {
            AccountKind.COPILOT -> "https://github.com/login/device"
            AccountKind.CODEX -> "https://auth.openai.com/codex/device"
            else -> "https://auth.x.ai/activate"
        })

        private fun issued(login: String) = attempts.single { it.loginId == login }
        override suspend fun poll(login: String): ProviderDeviceLogin {
            polls++
            return pollReply(issued(login))
        }

        override suspend fun complete(login: String, callback: String) = callbackReply(issued(login), callback)

        override suspend fun cancel(login: String): ProviderDeviceLogin {
            cancelled += login
            return issued(login).copy(state = "cancelled")
        }

        // Simulate the typed frontend contract without implying a live provider reports these windows.
        fun usageWith(label: String) = ProviderSubscriptionUsage(kind.id, "available", "2026-12-20T10:00:00Z",
            windows = listOf(SubscriptionUsageWindow(label, label, usedPercent = 37.5, remainingPercent = 62.5)))

        override suspend fun usage(id: String): ProviderSubscriptionUsage {
            checks++
            return useReply()
        }
    }

    @Before fun open() {
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = File(app.filesDir, "native").path
        core = SimpleTavernCore.get(app)
        runBlocking(Dispatchers.IO) { core.onProcessStart() }
        backend = OfflineAccounts(core)
    }

    private fun scenario(block: suspend CoroutineScope.() -> Unit) = runBlocking {
        withTimeout(15_000) { block() }
    }

    private suspend fun AccountEditor.settle() {
        while (busy) delay(1)
    }

    private suspend fun preset(kind: AccountKind, setup: (JSONObject) -> Unit = {}): PresetInfo {
        backend.kind = kind
        val id = "fixture-${kind.id}"
        val at = "2026-12-18T05:00:00Z"
        val config = kind.config().put("model", "first").apply(setup)
        core.savePreset(ModelPreset(id, kind.title, config.toString(), at, at))
        return ModelSettings.presets(core).single { it.id == id }
    }

    private suspend fun CoroutineScope.editor(saved: PresetInfo? = null): AccountEditor =
        AccountEditor(backend, this, saved?.let { AccountKind.of(it.config) }, saved, { changes++ }, { closes++ })
            .also { it.settle() }

    @Test fun editingAnImportedRootDetachesImplicitOAuthEvenWithNoProviderId() = scenario {
        val store = com.simpletavern.core.data.CredentialStore(RuntimeEnvironment.getApplication())
        for (kind in listOf(AccountKind.CODEX, AccountKind.COPILOT)) {
            val id = "imported-${kind.id}"
            val root = JSONObject().put("baseUrl", kind.base).put("model", "example")
            val old = ModelPreset(id, kind.title, root.toString(), "2026-12-24T00:00:00Z", "2026-12-24T00:00:00Z")
            core.savePreset(old)
            val key = "oauth:${kind.id}:$id"
            store.putSecret(key, "test-only")
            val renamed = old.copy(name = "保留同一连接", updatedAt = "2026-12-25T00:00:00Z")
            core.savePreset(renamed, old.updatedAt)
            assertEquals("test-only", store.getOAuthSecret(key))
            val ordinary = root.put("baseUrl", "https://api.example.org/v1")
            core.savePreset(renamed.copy(configJson = ordinary.toString(), updatedAt = "2026-12-26T00:00:00Z"), renamed.updatedAt)
            assertNull(store.getOAuthSecret(key))
        }
    }

    @Test fun providerDetectionDoesNotClaimOrdinaryApiKeysOrOpenUntrustedLinks() {
        for (kind in AccountKind.entries) {
            assertEquals(kind, AccountKind.of(kind.config()))
            for (bad in listOf("http://auth.openai.com/api/accounts/authorize",
                "https://attacker@example.invalid", "https://auth.openai.com.evil.test/api/accounts/authorize",
                "https://github.com/login/device#wrong", "https://grok.com:8443/activate",
                "https://other@auth.x.ai/activate", "javascript:alert(1)")) {
                assertFalse(kind.accepts(bad))
                assertFalse(kind.accepts(bad, management = true))
            }
        }
        assertTrue(AccountKind.CHATGPT.accepts("https://chatgpt.com/settings/usage", management = true))
        assertTrue(AccountKind.GROK.accepts("https://grok.com", management = true))
        assertFalse(AccountKind.CODEX.accepts("https://chatgpt.com/settings/usage", management = true))
        assertFalse(AccountKind.CHATGPT.accepts("https://chatgpt.com/settings/usage?next=private", management = true))
        for (root in listOf(AccountKind.CHATGPT.base, AccountKind.GROK.base))
            assertNull(AccountKind.of(JSONObject().put("baseUrl", root)))
        for (alias in listOf("copilot", "codex")) {
            val kind = if (alias == "copilot") AccountKind.COPILOT else AccountKind.CODEX
            assertEquals(kind, AccountKind.of(JSONObject().put("providerId", alias)))
            assertEquals(kind, AccountKind.of(JSONObject().put("baseUrl", kind.base + "/")))
            assertNull(AccountKind.of(JSONObject().put("baseUrl", kind.base).put("providerId", "ordinary")))
        }
        assertEquals(AccountKind.COPILOT, AccountKind.of(JSONObject().put("baseUrl", "https://api.business.githubcopilot.com")))
    }

    @Test fun editingModelsKeepsIndependentMetadataAndRejectsStaleWriters() = scenario {
        val original = preset(AccountKind.CHATGPT) { config ->
            config.put("defaultModel", "first")
            config.put("selectedModel", JSONObject().put("modelId", "first").put("label", "chosen"))
            config.put("models", JSONArray("""[{"modelId":"first","local":true},"old"]"""))
            config.put("modelCandidates", JSONArray("""[{"modelId":"first","remote":42},"old"]"""))
            config.put("extension", JSONObject().put("preserve", 17))
        }
        val edit = editor(original)
        edit.update(edit.fields.copy(name = "  账户测试 ", models = "first\n \nnext\nfirst\n"))
        edit.save()
        edit.settle()
        assertNull(edit.error)
        assertEquals(1, changes)
        assertEquals(1, closes)
        val current = requireNotNull(edit.saved)
        assertEquals("账户测试", current.name)
        assertEquals(listOf("first", "next"), current.models)
        val config = current.config
        assertEquals(17, config.getJSONObject("extension").getInt("preserve"))
        assertEquals("chosen", config.getJSONObject("selectedModel").getString("label"))
        assertTrue(config.getJSONArray("models").getJSONObject(0).getBoolean("local"))
        assertEquals(42, config.getJSONArray("modelCandidates").getJSONObject(0).getInt("remote"))
        val stale = runCatching { backend.save(AccountKind.CHATGPT, original, AccountFields("stale", "old")) }
        assertTrue(stale.exceptionOrNull() is StError.Conflict)
        val next = backend.save(AccountKind.CHATGPT, current, AccountFields("edited", "next\nfirst"))
        assertFalse(next.config.has("selectedModel"))
        assertEquals("next", next.config.getString("defaultModel"))
        assertEquals("next", next.config.getString("model"))
    }

    @Test fun clientIdCanOnlyChangeForASignedOutGrokPreset() = scenario {
        val kind = AccountKind.GROK
        val before = preset(kind) {
            it.put("providerParams", JSONObject().put("client_id", "old").put("other", "preserved"))
        }
        val fields = AccountFields.of(kind, before)
        assertEquals("old", fields.client)
        for (bad in listOf("two words", "label?private", "x".repeat(257))) {
            assertTrue(runCatching { backend.save(kind, before, fields.copy(client = bad)) }
                .exceptionOrNull() is StError.Validation)
        }
        assertTrue(runCatching { backend.save(AccountKind.CHATGPT, null, fields) }.exceptionOrNull() is StError.Validation)
        backend.identity = "signed"
        val change = fields.copy(client = "  client_id-2.test:demo  ")
        assertTrue(runCatching { backend.save(kind, before, change) }.exceptionOrNull() is StError.Conflict)
        assertEquals(before.updatedAt, core.getPreset(before.id).updatedAt)
        backend.identity = null
        val after = backend.save(kind, before, change)
        assertEquals("client_id-2.test:demo", AccountFields.of(kind, after).client)
        val removed = backend.save(kind, after, change.copy(client = "")).config.getJSONObject("providerParams")
        assertFalse(removed.has("client_id"))
        assertEquals("preserved", removed.getString("other"))
    }

    @Test fun copiedPresetNeedsItsOwnLoginAndCannotBorrowAnExistingKey() = scenario {
        val before = preset(AccountKind.CHATGPT) {
            it.put("credentialId", "old-key-slot").put("sourceProviderId", "old-source")
        }
        core.setProviderCredential(before.credentialId, "fixture-private-key")
        backend.identity = "signed"
        val edit = editor(before)
        val priorIds = core.listPresets().map { it.id }.toSet()
        edit.copy()
        edit.settle()
        assertNull(edit.error)
        assertEquals(1, changes)
        val copy = ModelSettings.presets(core).single { it.id !in priorIds }
        assertEquals(AccountKind.CHATGPT, AccountKind.of(copy.config))
        assertEquals(copy.id, copy.credentialId)
        assertFalse(copy.config.has("sourceProviderId"))
        assertNull(core.getProviderCredential(copy.credentialId))
        assertEquals("fixture-private-key", core.getProviderCredential(before.credentialId))
        assertFalse(core.getProviderOAuthStatus(copy.id).loggedIn)
    }

    @Test fun mismatchedLoginStatusCannotUnlockUsageOrExposeAccountDetails() = scenario {
        backend.identity = "fixture-account"
        backend.statusReply = { it.copy(presetId = "other") }
        val edit = editor(preset(AccountKind.CHATGPT))
        assertNull(edit.status)
        assertFalse(edit.usable)
        assertNotNull(edit.error)
        backend.statusReply = { it.copy(providerId = AccountKind.GROK.id) }
        edit.readStatus()
        edit.settle()
        assertFalse(edit.signedIn)
        assertFalse("fixture-account" in edit.error.orEmpty())
        edit.checkUsage(manual = true)
        assertEquals(0, backend.checks)
        backend.statusReply = { it }
        edit.readStatus()
        edit.settle()
        assertTrue(edit.usable)
    }

    @Test fun invalidStartsAreCancelledAndNeverBecomeVisiblePendingLogins() = scenario {
        val edit = editor(preset(AccountKind.GROK))
        edit.start(browser = true)
        assertTrue(backend.attempts.isEmpty())
        val failures = listOf<(ProviderDeviceLogin) -> ProviderDeviceLogin>(
            { it.copy(providerId = AccountKind.CHATGPT.id) },
            { it.copy(presetId = "wrong-preset") },
            { it.copy(verificationUri = "https://auth.x.ai.evil.test/fixture-secret") },
            { it.copy(userCode = "unsafe\ncode") },
        )
        for (reject in failures) {
            backend.startReply = { reject(it) }
            edit.start(browser = false)
            edit.settle()
            assertNull(edit.pending)
            assertNotNull(edit.error)
            assertFalse("fixture" in edit.error.orEmpty())
            assertEquals(backend.attempts.last().loginId, backend.cancelled.last())
        }
        assertEquals(failures.size, backend.cancelled.size)
    }

    @Test fun newPresetIsSavedBeforeDeviceLoginAndAnExpiredAttemptStopsPolling() = scenario {
        val other = preset(AccountKind.CHATGPT)
        backend.kind = AccountKind.COPILOT
        val edit = editor()
        edit.choose(backend.kind)
        edit.update(AccountFields("测试登录", "first\nnext"))
        edit.start(browser = false)
        edit.settle()
        val attempt = requireNotNull(edit.pending)
        assertEquals(backend.attempts.single().presetId, edit.saved!!.id)
        assertEquals(other.updatedAt, core.getPreset(other.id).updatedAt)
        assertFalse("PRIVATE" in attempt.toString())
        edit.poll(attempt.nextPoll - 1)
        assertEquals(0, backend.polls)
        edit.poll(attempt.expires)
        assertNull(edit.pending)
        assertTrue("过期" in edit.error.orEmpty())
        assertEquals(listOf(attempt.login), backend.cancelled.toList())
        edit.poll(Long.MAX_VALUE)
        assertEquals(1, backend.polls)
        assertFalse(edit.signedIn)
    }

    @Test fun callbackErrorsHideSecretsAndSuccessNeedsSubscriptionAuthorization() = scenario {
        val edit = editor(preset(AccountKind.CHATGPT))
        edit.start(browser = false)
        assertTrue(backend.attempts.isEmpty())
        edit.start(browser = true)
        edit.settle()
        val attempt = requireNotNull(edit.pending)
        assertTrue(attempt.browser)
        assertFalse("fixture" in attempt.toString())
        val callback = "http://127.0.0.1:1234/auth/callback?code=private-callback"
        edit.submit(callback)
        edit.settle()
        assertSame(attempt, edit.pending)
        assertNotNull(edit.error)
        assertFalse("private-callback" in edit.error.orEmpty())
        backend.callbackReply = { request, raw ->
            assertEquals(callback, raw)
            backend.identity = "subject"
            backend.authorized = false
            request.copy(state = "completed")
        }
        edit.submit("  $callback  ")
        edit.settle()
        assertTrue(edit.signedIn)
        assertFalse(edit.usable)
        assertNull(edit.pending)
        assertNull(edit.error)
        backend.authorized = true
        edit.refresh()
        edit.settle()
        assertEquals(1, backend.refreshed)
        assertTrue(edit.usable)
    }

    @Test fun closingDuringStartCancelsTheReturnedLoginAndNeverReopensTheEditor() = scenario {
        val edit = editor(preset(AccountKind.GROK))
        val beginning = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        backend.startReply = {
            beginning.complete(Unit)
            released.await()
            it
        }
        edit.start(browser = false)
        try {
            beginning.await()
            edit.close()
            edit.close()
        } finally {
            released.complete(Unit)
        }
        edit.settle()
        assertEquals(1, closes)
        assertNull(edit.pending)
        assertEquals(backend.attempts.single().loginId, backend.cancelled.single())
    }

    @Test fun cancellingAnInFlightPollCannotCompleteOrClearANewerAttempt() = scenario {
        val edit = editor(preset(AccountKind.CODEX))
        edit.start(browser = false)
        edit.settle()
        val first = requireNotNull(edit.pending)
        val delayed = CompletableDeferred<Unit>()
        backend.pollReply = { delayed.await(); it.copy(state = "completed") }
        val old = launch(start = CoroutineStart.UNDISPATCHED) { edit.poll(first.nextPoll) }
        try {
            edit.cancel()
            while (backend.cancelled.isEmpty()) delay(1)
            while (coroutineContext.job.children.any { it !== old && it.isActive }) delay(1)
            edit.settle()
            edit.start(browser = false)
            edit.settle()
            val current = requireNotNull(edit.pending)
            assertNotEquals(first.login, current.login)
            delayed.complete(Unit)
            old.join()
            assertSame(current, edit.pending)
            assertFalse(edit.signedIn)
            assertEquals(listOf(first.login), backend.cancelled.toList())
            backend.pollReply = { it.copy(loginId = first.login, state = "completed") }
            edit.poll(current.nextPoll)
            assertSame(current, edit.pending)
            assertNotNull(edit.error)
            edit.close()
        } finally {
            delayed.complete(Unit)
        }
    }

    @Test fun usageThrottlesAutomaticChecksPreservesStaleSnapshotsAndClearsOnAccountChange() = scenario {
        backend.identity = "account-a"
        val edit = editor(preset(AccountKind.CHATGPT))
        edit.checkUsage(now = 0)
        val first = requireNotNull(edit.usage)
        edit.checkUsage(now = 59_999)
        assertEquals(1, backend.checks)
        backend.useReply = { throw IOException("fixture-secret") }
        edit.checkUsage(now = 60_000)
        assertTrue(edit.usageFailed)
        assertSame(first, edit.usage)
        assertFalse("fixture-secret" in edit.error.orEmpty())
        backend.useReply = { backend.usageWith("replacement") }
        edit.checkUsage(manual = true, now = 60_001)
        assertEquals(3, backend.checks)
        assertFalse(edit.usageFailed)
        assertEquals("replacement", edit.usage!!.windows.single().id)
        backend.useReply = { backend.usageWith("wrong").copy(provider = AccountKind.GROK.id) }
        edit.checkUsage(manual = true)
        assertTrue(edit.usageFailed)
        assertEquals("replacement", edit.usage!!.windows.single().id)
        backend.identity = "account-b"
        edit.readStatus()
        edit.settle()
        assertNull(edit.usage)
        assertFalse(edit.usageFailed)
        backend.useReply = { backend.usageWith("B") }
        edit.checkUsage(now = 60_002)
        assertEquals("B", edit.usage!!.windows.single().id)
    }

    @Test fun usageRechecksTheActiveAccountAfterAReplyAndDiscardsAChangedIdentity() = scenario {
        backend.identity = "before"
        val edit = editor(preset(AccountKind.CHATGPT))
        edit.checkUsage(now = 0)
        assertNotNull(edit.usage)
        backend.useReply = {
            backend.identity = "after"
            backend.usageWith("stale")
        }
        edit.checkUsage(manual = true, now = 1)
        assertEquals("after", edit.status?.accountId)
        assertNull(edit.usage)
        assertFalse(edit.usageFailed)
        assertFalse(edit.checkingUsage)
        backend.useReply = { backend.usageWith("current") }
        edit.checkUsage(now = 2)
        assertEquals("current", edit.usage!!.windows.single().id)
    }

    @Test fun aLateUsageReplyCannotReplaceTheNewAccountOrRestoreALoggedOutSession() = scenario {
        backend.identity = "account-a"
        val edit = editor(preset(AccountKind.GROK))
        for (signOut in listOf(false, true)) {
            val delayed = CompletableDeferred<ProviderSubscriptionUsage>()
            backend.useReply = { delayed.await() }
            val prior = launch(start = CoroutineStart.UNDISPATCHED) { edit.checkUsage(manual = true) }
            assertTrue(edit.checkingUsage)
            val calls = backend.checks
            edit.checkUsage(manual = true)
            assertEquals(calls, backend.checks)
            try {
                if (signOut) edit.logout() else {
                    backend.identity = "account-b"
                    edit.refresh()
                }
                edit.settle()
                assertNull(edit.usage)
                assertFalse(edit.checkingUsage)
                backend.useReply = { backend.usageWith("B") }
                edit.checkUsage()
            } finally {
                delayed.complete(backend.usageWith("stale"))
            }
            prior.join()
            if (signOut) {
                assertNull(edit.usage)
                assertFalse(edit.signedIn)
            } else {
                assertEquals("B", edit.usage!!.windows.single().id)
                assertEquals("account-b", edit.status?.accountId)
            }
            assertFalse(edit.usageFailed)
        }
    }
}
