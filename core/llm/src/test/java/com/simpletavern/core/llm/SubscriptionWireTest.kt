package com.simpletavern.core.llm

import com.simpletavern.core.model.*
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

/** All synthetic responses are returned from an application interceptor before DNS or sockets. */
class SubscriptionWireTest {
    private val protocol = LlmProtocol.OPENAI_RESPONSES
    private val chatgpt = ProviderConfig("oauth:openai-chatgpt:fixture", protocol, "https://api.openai.com/v1",
        "fixture-bearer", "same-model", chatgptSubscription = true, unversionedRoot = true, presetId = "fixture",
        subscriptionScope = "bce489f6-5fac-433a-873b-bb6399aaa13f")
    private val codex = chatgpt.copy(providerId = "oauth:openai-codex:fixture",
        baseUrl = "https://chatgpt.com/backend-api/codex", codexBackend = true, chatgptSubscription = false,
        httpOptions = ProviderHttpOptions("bearer", mapOf("chatgpt-account-id" to "fixture-account")))
    private val xai = chatgpt.copy(providerId = "oauth:xai-oauth:fixture", baseUrl = "https://api.x.ai/v1",
        chatgptSubscription = false, streaming = false)
    private val tools = """[{"type":"function","function":{"name":"lookup"}}]"""
    private val user = ContextMessage(ChatRole.user, "问题")
    private val instructions = ContextMessage(ChatRole.system, "规则")
    private val answer = """{"type":"message","role":"assistant","content":[{"type":"output_text","text":"回答"}]}"""
    private val thought = """{"type":"reasoning","summary":[{"type":"summary_text","text":"摘要"}],"encrypted_content":"opaque-value"}"""
    private val plain = """{"type":"reasoning","summary":[{"type":"summary_text","text":"plaintext-only"}]}"""
    private val emitted = mutableListOf<StreamEvent>()
    private lateinit var sent: Request
    private lateinit var body: JsonObject
    private var connections = 0
    private fun response(vararg items: String) = """{"status":"completed","output":[${items.joinToString(",")}]}"""
    private fun completed(vararg items: String) = """{"type":"response.completed","response":${response(*items)}}"""
    private fun call(id: String, namespace: String = "") =
        """{"type":"function_call","call_id":"$id","name":"lookup","arguments":"{}"$namespace}"""
    private fun transport(frames: List<String>) = OkHttpClient.Builder().addInterceptor { chain ->
        connections++
        sent = chain.request()
        sent.body?.let { payload ->
            val buffer = okio.Buffer()
            payload.writeTo(buffer)
            body = Json.parseToJsonElement(buffer.readUtf8()).jsonObject
        }
        val media = sent.header("Accept")!!
        val text = if (media == "text/event-stream") frames.joinToString("") { "data: $it\n\n" } else frames.single()
        Response.Builder().protocol(Protocol.HTTP_1_1).request(sent).code(200).message("fixture")
            .body(text.toResponseBody(media.toMediaType())).build()
    }.build()

    private fun run(provider: ProviderConfig, vararg frames: String, messages: List<ContextMessage> = listOf(instructions, user),
        extra: Map<String, String> = mapOf("max_tokens" to "128"), web: Boolean = false): ProviderTurn? {
        emitted.clear()
        val request = LlmRequest("fixture", provider.protocol, provider.model, messages, 0.4, 0.6, tools, extra,
            nativeWebSearch = web, nativeWebFetch = false)
        runBlocking { LlmClient(transport(frames.toList())).stream(provider, request).toList(emitted) }
        assertEquals("Bearer ${provider.apiKey}", sent.header("Authorization"))
        return (emitted.last() as StreamEvent.Done).providerTurn
    }

