package com.simpletavern.core.api

import com.simpletavern.core.llm.*
import com.simpletavern.core.model.*
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okio.buffer
import okio.source
import org.junit.Assert.*
import org.junit.Test

class PromptCacheWireTest {
    private val chat = ChatSession("chat", "lin", createdAt = "2026-01-01T00:00:00Z", updatedAt = "2026-01-01T00:00:00Z")
    private val messages = listOf(
        ContextMessage(ChatRole.system, "第一段"), ContextMessage(ChatRole.system, "第二段"),
        ContextMessage(ChatRole.user, "之前"), ContextMessage(ChatRole.assistant, "好的"), ContextMessage(ChatRole.user, "最新"),
    )
    private val tools = """[{"type":"function","function":{"name":"lookup"}},{"type":"function","function":{"name":"lookup_more"}}]"""
    private val points = """{"mode":"explicit","ttl":"5m","breakpoints":["system","tools","history_tail"]}"""
    private val openAi = "https://api.openai.com/v1"
    private val dashScope = "https://dashscope.aliyuncs.com/compatible-mode/v1"
    private val bedrock = "https://bedrock-runtime.us-east-1.amazonaws.com"
    private val google = "https://generativelanguage.googleapis.com/v1beta"
    private val chatApi = LlmProtocol.OPENAI_COMPATIBLE
    private val claudeApi = LlmProtocol.ANTHROPIC_MESSAGES
    private val converse = LlmProtocol.BEDROCK_CONVERSE
    private val gemini = LlmProtocol.GEMINI_GENERATE_CONTENT

    private fun plan(protocol: LlmProtocol, url: String, model: String, policy: String?, catalog: String? = null,
        session: ChatSession = chat, actor: String? = null) = ProviderPromptCacheSettings.select(
        buildJsonObject { if (policy != null) put("promptCache", Json.parseToJsonElement(policy)) },
        protocol, url, model, catalog, session, actor)

    private data class Wire(val body: JsonObject, val usage: UsageTokens?)

