package com.simpletavern.core.api

import com.simpletavern.core.llm.ProviderConfig
import com.simpletavern.core.llm.ProviderHttpOptions
import com.simpletavern.core.model.*
import com.simpletavern.core.model.GeminiCacheAction.*
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

/** Local evidence only. No database, network or provider account is needed. */
class GeminiCacheInspectionTest {
    private val owner = GeminiCacheOwner("chat", "lin", null, "connection", "gemini-2.5-flash",
        "https://generativelanguage.googleapis.com", "x-goog-api-key", "preset")
    private val epoch = "current"
    private val start = Instant.parse("2026-12-10T10:00:00Z")
    private fun at(seconds: Long) = start.plusSeconds(seconds).toString()
    private fun key(scope: GeminiCacheOwner, name: String) = scope.providerId + "/" + name
    private val name = "cachedContents/alpha"

    private fun record(id: String, second: Long, action: GeminiCacheAction = CREATE, parent: String? = null,
        scope: GeminiCacheOwner = owner, resource: String = name, process: String = epoch,
        automatic: Boolean = false, legacy: Boolean = false): GeminiCacheTaskProgress {
        val metadata = GeminiCacheMetadata(resource, "models/" + scope.model, at(3600), 2000L)
        return GeminiCacheTaskProgress(id, scope, action, at(second), at(second), process, phase = "completed",
            referenceTaskId = parent, resourceName = resource, resource = metadata.takeUnless { action == DELETE },
            ttlSeconds = 3600L.takeIf { action == CREATE || action == UPDATE_TTL },
            httpAttempted = true, attemptedAt = at(second), remoteCompleted = true, endedAt = at(second),
            cost = CostSnapshot(reason = "cache_cost_not_priced"), automatic = automatic,
            generationRequestId = "generation".takeIf { automatic },
            accountingVersion = 1, lifecycleVersion = 1.takeUnless { legacy },
            lifecyclePreviousTaskIds = if (legacy) emptyList() else listOfNotNull(parent)
        ).also(GeminiCacheTaskMetadata::validate)
    }

    private val created = record("create", 1, automatic = true)
    private val refreshed = record("refresh", 2, GET, "create")
    private val runtime = CacheRuntime(epoch, setOf("create"), mapOf((owner to name) to "refresh"), emptySet(), null)
    private fun view(
        rows: List<GeminiCacheTaskProgress> = listOf(refreshed, created),
        live: CacheRuntime = runtime, current: GeminiCacheOwner? = owner, now: Long = 10,
        pending: List<GeminiCacheTaskProgress> = emptyList(),
    ) = inspectCacheHistory(current, "lin", rows, live, pending, at(now), ::key)

    @Test fun groupsByOwnerAndResourceAndUsesTheCreationBindingWithTheLatestObservation() {
        val old = record("old", 8, scope = owner.copy(presetId = "previous"))
        val next = record("new", 5, resource = "cachedContents/beta")
        val other = record("xia", 9, scope = owner.copy(characterId = "xia"))
        val pick = GeminiCacheGenerationSelection("create")
        val result = view(listOf(other, refreshed, next, old, created), runtime.copy(selected = pick))
        assertEquals(pick, result.selection)
        assertEquals(listOf("create", null, null), result.entries.map { it.bindingTaskId })
        assertEquals(listOf("refresh", "new", "old"), result.entries.map { it.inspectTaskId })
        assertEquals(listOf("old", "new", "refresh", "create"), result.recent.map { it.taskId })
        with(result.entries.first()) {
            assertTrue(automatic && selected && currentOwner && confirmed && usable && mutable)
            assertEquals("refresh", state.confirmedTaskId)
        }
        assertFalse(result.entries.last().currentOwner)
        assertFalse(result.entries.last().usable)
    }

    @Test fun onlyConfirmedCurrentConnectionWithALivePrefixCanGenerate() {
        assertTrue(view().entries.single().usable)
        val different = listOf(null, owner.copy(providerId = "changed"), owner.copy(chatId = "different"),
            owner.copy(model = "other"), owner.copy(authStyle = "query_key"), owner.copy(presetId = "other"),
            owner.copy(baseUrl = owner.baseUrl + "/v1beta"), owner.copy(sourceNamespace = "imported"))
        for (current in different) with(view(current = current).entries.single()) {
            assertFalse(currentOwner || usable || mutable)
        }
        with(view(live = runtime.copy(bindings = emptySet())).entries.single()) {
            assertTrue(confirmed && mutable)
            assertFalse(usable)
        }
        val stale = runtime.copy(confirmations = mapOf((owner to name) to "create"))
        with(view(live = stale).entries.single()) {
            assertEquals("refresh", inspectTaskId)
            assertFalse(confirmed || mutable || usable)
        }
        with(view(live = runtime.copy(inUse = setOf(key(owner, name)))).entries.single()) {
            assertTrue(busy)
            assertFalse(usable || mutable)
        }
    }