    @Test fun subscriptionsOnlyStreamOnWireAndPublishCompletedChannelsOnce() {
        for (provider in listOf(chatgpt, codex)) {
            run(provider.copy(streaming = false),
                """{"type":"response.reasoning_summary_text.delta","delta":"摘"}""",
                """{"type":"response.reasoning_summary_text.delta","delta":"要"}""",
                """{"type":"response.output_text.delta","delta":"回"}""",
                """{"type":"response.output_text.delta","delta":"答"}""",
                completed(thought, answer))
            assertEquals("${provider.baseUrl}/responses", sent.url.toString())
            assertEquals("text/event-stream", sent.header("Accept"))
            assertEquals(JsonPrimitive(true), body["stream"])
            assertEquals(JsonPrimitive(false), body["store"])
            assertEquals(JsonPrimitive("规则"), body["instructions"])
            assertEquals(1, body["input"]!!.jsonArray.size)
            assertTrue("reasoning.encrypted_content" in body["include"].toString())
            assertTrue(body.keys.intersect(setOf("temperature", "top_p", "max_output_tokens")).isEmpty())
            assertEquals(listOf("摘要" to true, "回答" to false),
                emitted.filterIsInstance<StreamEvent.Delta>().map { it.text to it.reasoning })
        }
        assertEquals("fixture-account", sent.header("chatgpt-account-id"))
        val log = HttpLog.entries().first()
        assertFalse("fixture-account" in log.requestHeaders.toString() || "fixture-bearer" in log.requestHeaders.toString())
    }

    @Test fun completionOnlySseAndOrdinaryXaiJsonRespectDifferentTransportAndSamplingSettings() {
        run(chatgpt, completed(thought, answer), extra = mapOf("prompt_cache_options" to """{"mode":"explicit"}"""))
        assertEquals(listOf("摘要", "回答"), emitted.filterIsInstance<StreamEvent.Delta>().map { it.text })
        assertEquals(JsonPrimitive("规则"), body["instructions"])
        assertFalse("prompt_cache_options" in body)
        run(xai, response(thought, answer))
        assertEquals("https://api.x.ai/v1/responses", sent.url.toString())
        assertEquals("application/json", sent.header("Accept"))
        assertEquals(JsonPrimitive(false), body["stream"])
        assertEquals(JsonPrimitive(0.4), body["temperature"])
        assertEquals(JsonPrimitive(0.6), body["top_p"])
        assertEquals(JsonPrimitive(128), body["max_output_tokens"])
        assertEquals(JsonPrimitive("function"), body["tools"]!!.jsonArray.single().jsonObject["type"])
        assertEquals(listOf("摘要", "回答"), emitted.filterIsInstance<StreamEvent.Delta>().map { it.text })
    }

    @Test fun onlyKnownSameRouteEncryptedReasoningCanReplayAndHistoryEditsWin() {
        val original = run(chatgpt, completed(plain, thought, answer))!!
        assertTrue(original.sourceFingerprint!!.matches(Regex("[0-9a-f]{64}")))
        assertTrue("plaintext-only" in original.contentJson)
        assertFalse(chatgpt.subscriptionScope!! in Json.encodeToString(ProviderTurn.serializer(), original))
        assertFalse(chatgpt.subscriptionScope!! in body.toString())
        fun replay(provider: ProviderConfig, turn: ProviderTurn, text: String = "回答"): String {
            val history = listOf(ContextMessage(ChatRole.reasoning, "foreign-thought"),
                ContextMessage(ChatRole.assistant, text, providerTurn = turn, reasoningContent = "foreign-thought"), user)
            run(provider, completed(answer), messages = history)
            return body["input"].toString()
        }
        val refreshed = chatgpt.copy(apiKey = "new-bearer", httpOptions = ProviderHttpOptions("bearer",
            credentialMaterials = listOf("new-refresh")))
        val resumed = replay(refreshed, original)
        assertTrue("opaque-value" in resumed && "回答" in resumed)
        assertFalse("plaintext-only" in resumed || "foreign-thought" in resumed)
        val edited = replay(chatgpt, original, "新正文")
        assertTrue("新正文" in edited)
        assertFalse("opaque-value" in edited || "回答" in edited)
        for (provider in listOf(codex, chatgpt.copy(presetId = "different"),
            chatgpt.copy(providerId = "oauth:openai-chatgpt:other"), chatgpt.copy(model = "different"),
            chatgpt.copy(subscriptionScope = "a679dda7-71d1-452d-8926-7a0947e59a89"),
            xai.copy(streaming = true))) {
            val input = replay(provider, original)
            assertTrue("回答" in input)
            assertFalse("opaque-value" in input || "foreign-thought" in input || "plaintext-only" in input)
        }
        assertFalse("opaque-value" in replay(chatgpt, original.copy(sourceFingerprint = null)))
        val legacy = Json.decodeFromString(ProviderTurn.serializer(),
            """{"protocol":${Json.encodeToString(LlmProtocol.serializer(), protocol)},"model":"same-model","contentJson":"[]"}""")
        assertNull(legacy.sourceFingerprint)
    }