    /** Build with the official adapter and real request encoder. Rewrite every URL to a one-shot
     * loopback listener before OkHttp performs route selection, and never use the system proxy. */
    private fun send(protocol: LlmProtocol, url: String, model: String, policy: String,
        history: List<ContextMessage> = messages, catalog: String? = null): Wire = runBlocking {
        val selected = plan(protocol, url, model, policy, catalog)
        val provider = ProviderConfig("fixture", protocol, url, "fake-key", model, streaming = false,
            bedrockBackend = url == bedrock, httpOptions = ProviderHttpOptions(if (url == bedrock) "bearer" else null),
            extra = GenerationParameters.extras(selected.params),
            chatCacheBreakpoints = selected.preview?.takeIf { it.explicitMarkers }?.breakpoints.orEmpty().toSet())
        val response = when (protocol) {
            LlmProtocol.OPENAI_COMPATIBLE -> """{"choices":[{"message":{"content":"好"},"finish_reason":"stop"}],"usage":{"prompt_tokens":2030,"prompt_tokens_details":{"cached_tokens":1240,"cache_creation_input_tokens":630}}}"""
            LlmProtocol.OPENAI_RESPONSES -> """{"status":"completed","output":[]}"""
            LlmProtocol.ANTHROPIC_MESSAGES -> """{"content":[{"type":"text","text":"好"}],"stop_reason":"end_turn","usage":{"input_tokens":2,"output_tokens":1}}"""
            LlmProtocol.BEDROCK_CONVERSE -> """{"output":{"message":{"role":"assistant","content":[{"text":"好"}]}},"stopReason":"end_turn"}"""
            LlmProtocol.GEMINI_GENERATE_CONTENT -> """{"candidates":[{"content":{"parts":[{"text":"好"}]},"finishReason":"STOP"}]}"""
        }.toByteArray()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val captured = async(Dispatchers.IO) {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    val source = socket.getInputStream().source().buffer()
                    var length = 0L
                    while (true) {
                        val line = source.readUtf8LineStrict()
                        if (line.isEmpty()) break
                        if (line.startsWith("content-length:", true)) length = line.substringAfter(':').trim().toLong()
                    }
                    val json = Json.parseToJsonElement(source.readUtf8(length)).jsonObject
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${response.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(response)
                        flush()
                    }
                    json
                }
            }
            val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).addInterceptor { chain ->
                val request = chain.request().newBuilder().url("http://127.0.0.1:${server.localPort}/fixture").build()
                chain.proceed(request)
            }.build()
            val request = LlmRequest("request", protocol, model, history, toolsJson = tools, extra = provider.extra)
            val events = LlmClient(client).stream(provider, request).toList()
            Wire(captured.await(), (events.last() as StreamEvent.Done).usage)
        }
    }

    private fun JsonObject.blocks(key: String) = getValue(key).jsonArray.map { it.jsonObject }

    @Test fun dashScopeMarksOnlyFirstSystemAndLastUserAndRecordsItsCacheCreationTokens() {
        val config = """{"mode":"auto","explicitMarkers":true,"breakpoints":["system","history_tail"]}"""
        val wire = send(chatApi, dashScope, "qwen-plus", config)
        val rows = wire.body.blocks("messages")
        for (i in listOf(0, 4)) {
            val text = rows[i].blocks("content").single()
            assertEquals(messages[i].content, text.getValue("text").jsonPrimitive.content)
            assertEquals("""{"type":"ephemeral"}""", text.getValue("cache_control").toString())
        }
        for (i in 1..3) assertEquals(JsonPrimitive(messages[i].content), rows[i]["content"])
        assertTrue(wire.body.keys.none { "cache" in it.lowercase() })
        assertEquals(630L, wire.usage?.cacheWriteInputTokens)
        assertEquals(1240L, wire.usage?.cacheReadInputTokens)
        assertTrue(plan(chatApi, dashScope, "qwen-plus", """{"mode":"explicit"}""").preview!!.explicitMarkers)
        assertTrue(plan(chatApi, "https://example.test", "qwen-plus", config, "qwen-token-plan").preview!!.explicitMarkers)
    }

    @Test fun dashScopeCacheMarkersDoNotDisturbParallelSameNameToolsOrTheirResponseOrder() {
        val calls = """[{"id":"a","type":"function","function":{"name":"lookup","arguments":"{}"}},
            {"id":"b","type":"function","function":{"name":"lookup","arguments":"{}"}}]"""
        val history = messages + listOf(
            ContextMessage(ChatRole.assistant, "", toolCallsJson = calls, reasoningContent = "private-reasoning"),
            ContextMessage(ChatRole.tool, "second", toolCallId = "b"),
            ContextMessage(ChatRole.tool, "first", toolCallId = "a"),
        )
        val body = send(chatApi, dashScope, "qwen-plus", points, history).body
        val rows = body.blocks("messages")
        assertEquals(messages.size + 3, rows.size)
        assertTrue("cache_control" in rows[4].blocks("content").single())
        assertEquals(Json.parseToJsonElement(calls), rows[5]["tool_calls"])
        assertEquals(listOf("a", "b"), rows.takeLast(2).map { it.getValue("tool_call_id").jsonPrimitive.content })
        assertEquals(listOf("first", "second"), rows.takeLast(2).map { it.getValue("content").jsonPrimitive.content })
        assertTrue(rows.takeLast(3).all { "cache_control" !in it.toString() })
        assertFalse("private-reasoning" in body.toString())
    }

    @Test fun implicitOffAndMissingCacheAreDistinctAndLookalikeUrlsCannotOptIn() {
        assertNull(plan(chatApi, dashScope, "qwen", null).preview)
        for (mode in listOf("off", "implicit")) {
            val policy = """{"mode":"$mode","explicitMarkers":true}"""
            val preview = plan(chatApi, dashScope, "qwen", policy).preview!!
            assertEquals(mode, preview.mode)
            assertFalse(preview.explicitMarkers)
            assertFalse("cache_control" in send(chatApi, dashScope, "qwen", policy).body.toString())
        }
        for (url in listOf("https://dashscope.aliyuncs.com.other.example/v1", "https://example.org/dashscope",
            "http://dashscope.aliyuncs.com/v1", "https://dashscope.aliyuncs.com@other.example/v1")) {
            assertFalse(promptCacheCapabilities(chatApi, url, "qwen").explicitMarkers)
            assertThrows(StError.Unsupported::class.java) { plan(chatApi, url, "qwen", """{"explicitMarkers":true}""") }
        }
        val off = ProviderPromptCacheSettings.select(Json.parseToJsonElement(
            """{"promptCache":{"mode":"off"},"prompt_cache_key":"old","cache_control":{},"temperature":0.5}""").jsonObject,
            chatApi, openAi, "gpt-5.4", "openai", chat, null)
        assertEquals(setOf("temperature"), off.params.keys)
    }

    @Test fun openAiScopesRespectSessionSpeakerNamespaceAndOptOutWithoutLeakingCustomKeysInPreview() {
        fun key(selector: String, session: ChatSession = chat, actor: String? = null) =
            plan(chatApi, openAi, "gpt-5.4", """{"mode":"implicit","cacheKey":"$selector"}""",
                session = session, actor = actor).params["prompt_cache_key"]
        val other = chat.copy(id = "other")
        assertNotEquals(key("per_chat"), key("per_chat", other))
        assertEquals(key("per_character"), key("per_character", other))
        assertNotEquals(key("per_character"), key("per_character", actor = "xia"))
        assertEquals(key("global"), key("global", other))
        assertNotEquals(key("global"), key("global", chat.copy(sourceNamespace = "import")))
        assertNull(key("off"))
        val custom = """{"mode":"explicit","cacheKey":"private-key","ttl":"6h"}"""
        val preview = plan(chatApi, openAi, "gpt-5.4", custom).preview!!
        assertEquals("custom", preview.cacheKey)
        assertFalse("private-key" in preview.toString())
        assertEquals("implicit", preview.mode)
        val body = send(chatApi, openAi, "gpt-5.4", custom).body
        assertEquals(JsonPrimitive("private-key"), body["prompt_cache_key"])
        assertEquals(JsonPrimitive("24h"), body["prompt_cache_retention"])
        assertFalse("prompt_cache_options" in body)
        val disabled = send(chatApi, openAi, "gpt-5.4", """{"mode":"implicit","cacheKey":null}""").body
        assertFalse("prompt_cache_key" in disabled)
        assertFalse("prompt_cache_retention" in disabled)
    }

    @Test fun responsesUsesOnlyLastDeveloperBlockAndNoChatRetentionFields() {
        val body = send(LlmProtocol.OPENAI_RESPONSES, openAi, "gpt-5.6", points).body
        val input = body.blocks("input")
        val options = body.getValue("prompt_cache_options").jsonObject
        assertEquals(JsonPrimitive("explicit"), options["mode"])
        assertEquals(JsonPrimitive("30m"), options["ttl"])
        assertFalse("prompt_cache_retention" in body)
        assertFalse("cache_breakpoints" in body)
        assertEquals(JsonPrimitive("developer"), input[1]["role"])
        assertFalse("prompt_cache_breakpoint" in input[0].blocks("content").single())
        assertTrue("prompt_cache_breakpoint" in input[1].blocks("content").single())
    }

    @Test fun claudeMarksSystemLastToolAndHistoryWithACommonTtl() {
        val body = send(claudeApi, "https://api.anthropic.com", "claude", points.replace("5m", "3600s")).body
        val marker = body.getValue("cache_control")
        assertEquals(JsonPrimitive("1h"), marker.jsonObject["ttl"])
        assertEquals(marker, body.blocks("system").single()["cache_control"])
        assertEquals(marker, body.blocks("tools").last()["cache_control"])
        assertNull(body.blocks("tools").first()["cache_control"])
        val auto = send(claudeApi, "https://api.anthropic.com", "claude", """{"mode":"implicit"}""").body
        assertEquals(JsonPrimitive("5m"), auto.getValue("cache_control").jsonObject["ttl"])
        assertTrue(auto["system"] is JsonPrimitive)
    }

    @Test fun bedrockInvokeAndConverseUseNativeBlockMarkersAndHonorNovaLimits() {
        val invoke = send(claudeApi, bedrock, "anthropic.claude", points).body
        assertFalse("cache_control" in invoke)
        val tail = invoke.blocks("messages").last().blocks("content").last()
        assertEquals("""{"type":"ephemeral"}""", tail.getValue("cache_control").toString())
        val body = send(converse, bedrock, "us.anthropic.claude", points.replace("5m", "1h")).body
        assertFalse("cache_control" in body.toString())
        val point = body.blocks("system").last().getValue("cachePoint")
        assertEquals(JsonPrimitive("1h"), point.jsonObject["ttl"])
        assertEquals(point, body.getValue("toolConfig").jsonObject.blocks("tools").last()["cachePoint"])
        assertEquals(point, body.blocks("messages").last().blocks("content").last()["cachePoint"])
        assertThrows(StError.Unsupported::class.java) { plan(converse, bedrock, "amazon.nova-lite", points) }
        assertThrows(StError.Unsupported::class.java) {
            plan(converse, bedrock, "amazon.nova-lite", """{"mode":"explicit","ttl":"1h"}""")
        }
    }

    @Test fun geminiKeepsExplicitIntentOutsideGenerationParametersAndNeverOptsInAutomatically() {
        val selected = plan(gemini, google, "gemini", points)
        assertEquals(300L, selected.gemini!!.ttlSeconds)
        assertTrue(selected.gemini!!.historyTail)
        assertTrue(selected.params.isEmpty())
        for (mode in listOf("auto", "off", "implicit", "best_effort")) {
            val policy = """{"mode":"$mode"}"""
            assertNull(plan(gemini, google, "gemini", policy).gemini)
            val body = send(gemini, google, "gemini", policy).body
            assertFalse("cachedContent" in body)
            assertFalse("promptCache" in body.toString())
            assertEquals(2, body.blocks("tools").single().blocks("functionDeclarations").size)
        }
    }
}