    @Test fun oldSnapshotCanBeInspectedButReadingAgainCannotRecreateAPrivatePrefix() {
        val legacy = record("create", 1, process = "previous", legacy = true)
        val live = runtime.copy(confirmations = mapOf((owner to name) to "create"))
        with(view(listOf(legacy), live).entries.single()) {
            assertEquals("create", inspectTaskId)
            assertNull(bindingTaskId)
            assertFalse(confirmed || mutable || usable)
            assertTrue("legacy_lifecycle_links" in state.warnings)
        }
        with(view(listOf(legacy, refreshed)).entries.single()) {
            assertTrue(confirmed && mutable)
            assertNull(bindingTaskId)
            assertFalse(usable)
        }
    }

    @Test fun expirationDeletionAndDivergingObservationsHaveDistinctAvailability() {
        assertTrue(view(now = 3599).entries.single().usable)
        with(view(now = 3600).entries.single()) {
            assertEquals("expired", state.status)
            assertFalse(usable)
            assertTrue(mutable)
        }
        val deleted = record("delete", 3, DELETE, "refresh")
        with(view(listOf(created, refreshed, deleted)).entries.single()) {
            assertEquals("deleted", state.status)
            assertFalse(confirmed || usable || mutable)
        }
        val competing = record("other", 4, GET, "create")
        with(view(listOf(created, refreshed, competing)).entries.single()) {
            assertEquals("ambiguous", state.status)
            assertEquals("other", inspectTaskId)
            assertFalse(confirmed || usable || mutable)
        }
    }

    @Test fun bothLifecycleParentsAndIndependentReferencesMustMatchTheResourceAndMember() {
        for (parent in listOf(
            record("parent", 1, scope = owner.copy(characterId = "xia")),
            record("parent", 1, scope = owner.copy(presetId = "old")),
            record("parent", 1, resource = "cachedContents/beta"),
        )) {
            val legacy = record("legacy", 4, GET, "parent", legacy = true)
            val foreignParent = refreshed.copy(lifecyclePreviousTaskIds = listOf("parent"))
            val foreignReference = refreshed.copy(referenceTaskId = "parent")
            for (child in listOf(legacy, foreignParent, foreignReference)) {
                GeminiCacheTaskMetadata.validate(child)
                assertThrows(StError.Validation::class.java) { view(listOf(created, parent, child)) }
            }
        }
    }

    @Test fun pendingOperationsBlockUseAndRecentHistoryIsBoundedToThisMember() {
        val pending = record("pending", 7, UPDATE_TTL, "refresh").copy(phase = "executing", endedAt = null,
            remoteCompleted = false, resource = null, cost = CostSnapshot(reason = "cache_remote_outcome_unknown"))
        GeminiCacheTaskMetadata.validate(pending)
        val elsewhere = pending.copy(taskId = "foreign", owner = owner.copy(characterId = "xia"))
        val rows = List(18) { record("r$it", it + 10L, resource = "cachedContents/item$it") }
        val result = view(rows + listOf(created, refreshed, pending), now = 40, pending = listOf(elsewhere, pending))
        assertEquals(listOf(pending), result.pending)
        assertEquals(12, result.recent.size)
        assertEquals("r17", result.recent.first().taskId)
        with(result.entries.single { it.state.name == name }) {
            assertEquals("pending", state.status)
            assertTrue(busy)
            assertFalse(usable || mutable)
        }
    }

    @Test fun historyNeverCutsOffTheLatestParallelToolExchange() {
        val system = ContextMessage(ChatRole.system, "语境")
        val user = ContextMessage(ChatRole.user, "用户")
        val assistant = ContextMessage(ChatRole.assistant, "", toolCallsJson =
            """[{"id":"a","type":"function","function":{"name":"read","arguments":"{}"}},
                {"id":"b","type":"function","function":{"name":"read","arguments":"{}"}}]""")
        val a = ContextMessage(ChatRole.tool, "一", toolCallId = "a")
        val b = ContextMessage(ChatRole.tool, "二", toolCallId = "b")
        val history = listOf(system, user, assistant, b, a)
        assertEquals(listOf(user), geminiHistoryPrefix(history))
        assertEquals(history.drop(1), geminiHistoryPrefix(history + ContextMessage(ChatRole.user, "继续")))
        assertTrue(geminiHistoryPrefix(listOf(system, user)).isEmpty())
        assertThrows(StError.Validation::class.java) { geminiHistoryPrefix(listOf(user, a)) }
    }

    @Test fun prefixApprovalRejectsCredentialChangesHeaderChangesAndContentChanges() {
        val provider = ProviderConfig("fixture", LlmProtocol.GEMINI_GENERATE_CONTENT,
            owner.baseUrl, "fake-key", owner.model)
        val content = "original".toByteArray()
        val approved = GeminiPrefixProof(provider, content)
        assertTrue(approved.matches(provider, GeminiPrefixProof(provider, content.copyOf())))
        assertFalse(approved.matches(provider, GeminiPrefixProof(provider, "edited".toByteArray())))
        for (changed in listOf(provider.copy(apiKey = "rotated"), provider.copy(model = "other"),
            provider.copy(httpOptions = ProviderHttpOptions(headers = mapOf("x-user" to "other"))))) {
            assertFalse(approved.matchesConnection(changed))
            assertFalse(approved.matches(changed, GeminiPrefixProof(changed, content)))
        }
        assertFalse(approved.toString().contains("original"))
        assertFalse(approved.toString().contains("fake-key"))
    }
}