    @Test fun sameNameCallsReplayInTheirNamespaceAndResultsKeepOriginalOrder() {
        val turn = run(chatgpt, completed(thought, call("a"), call("b", ""","namespace":"simpletavern"""")))!!
        assertEquals(listOf("a", "b"), emitted.filterIsInstance<StreamEvent.ToolCall>().map { it.callId })
        for (saved in listOf(turn, turn.copy(sourceFingerprint = null))) {
            val canonical = listOf("a", "b").joinToString(",", "[", "]") {
                """{"id":"$it","type":"function","function":{"name":"lookup","arguments":"{}"}}"""
            }
            run(chatgpt, completed(answer), messages = listOf(
                ContextMessage(ChatRole.assistant, "", toolCallsJson = canonical, providerTurn = saved),
                ContextMessage(ChatRole.tool, "二", toolCallId = "b"), ContextMessage(ChatRole.tool, "一", toolCallId = "a")),
                web = true)
            val declarations = body["tools"]!!.jsonArray.map { it.jsonObject }
            assertEquals("simpletavern", declarations.first()["name"]!!.jsonPrimitive.content)
            assertEquals("namespace", declarations.first()["type"]!!.jsonPrimitive.content)
            assertEquals("web_search", declarations.last()["type"]!!.jsonPrimitive.content)
            val input = body["input"]!!.jsonArray.map { it.jsonObject }
            assertEquals(saved.sourceFingerprint != null, "opaque-value" in input.toString())
            val functions = input.filter { it["type"] == JsonPrimitive("function_call") }
            assertEquals(2, functions.size)
            assertTrue(functions.all { it["namespace"] == JsonPrimitive("simpletavern") })
            assertEquals(listOf("一", "二"), input.takeLast(2).map { it["output"]!!.jsonPrimitive.content })
            assertTrue(input.takeLast(2).none { "namespace" in it })
        }
    }

    @Test fun onlyFinishedMatchingArgumentFragmentsCanDispatch() {
        val start = """{"type":"response.output_item.added","output_index":0,"item":{"id":"call","type":"function_call","name":"lookup","call_id":"a","arguments":""}}"""
        val done = """{"type":"response.function_call_arguments.done","output_index":0,"item_id":"call","arguments":"{}"}"""
        val item = """{"id":"call","type":"function_call","name":"lookup","call_id":"a","arguments":"{}"}"""
        val finish = """{"type":"response.output_item.done","output_index":0,"item":$item}"""
        val end = completed(item)
        val fragment = """{"type":"response.function_call_arguments.delta","output_index":0,"item_id":"call","delta":"{}"}"""
        for (before in listOf(listOf(start, done), listOf(start, fragment, done), listOf(start, fragment))) {
            run(chatgpt, *before.toTypedArray(), finish, end)
            assertEquals("a", emitted.filterIsInstance<StreamEvent.ToolCall>().single().callId)
        }
        for (bad in listOf(listOf(start, fragment, done.replace("{}", "[]")), listOf(start, done, fragment),
            listOf(start, done.replace("\"call\"", "\"other\"")), listOf(start, done, finish, finish))) {
            assertThrows(StError.Provider::class.java) { run(chatgpt, *bad.toTypedArray(), finish, end) }
            assertTrue(emitted.isEmpty())
        }
    }

    @Test fun incompleteOrForeignBatchNeverPublishesBufferedAnswerOrRunsToolsAndNeverRetries() {
        for (bad in listOf("[DONE]", """{"type":"response.incomplete"}""",
            completed(call("a"), call("a")), completed(call("a"), call("b", ""","namespace":"unrelated"""")),
            completed(call("a"), call("b", ""","status":"in_progress"""")))) {
            val n = connections
            assertThrows(StError.Provider::class.java) {
                run(chatgpt.copy(streaming = false), """{"type":"response.output_text.delta","delta":"partial"}""", bad)
            }
            assertEquals(n + 1, connections)
            assertTrue(emitted.isEmpty())
        }
        val before = connections
        assertThrows(StError.Unsupported::class.java) {
            run(chatgpt, completed(answer), extra = mapOf("image_generation" to "{}"))
        }
        assertEquals(before, connections)
    }

    @Test fun copilotUsesItsUnversionedRootAndTheConfiguredProtocol() {
        val copilot = xai.copy(providerId = "oauth:github-copilot:fixture", baseUrl = "https://api.individual.githubcopilot.com",
            httpOptions = ProviderHttpOptions("bearer", mapOf("copilot-integration-id" to "fixture-integration")))
        run(copilot, response(answer))
        assertEquals("https://api.individual.githubcopilot.com/responses", sent.url.toString())
        assertEquals("fixture-integration", sent.header("copilot-integration-id"))
        val chat = copilot.copy(protocol = LlmProtocol.OPENAI_COMPATIBLE)
        run(chat, """{"choices":[{"message":{"role":"assistant","content":"回答"},"finish_reason":"stop"}]}""")
        assertEquals("https://api.individual.githubcopilot.com/chat/completions", sent.url.toString())
        assertEquals("回答", emitted.filterIsInstance<StreamEvent.Delta>().single().text)
    }

    @Test fun copilotClaudeKeepsSignedHistoryOnlyForTheSameLoginAndLoadsTheAccountDirectory() {
        val claude = xai.copy(providerId = "oauth:github-copilot:fixture", baseUrl = "https://api.business.githubcopilot.com",
            protocol = LlmProtocol.ANTHROPIC_MESSAGES, httpOptions = ProviderHttpOptions("bearer"))
        val payload = """{"content":[{"type":"thinking","thinking":"分析","signature":"private-signed-state"},
            {"type":"text","text":"回答"}],"stop_reason":"end_turn"}"""
        val turn = run(claude, payload)!!
        assertEquals("https://api.business.githubcopilot.com/messages", sent.url.toString())
        assertNotNull(turn.sourceFingerprint)
        val history = listOf(user, ContextMessage(ChatRole.assistant, "回答", providerTurn = turn), user)
        run(claude, payload, messages = history)
        assertTrue("private-signed-state" in body.toString())
        run(claude.copy(subscriptionScope = "next-login"), payload, messages = history)
        assertFalse("private-signed-state" in body.toString())
        assertTrue("回答" in body.toString())
        val directory = runBlocking {
            val json = """{"data":[{"id":"choice","name":"available"}]}"""
            ProviderModelClient(transport(listOf(json))).list(claude)
        }
        assertEquals(claude.protocol, directory.protocol)
        assertEquals("available", directory.models.single().name)
        assertEquals("https://api.business.githubcopilot.com/models", sent.url.toString())
        assertNull(sent.header("anthropic-version"))
    }

    @Test fun subscriptionModelListingRespectsVisibilityAndSupportsRegularOpenAiModels() {
        fun models(json: String) = runBlocking {
            ProviderModelClient(transport(listOf(json))).list(chatgpt).models.map { it.id }
        }
        assertEquals(listOf("listed"), models("""{"models":[{"slug":"listed","visibility":"list"},{"slug":"hidden","visibility":"hide"}]}"""))
        assertEquals("https://api.openai.com/v1/models", sent.url.toString())
        assertEquals("Bearer fixture-bearer", sent.header("Authorization"))
        assertEquals(listOf("normal"), models("""{"data":[{"id":"normal"}]}"""))
        assertTrue(models("""{"models":[],"data":[{"id":"hidden"}]}""").isEmpty())
    }
}
