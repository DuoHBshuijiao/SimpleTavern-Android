package com.simpletavern.core.api

import android.app.Application
import com.simpletavern.core.data.*
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.llm.*
import com.simpletavern.core.model.*
import com.simpletavern.core.model.GeminiCacheAction.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.*
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Real context projection, key selection, task database and HTTP codecs. The interceptor never opens a socket. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class GeminiCacheLifecycleTest {
    private val at = "2026-11-02T00:00:00Z"
    private val preset = "gemini-test"
    private val model = "gemini-2.5-flash"
    private val secret = "mock-local-key-for-cache-tests"
    private val gate = DataOperationGate()
    private lateinit var core: SimpleTavernCore
    private lateinit var db: AppDatabase
    private lateinit var store: TaskStore
    private lateinit var prices: GeminiCachePriceStore
    private lateinit var credentials: CredentialStore
    private lateinit var resolver: ProviderResolver
    private lateinit var service: GeminiCacheTaskService
    private lateinit var chat: ChatSession

    private class Exchange(val method: String, val path: String, val body: JsonObject, val token: String?)
    private val calls = CopyOnWriteArrayList<Exchange>()
    private var sequence = 0
    @Volatile private var brokenDelete = false
    @Volatile private var expired = false
    private val transport = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
        val request = chain.request()
        val path = request.url.encodedPath
        val token = request.url.queryParameter("pageToken")
        val body = request.body?.let { Buffer().also { buffer -> it.writeTo(buffer) }.readUtf8() }
            ?.let { Json.parseToJsonElement(it).jsonObject } ?: JsonObject(emptyMap())
        calls += Exchange(request.method, path, body, token)
        val expiry = Instant.now().plusSeconds(if (expired) -60L else 7200L)
        fun metadata(id: String) = """{"name":"cachedContents/$id","model":"models/$model","expireTime":"$expiry",
            "usageMetadata":{"totalTokenCount":2000},"contents":[{"text":"remote-private-text"}]}"""
        val response = when {
            path.endsWith(":generateContent") ->
                """{"candidates":[{"content":{"role":"model","parts":[{"text":"收到"}]},"finishReason":"STOP"}]}"""
            request.method == "DELETE" -> if (brokenDelete) throw IOException("lost reply") else "{}"
            request.method == "POST" -> metadata("entry${++sequence}")
            path.endsWith("/cachedContents") -> if (token == null)
                """{"cachedContents":[${metadata("foreign1")}],"nextPageToken":"private-page-token"}"""
            else """{"cachedContents":[${metadata("foreign2")}]}"""
            else -> metadata(path.substringAfterLast('/'))
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(response.toResponseBody("application/json".toMediaType())).build()
    }).build()

    private fun runtime(): GeminiCacheTaskService {
        val oauth = ProviderOAuthService(core.content,
            CopilotAuthService(core.content, credentials, gate), CodexAuthService(core.content, credentials, gate),
            VertexAuthService(core.content, credentials, gate, core.chats),
            SubscriptionAuthService(core.content, credentials, gate))
        resolver = ProviderResolver(core.content, credentials, oauth)
        return GeminiCacheTaskService(core.chats, resolver, store, gate, core.scope, prices,
            MessageAttachmentReader(AttachmentStore(db, core.paths), core.paths), credentials, GeminiCacheClient(transport))
    }

    @Before fun open() {
        FakeAndroidKeyStore.install()
        for (type in listOf(SimpleTavernCore::class.java, AppDatabase::class.java))
            type.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        db = AppDatabase.get(app)
        store = TaskStore(db, dataGate = gate)
        prices = GeminiCachePriceStore(db)
        credentials = CredentialStore(app)
        service = runtime()
        runBlocking(Dispatchers.IO) {
            core.onProcessStart()
            val config = """{"protocol":"gemini_generate_content","baseUrl":"https://generativelanguage.googleapis.com","model":"$model"}"""
            core.savePreset(ModelPreset(preset, "测试缓存", config, at, at))
            credentials.putSecret(preset, secret)
            core.saveCharacter(CharacterCard("hero", "掌柜", firstMessage = "first-private-turn", createdAt = at, updatedAt = at))
            core.saveCharacterSettings("hero", CharacterSettings(localTools = listOf("ask_user")))
            val initial = core.createChat("hero")
            core.saveChat(initial.copy(overrides = initial.overrides.copy(presetId = preset)))
            chat = core.getChat(initial.id)
            core.appendManualMessage(chat.id, ChatRole.user, "latest-private-input", null)
        }
    }

    @After fun close() {
        if (::core.isInitialized) runBlocking(Dispatchers.IO) {
            try { withTimeout(10_000) { core.scope.coroutineContext.job.cancelAndJoin() } }
            finally { db.close() }
        }
    }

    private fun scenario(block: suspend () -> Unit) = runBlocking(Dispatchers.IO) { withTimeout(20_000) { block() } }
    private suspend fun await(task: TaskSnapshot, succeeds: Boolean = true): GeminiCacheTaskProgress {
        while (store.get(task.id)?.status?.isTerminal != true) delay(5)
        val progress = service.progress(task.id)
        assertEquals(progress.toString(), if (succeeds) "completed" else "failed", progress.phase)
        return progress
    }
    private suspend fun conflict(block: suspend () -> Unit) {
        try { block(); fail("should have refused an unconfirmed operation") } catch (_: StError.Conflict) {}
    }
    private suspend fun preview() = service.preview(core, chat.id, null, true, 3600)
    private suspend fun create() = await(service.create(core, preview()))

    @Test fun offlineConfirmationMatchesThePrefixAndBillsOnlyTheReturnedQuantity() = scenario {
        prices.replace(listOf(GeminiCachePricingRule("price", "USD", "0", "2", "3", model = model)), prices.pricing().version)
        val noHistory = service.preview(core, chat.id, null, false, 3600)
        assertEquals(0, noHistory.historyMessages)
        val summary = preview()
        assertEquals(model, summary.owner.model)
        assertTrue(summary.canCreate && summary.systemCharacters > 0 && summary.toolCount == 1)
        assertEquals(1, summary.availableHistoryMessages)
        assertEquals(1, summary.historyMessages)
        assertTrue(summary.estimatedTokens > noHistory.estimatedTokens)
        assertEquals("price", summary.pricing.rule?.id)
        assertTrue(calls.isEmpty() && service.page().isEmpty())
        val created = await(service.create(core, summary))
        assertEquals(2000L, created.projectedCost?.tokenCount)
        assertEquals("0.01", created.projectedCost?.projectedTotalAmount)
        assertEquals("cache_cost_not_priced", created.cost.reason)
        val sent = calls.single().body
        assertTrue("tools" in sent && "systemInstruction" in sent && "first-private-turn" in sent.toString())
        assertFalse("latest-private-input" in sent.toString())
        val durable = store.cacheOperationRecord(created.taskId).payload
        for (sensitive in listOf(secret, "first-private-turn", "latest-private-input", "remote-private-text"))
            assertFalse(sensitive in durable || sensitive in summary.toString())
        conflict { service.create(core, summary) }
        assertEquals(1, calls.size)
    }

    @Test fun changesAfterPreviewNeverChargeOrUploadDifferentInputs() = scenario {
        val initial = preview()
        core.appendManualMessage(chat.id, ChatRole.user, "extra", null)
        conflict { service.create(core, initial) }
        val next = preview()
        credentials.putSecret(preset, "different-private-key")
        conflict { service.create(core, next) }
        val last = preview()
        prices.replace(listOf(GeminiCachePricingRule("price", "USD", "0", "2", "3")), prices.pricing().version)
        conflict { service.create(core, last) }
        for (request in listOf(GeminiCacheCreateRequest(chat.id, "  "),
            GeminiCacheCreateRequest(chat.id, "", toolsJson = "[ ]", contents = listOf(ContextMessage(ChatRole.user, ""))))) {
            try { service.create(request); fail() } catch (_: StError.Validation) {}
        }
        assertTrue(calls.isEmpty() && service.page().isEmpty())
    }

    @Test fun onlyTheConfirmedPageAndConnectionCanAdvanceListing() = scenario {
        val first = await(service.list(chat.id, pageSize = 1))
        assertTrue(first.listing!!.hasNextPage)
        assertFalse("private-page-token" in store.cacheOperationRecord(first.taskId).payload)
        assertTrue(service.resources(chat.id).items.isEmpty())
        conflict { service.list(chat.id, pageSize = 2, previousListTaskId = first.taskId) }
        conflict { service.manage(chat.id, first.taskId, DELETE) }
        val second = await(service.list(chat.id, pageSize = 1, previousListTaskId = first.taskId))
        assertFalse(second.listing!!.hasNextPage)
        assertEquals("private-page-token", calls.last().token)
        conflict { service.list(chat.id, pageSize = 1, previousListTaskId = first.taskId) }
        val third = await(service.list(chat.id, pageSize = 1))
        credentials.putSecret(preset, "rotated-key")
        conflict { service.list(chat.id, pageSize = 1, previousListTaskId = third.taskId) }
        assertEquals(3, calls.size)
    }

    @Test fun selectionProtectsLiveGenerationAndCleanupRequiresItsLatestFrontier() = scenario {
        val created = create()
        val selected = GeminiCacheGenerationSelection(created.taskId)
        assertEquals(selected, service.select(chat.id, selected, null))
        val provider = resolver.resolve(chat).copy(streaming = false)
        val (messages, tools) = core.cachePrefixInputs(chat, null, provider)
        val request = LlmRequest("generation-test", provider.protocol, provider.model, messages, toolsJson = tools.toString())
        val llm = LlmClient(transport, prepareGeminiCache = service::prepareUse)
        val result = llm.stream(provider, request, beforeExecute = {
            conflict { service.select(chat.id, null, null) }
            conflict { service.select(chat.id, selected.copy(contentMode = GeminiCacheContentMode.PREPEND), null) }
            conflict { service.manage(chat.id, created.taskId, DELETE) }
        }).toList()
        assertTrue(result.last() is StreamEvent.Done)
        val used = calls.last().body
        assertEquals(created.resourceName, used.getValue("cachedContent").jsonPrimitive.content)
        assertTrue("latest-private-input" in used.toString() && "first-private-turn" !in used.toString())
        assertFalse("tools" in used || "systemInstruction" in used)
        val refresh = await(service.manage(chat.id, created.taskId, GET))
        val earlier = service.resource(refresh.taskId)
        val extend = await(service.manage(chat.id, refresh.taskId, UPDATE_TTL, ttlSeconds = 1800))
        assertEquals("1800s", calls.last().body.getValue("ttl").jsonPrimitive.content)
        val until = Instant.now().plusSeconds(1200).toString()
        val renewed = await(service.manage(chat.id, extend.taskId, UPDATE_EXPIRY, expireTime = until))
        assertEquals(until, calls.last().body.getValue("expireTime").jsonPrimitive.content)
        conflict { service.manage(chat.id, renewed.taskId, DELETE, expectedFrontier = earlier.frontierTaskIds) }
        val current = service.resource(renewed.taskId)
        await(service.manage(chat.id, renewed.taskId, DELETE, expectedFrontier = current.frontierTaskIds))
        assertNull(service.selection(chat.id, null))
        assertEquals("deleted", service.resource(created.taskId).status)
        assertEquals(listOf("POST", "POST", "GET", "PATCH", "PATCH", "DELETE"), calls.map { it.method })
    }

    @Test fun restartKeyRotationAndAnotherChatCannotReuseAStoredPrefix() = scenario {
        val created = create()
        val selected = GeminiCacheGenerationSelection(created.taskId)
        val other = core.createChat("hero")
        core.saveChat(other.copy(overrides = other.overrides.copy(presetId = preset)))
        conflict { service.select(other.id, selected, null) }
        conflict { service.manage(other.id, created.taskId, GET) }
        credentials.putSecret(preset, "new-key-same-slot")
        conflict { service.select(chat.id, selected, null) }
        conflict { service.manage(chat.id, created.taskId, DELETE) }
        credentials.putSecret(preset, secret)
        service = runtime()
        service.onProcessStart()
        conflict { service.select(chat.id, selected, null) }
        conflict { service.manage(chat.id, created.taskId, DELETE) }
        assertEquals(1, calls.size)
        val inspected = await(service.manage(chat.id, created.taskId, GET))
        await(service.manage(chat.id, inspected.taskId, DELETE))
        assertEquals(listOf("POST", "GET", "DELETE"), calls.map { it.method })
    }

    @Test fun expiredAndUncertainMutationsRequireFreshEvidenceAndNeverReplay() = scenario {
        expired = true
        val created = create()
        assertEquals("expired", service.resource(created.taskId).status)
        assertNull(created.projectedCost?.projectedTotalAmount)
        conflict { service.select(chat.id, GeminiCacheGenerationSelection(created.taskId), null) }
        expired = false
        val refreshed = await(service.manage(chat.id, created.taskId, GET))
        assertEquals("available", service.resource(created.taskId).status)
        brokenDelete = true
        val lost = await(service.manage(chat.id, refreshed.taskId, DELETE), succeeds = false)
        assertEquals("cache_remote_outcome_unknown", lost.cost.reason)
        assertEquals("unknown", service.resource(created.taskId).status)
        conflict { service.manage(chat.id, refreshed.taskId, DELETE) }
        service.onProcessStart()
        assertEquals(1, calls.count { it.method == "DELETE" })
        brokenDelete = false
        val inspected = await(service.manage(chat.id, refreshed.taskId, GET))
        val frontier = service.resource(inspected.taskId).frontierTaskIds
        await(service.manage(chat.id, inspected.taskId, DELETE, expectedFrontier = frontier))
        assertEquals("deleted", service.resource(created.taskId).status)
    }

    @Test fun assistantUsesItsOwnConnectionAndLocalSchemasWithoutBorrowingDefaults() = scenario {
        val settings = """{"presetId":"$preset","systemPrompt":"assistant-private-system","localTools":[{"type":"ask_user"}]}"""
        core.saveAssistantConfig(AssistantConfig("helper", settings, at))
        val assistant = core.createAssistantChat(AssistantChatBinding("helper"))
        val summary = service.preview(core, assistant.id, null, false, 600)
        assertEquals(preset, summary.owner.presetId)
        assertEquals(model, summary.owner.model)
        assertEquals(0, summary.availableHistoryMessages)
        assertTrue(summary.toolCount > 0 && summary.canCreate)
        assertTrue(calls.isEmpty())
        val created = await(service.create(core, summary))
        assertEquals(summary.owner, created.owner)
        assertTrue("assistant-private-system" in calls.single().body.toString())
        assertFalse("assistant-private-system" in store.cacheOperationRecord(created.taskId).payload)
        val imported = assistant.copy(id = "isolated", sourceNamespace = "rikka_hub:elsewhere")
        core.chats.saveSession(imported)
        conflict { service.preview(core, imported.id, null, false, 600) }
        assertEquals(1, calls.size)
    }

    private val pairedCalls = """[{"type":"function","id":"a","function":{"name":"lookup","arguments":"{}"}},
        {"type":"function","id":"b","function":{"name":"lookup","arguments":"{}"}}]"""

    @Test fun manualPreviewExcludesTheEntireLastToolGroupUntilANewInputFollows() = scenario {
        core.chats.appendNode(chat.id, MessageCandidate("batch", ChatRole.assistant, "", toolCallsJson = pairedCalls, createdAt = at))
        for (id in listOf("a", "b")) core.chats.appendNode(chat.id,
            MessageCandidate("result-$id", ChatRole.tool, "answer-$id", toolCallId = id, createdAt = at))
        assertEquals(2, preview().historyMessages)
        create()
        val partial = calls.single().body.toString()
        assertTrue("latest-private-input" in partial)
        assertFalse("answer-a" in partial || "answer-b" in partial)
        core.appendManualMessage(chat.id, ChatRole.user, "after-batch", null)
        assertEquals(5, preview().historyMessages)
        create()
        val complete = calls.last().body.toString()
        assertTrue("answer-a" in complete && "answer-b" in complete)
        assertFalse("after-batch" in complete)
    }

    @Test fun automaticCacheKeepsBothNativeCallsWithTheirResultsAndReusesTheSamePrefix() = scenario {
        val owner = service.previewOwner(chat.id)
        val provider = resolver.resolve(chat).copy(streaming = false,
            cachePlan = GeminiCachePlan(owner, 600, historyTail = true))
        val parts = """[{"functionCall":{"name":"lookup","args":{}},"thoughtSignature":"c2ln"},
            {"functionCall":{"name":"lookup","args":{}}}]"""
        val messages = listOf(
            ContextMessage(ChatRole.system, "private-system"), ContextMessage(ChatRole.user, "earlier"),
            ContextMessage(ChatRole.assistant, "", toolCallsJson = pairedCalls,
                providerTurn = ProviderTurn(provider.protocol, provider.model, parts)),
            ContextMessage(ChatRole.tool, "answer-a", toolCallId = "a"),
            ContextMessage(ChatRole.tool, "answer-b", toolCallId = "b"))
        val llm = LlmClient(transport, prepareGeminiCache = service::prepareUse)
        repeat(2) { n ->
            val request = LlmRequest("generation-$n", provider.protocol, provider.model, messages)
            assertTrue(llm.stream(provider, request).toList().last() is StreamEvent.Done)
        }
        val cached = calls.single { it.path.endsWith("/cachedContents") }.body.toString()
        assertTrue("earlier" in cached && "private-system" in cached)
        assertFalse("functionCall" in cached || "answer-a" in cached)
        assertEquals(3, calls.size)
        for (call in calls.drop(1)) {
            val parts = call.body.getValue("contents").jsonArray
            assertEquals(2, parts.size)
            val invocations = parts[0].jsonObject.getValue("parts").jsonArray
            val replies = parts[1].jsonObject.getValue("parts").jsonArray
            assertEquals(2, invocations.count { "functionCall" in it.jsonObject })
            assertEquals(2, replies.count { "functionResponse" in it.jsonObject })
            assertTrue("answer-a" in replies[0].toString() && "answer-b" in replies[1].toString())
        }
        val operation = service.page().single()
        assertTrue(operation.automatic && operation.historyTail)
    }

    @Test fun selectedSearchCacheRequiresTheSamePermissionAtPreviewAndAtDispatch() = scenario {
        val created = await(service.create(GeminiCacheCreateRequest(chat.id, "prefix", nativeWebSearch = true)))
        val selection = GeminiCacheGenerationSelection(created.taskId, GeminiCacheContentMode.PREPEND)
        service.select(chat.id, selection, null)
        val search = WebSearchResolver(db, credentials,
            com.simpletavern.core.tools.WebSearchService(SearchUsageStore(db, gate)), service::searchMode)
        conflict { search.validateRoutes(chat, null, listOf(null), WebSearchOptions(), resolver) }
        val implicit = chat.copy(overrides = chat.overrides.copy(paramsJson = """{"promptCache":{"mode":"implicit"}}"""))
        search.validateRoutes(implicit, null, listOf(null), WebSearchOptions(), resolver)
        val native = WebSearchOptions(enabled = true, source = "native")
        val row = search.preview(chat, null, native, resolver)
        assertTrue(row.reason, row.available)
        val external = search.preview(chat, null, native.copy(source = "independent"), resolver)
        assertFalse(external.available)
        assertTrue(external.reason!!.contains("手选缓存"))
        val llm = LlmClient(transport, prepareGeminiCache = service::prepareUse)
        val provider = resolver.resolve(chat).copy(streaming = false)
        val request = LlmRequest("closed", provider.protocol, provider.model, listOf(ContextMessage(ChatRole.user, "question")))
        conflict { llm.stream(provider, request).toList() }
        assertEquals(1, calls.size)
        val plan = search.forGeneration(chat, provider, confirmedWebSearch(listOf(row)))
        assertTrue(plan.native && plan.searchEnabled)
        val reply = llm.stream(provider, request.copy(requestId = "open", nativeWebSearch = true)).toList()
        assertTrue(reply.last() is StreamEvent.Done)
        assertEquals(2, calls.size)
        assertEquals(created.resourceName, calls.last().body.getValue("cachedContent").jsonPrimitive.content)
    }

    @Test fun newMessageInTheOrdinaryConversationUsesTheSelectedToolAndHistoryPrefix() = scenario {
        val created = create()
        service.select(chat.id, GeminiCacheGenerationSelection(created.taskId), null)
        val llm = LlmClient(transport, prepareGeminiCache = service::prepareUse)
        val conversation = com.simpletavern.core.conversation.ConversationService(
            core.chats, core.content, core.memory, core.contextBuilder, llm, core.tools, store, UsageStore(db), core.scope,
            prepareSourceTools = { session, member -> core.sourceTools(session, member, false) },
            resolveProvider = { session, member -> resolver.resolve(session, member).copy(streaming = false) })
        val task = conversation.startGeneration(chat.id, "next-user-input")
        while (store.get(task.id)?.status?.isTerminal != true) delay(5)
        val done = store.get(task.id)!!
        assertEquals(done.errorMessage, TaskStatus.SUCCEEDED, done.status)
        assertEquals(2, calls.size)
        val first = calls.first().body
        assertTrue("ask_user" in first.toString() && "first-private-turn" in first.toString())
        val generated = calls.last().body
        assertEquals(created.resourceName, generated.getValue("cachedContent").jsonPrimitive.content)
        assertTrue("latest-private-input" in generated.toString() && "next-user-input" in generated.toString())
        assertFalse("first-private-turn" in generated.toString() || "tools" in generated || "systemInstruction" in generated)
        assertEquals("收到", core.pageMessages(chat.id, 20, 0).last().selected?.content)
    }

    @Test fun memberSettingsAreResolvedBeforePreviewAndCannotShareBindings() = scenario {
        core.saveCharacter(CharacterCard("guest", "客人", createdAt = at, updatedAt = at))
        val group = core.createChat("hero", isGroup = true, memberIds = listOf("hero", "guest"))
        core.saveChat(group.copy(overrides = group.overrides.copy(presetId = preset),
            memberSettings = mapOf("guest" to GroupMemberSettings(model = "gemini-2.5-pro"))))
        val host = service.preview(core, group.id, "hero", false, 600)
        val guest = service.preview(core, group.id, "guest", false, 600)
        assertEquals(model, host.owner.model)
        assertEquals("gemini-2.5-pro", guest.owner.model)
        assertEquals(1, host.toolCount)
        assertEquals(0, guest.toolCount)
        val created = await(service.create(core, host))
        val binding = GeminiCacheGenerationSelection(created.taskId)
        conflict { service.select(group.id, binding, "guest") }
        service.select(group.id, binding, "hero")
        assertNull(service.selection(group.id, "guest"))
        assertEquals(binding, service.selection(group.id, "hero"))
        assertEquals(1, calls.size)
    }

    @Test fun aChangedSelectionStopsAnOlderAutomaticPlanBeforeBilling() = scenario {
        val owner = service.previewOwner(chat.id)
        val old = resolver.resolve(chat).copy(streaming = false, cachePlan = GeminiCachePlan(owner, 3600, true))
        val created = create()
        service.select(chat.id, GeminiCacheGenerationSelection(created.taskId), null)
        val (messages, tools) = core.cachePrefixInputs(chat, null, old)
        val request = LlmRequest("stale-plan", old.protocol, old.model, messages, toolsJson = tools.toString())
        val llm = LlmClient(transport, prepareGeminiCache = service::prepareUse)
        conflict { llm.stream(old, request).toList() }
        assertEquals(1, calls.size)
        service.select(chat.id, null, null)
    }

    @Test fun previewOfExpiredVertexLoginNeedsNeitherATokenRefreshNorAUsablePrivateKey() = scenario {
        val vertex = "vertex-preview"
        val config = """{"providerId":"google-vertex","protocol":"gemini_generate_content","authStyle":"google_service_account",
            "model":"$model","googleVertex":{"projectId":"sample-project","location":"global","apiVersion":"v1"}}"""
        core.savePreset(ModelPreset(vertex, "本机预览", config, at, at))
        val key = VertexAuthService.credentialId(vertex)
        // The synthetic key cannot sign an OAuth exchange. Local inspection must not try.
        val record = """{"clientEmail":"test@example.invalid","privateKey":"fake-private-material","accessToken":"expired","expiresAt":1}"""
        credentials.putSecret(key, record)
        core.saveChat(chat.copy(overrides = chat.overrides.copy(presetId = vertex)))
        val summary = preview()
        assertEquals("bearer", summary.owner.authStyle)
        assertEquals("https://aiplatform.googleapis.com/v1/projects/sample-project/locations/global/publishers/google",
            summary.owner.baseUrl)
        assertEquals(record, credentials.getOAuthSecret(key))
        assertFalse("fake-private-material" in summary.toString())
        credentials.putSecret(key, record.replace("fake-private-material", "rotated-private-material"))
        conflict { service.create(core, summary) }
        assertTrue(calls.isEmpty() && service.page().isEmpty())
    }

    @Test fun remoteToolDiscoveryCannotRunAsAPreviewSideEffect() = scenario {
        val settings = """{"presetId":"$preset","mcpServers":["remote"],
            "mcpServerConfigs":[{"id":"remote","url":"https://example.invalid/mcp","enable":true}]}"""
        core.saveAssistantConfig(AssistantConfig("mcp-test", settings, at))
        val assistant = core.createAssistantChat(AssistantChatBinding("mcp-test"))
        try { service.preview(core, assistant.id, null, false, 600); fail("MCP discovery requires generation") }
        catch (error: StError.Unsupported) { assertTrue("MCP" in error.message) }
        assertTrue(calls.isEmpty() && service.page().isEmpty())
    }

    @Test fun localResourcePaginationKeepsDistinctFrontiersForConditionalBatchCleanup() = scenario {
        val created = List(3) { create() }
        val first = service.resources(chat.id, limit = 2)
        assertEquals(2, first.items.size)
        assertTrue(first.hasMore)
        val next = service.resources(chat.id, afterKey = first.nextKey!!, limit = 2)
        assertEquals(1, next.items.size)
        assertFalse(next.hasMore)
        val entries = (first.items + next.items).map { it.resource }
        assertEquals(created.map { it.taskId }.toSet(), entries.map { it.confirmedTaskId }.toSet())
        assertTrue(entries.all { it.status == "available" })
        assertEquals(3, calls.size) // Local inspection never starts a remote LIST.

        // The user confirmed a batch, but another screen just refreshed the middle row.
        val stale = entries[1]
        val refreshed = await(service.manage(chat.id, stale.confirmedTaskId!!, GET))
        for (item in entries) {
            val reference = item.confirmedTaskId!!
            if (item == stale) conflict {
                service.manage(chat.id, reference, DELETE, expectedFrontier = item.frontierTaskIds)
            } else await(service.manage(chat.id, reference, DELETE, expectedFrontier = item.frontierTaskIds))
        }
        val after = service.resources(chat.id).items.map { it.resource }
        assertEquals(2, after.count { it.status == "deleted" })
        assertEquals(refreshed.taskId, after.single { it.status == "available" }.confirmedTaskId)
        assertEquals(entries.filterNot { it == stale }.map { it.name },
            calls.filter { it.method == "DELETE" }.map { it.path.removePrefix("/v1beta/") })
    }
}
