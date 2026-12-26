package com.simpletavern.core.llm

import com.simpletavern.core.model.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class ParallelToolCallsTest {
    private val tools = """[{"type":"function","function":{"name":"lookup","parameters":{"type":"object","properties":{"town":{"type":"string"}}}}}]"""
    private val question = ContextMessage(ChatRole.user, "查两座城市")
    private val gemini = ProviderConfig("test", LlmProtocol.GEMINI_GENERATE_CONTENT,
        "https://generativelanguage.googleapis.com", "fixture-key", "gemini-3-pro")
    private val deepSeek = ProviderConfig("test", LlmProtocol.OPENAI_COMPATIBLE,
        "https://api.deepseek.com/v1", "fixture-key", "deepseek-flash")
    private val bodies = mutableListOf<JsonObject>()
    private val received = mutableListOf<StreamEvent>()
    private val calls get() = received.filterIsInstance<StreamEvent.ToolCall>()
    private val done get() = received.last() as StreamEvent.Done

    /** Intercept before DNS/transport. Both stream and non-stream responses run the actual wire codec. */
    private fun exchange(
        p: ProviderConfig, frames: List<String>, messages: List<ContextMessage> = listOf(question),
        definitions: String? = tools,
    ) {
        received.clear()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val buffer = okio.Buffer()
            request.body!!.writeTo(buffer)
            bodies += Json.parseToJsonElement(buffer.readUtf8()).jsonObject
            val raw = if (p.streaming) frames.joinToString("") { "data: $it\n\n" } else frames.single()
            val mime = if (p.streaming) "text/event-stream" else "application/json"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(raw.toResponseBody(mime.toMediaType())).build()
        }.build()
        val req = LlmRequest("turn", p.protocol, p.model, messages, toolsJson = definitions)
        runBlocking { LlmClient(http).stream(p, req).collect { received += it } }
    }

    private fun replay(): List<ContextMessage> {
        val raw = buildJsonArray {
            for (call in calls) add(buildJsonObject {
                put("type", "function")
                put("id", call.callId)
                put("function", buildJsonObject { put("name", call.name); put("arguments", call.argumentsJson) })
            })
        }
        val deltas = received.filterIsInstance<StreamEvent.Delta>()
        val assistant = ContextMessage(ChatRole.assistant, deltas.filterNot { it.reasoning }.joinToString("") { it.text },
            toolCallsJson = raw.toString(), providerTurn = done.providerTurn,
            reasoningContent = deltas.filter { it.reasoning }.joinToString("") { it.text })
        val reversed = calls.mapIndexed { index, call ->
            ContextMessage(ChatRole.tool, """{"result":$index}""", toolCallId = call.callId)
        }.reversed()
        return listOf(question, assistant) + reversed
    }

    private val first = """{"functionCall":{"name":"lookup","args":{"town":"泉州"}},"thoughtSignature":"sig-1"}"""
    private val second = """{"functionCall":{"name":"lookup","args":{"town":"苏州"}}}"""
    private fun geminiFrame(parts: String, finish: Boolean = true): String {
        val status = if (finish) ""","finishReason":"STOP"""" else ""
        return """{"candidates":[{"index":0,"content":{"role":"model","parts":[$parts]}$status}]}"""
    }
    private val geminiEnd = geminiFrame("""{"text":"完成"}""")

    @Test fun geminiStreamPreservesEverySignedPartAndReordersSameNameResultsWithoutSendingLocalIds() {
        val thought = """{"text":"查询","thought":true,"thoughtSignature":"sig-thought"}"""
        val intro = """{"text":"稍等"}"""
        val tail = """{"text":"","thoughtSignature":"sig-tail"}"""
        exchange(gemini, listOf(geminiFrame("$thought,$intro,$first", false), geminiFrame("$second,$tail")))
        assertEquals(listOf("turn:gemini:0", "turn:gemini:1"), calls.map { it.callId })
        val original = Json.parseToJsonElement("[$thought,$intro,$first,$second,$tail]")
        assertEquals(original, Json.parseToJsonElement(done.providerTurn!!.contentJson))
        exchange(gemini, listOf(geminiEnd), replay())
        val body = bodies.last()
        assertFalse("toolConfig" in body)
        val contents = body.getValue("contents").jsonArray
        assertEquals(3, contents.size)
        assertEquals(original, contents[1].jsonObject["parts"])
        val results = contents[2].jsonObject.getValue("parts").jsonArray.map { it.jsonObject.getValue("functionResponse").jsonObject }
        assertTrue(results.all { it.getValue("name").jsonPrimitive.content == "lookup" && "id" !in it })
        assertEquals(listOf(0, 1), results.map { it.getValue("response").jsonObject.getValue("result").jsonPrimitive.int })
    }

    @Test fun geminiNonStreamKeepsExplicitIdsAndDoesNotInventMissingOnes() {
        val provider = gemini.copy(streaming = false)
        val withId = first.replace(""""name":""", """"id":"native-a","name":""")
        exchange(provider, listOf(geminiFrame("$withId,$second")))
        assertEquals(listOf("native-a", "turn:gemini:1"), calls.map { it.callId })
        exchange(provider, listOf(geminiEnd), replay())
        val contents = bodies.last().getValue("contents").jsonArray
        val parts = contents[2].jsonObject.getValue("parts").jsonArray
        assertEquals("native-a", parts[0].jsonObject.getValue("functionResponse").jsonObject.getValue("id").jsonPrimitive.content)
        assertFalse("id" in parts[1].jsonObject.getValue("functionResponse").jsonObject)
        assertEquals("sig-1", contents[1].jsonObject.getValue("parts").jsonArray[0].jsonObject.getValue("thoughtSignature").jsonPrimitive.content)
    }

    private val end = """{"choices":[{"index":0,"delta":{"content":"完成"},"finish_reason":"stop"}]}"""
    private val fullA = """{"id":"a","type":"function","function":{"name":"lookup","arguments":"{\"town\":\"泉州\"}"}}"""
    private val fullB = """{"id":"b","type":"function","function":{"name":"lookup","arguments":"{\"town\":\"苏州\"}"}}"""
    private fun batch(entries: String, key: String = "delta") =
        """{"choices":[{"index":0,"$key":{"reasoning_content":"查两次","tool_calls":[$entries]},"finish_reason":"tool_calls"}]}"""

    @Test fun deepSeekSseJoinsInterleavedFragmentsByIndexAndReplaysAllAssistantReasoning() {
        exchange(deepSeek, listOf(
            """{"choices":[{"index":0,"delta":{"reasoning_content":"先想\n","tool_calls":[
                {"index":1,"id":"b","type":"function","function":{"name":"lookup","arguments":"{\"town\":"}},
                {"index":0,"id":"a","type":"function","function":{"name":"look","arguments":"{\"town\":"}}]}}]}""".trimIndent().replace("\n", ""),
            batch("""{"index":0,"id":"","function":{"name":"up","arguments":"\"泉州\"}"}},{"index":1,"function":{"arguments":"\"苏州\"}"}}"""),
            """{"choices":[],"usage":{"total_tokens":44}}""", "[DONE]",
        ))
        assertEquals(listOf("a", "b"), calls.map { it.callId })
        assertEquals(listOf("""{"town":"泉州"}""", """{"town":"苏州"}"""), calls.map { it.argumentsJson })
        assertEquals(44L, done.usage?.totalTokens)
        val previous = ContextMessage(ChatRole.assistant, "早安", reasoningContent = "第一轮")
        val history = listOf(previous) + replay()
        exchange(deepSeek, listOf(end), history)
        val body = bodies.last()
        assertFalse("parallel_tool_calls" in body)
        val messages = body.getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals("第一轮", messages[0].getValue("reasoning_content").jsonPrimitive.content)
        assertEquals("先想\n查两次", messages[2].getValue("reasoning_content").jsonPrimitive.content)
        assertEquals(listOf("a", "b"), messages.takeLast(2).map { it.getValue("tool_call_id").jsonPrimitive.content })
        assertFalse(messages.last().containsKey("reasoning_content"))
    }

    @Test fun deepSeekNonStreamingUsesArrayOrderAndReplaysOnlyToEligibleConnections() {
        val provider = deepSeek.copy(streaming = false)
        exchange(provider, listOf(batch("$fullA,$fullB", "message")))
        assertEquals(listOf("a", "b"), calls.map { it.callId })
        val history = replay()
        val gateway = deepSeek.copy(baseUrl = "https://api.deepseek.com.example/v1")
        exchange(gateway, listOf(end), history)
        assertFalse("reasoning_content" in bodies.last().toString())
        exchange(deepSeek, listOf(end), history, definitions = null)
        assertFalse("reasoning_content" in bodies.last().toString())
        exchange(gateway.copy(replayReasoning = true), listOf(end), history)
        assertEquals("查两次", bodies.last().getValue("messages").jsonArray[1].jsonObject.getValue("reasoning_content").jsonPrimitive.content)
    }

    private fun rejectsWholeBatch(provider: ProviderConfig, vararg frames: String) {
        val error = runCatching { exchange(provider, frames.toList()) }.exceptionOrNull()
        assertTrue("provider error expected, received $error", error is StError.Provider || error is StError.Unsupported)
        assertTrue(received.none { it is StreamEvent.ToolCall || it is StreamEvent.Done })
    }

    @Test fun geminiDoesNotExecuteAValidPrefixOfAnInvalidBatch() {
        val prefix = geminiFrame(first, false)
        for (bad in listOf(
            """{"functionCall":false}""",
            """{"functionCall":{"name":"lookup","args":[]}}""",
            """{"functionCall":{"name":"lookup","id":34}}""",
            """{"functionCall":{"name":"lookup","partialArgs":[]}}""",
            """{"functionCall":{"name":"lookup","willContinue":true}}""",
            """{"functionCall":{"name":"unknown"}}""",
        )) rejectsWholeBatch(gemini, prefix, geminiFrame(bad))
        val duplicate = """{"functionCall":{"name":"lookup","id":"a","args":{}}}"""
        rejectsWholeBatch(gemini, geminiFrame("$duplicate,$duplicate"))
        rejectsWholeBatch(gemini, prefix)
        rejectsWholeBatch(gemini, prefix, geminiFrame(second).replace("\"index\":0", "\"index\":1"))
        rejectsWholeBatch(gemini, geminiFrame(first), geminiFrame(second))
    }

    @Test fun deepSeekRejectsDuplicateMissingAndOverflowedIndexesMalformedArgumentsOrConflictingIds() {
        fun withIndex(call: String, index: String) = """{"index":$index,""" + call.drop(1)
        val a = withIndex(fullA, "0")
        val b = withIndex(fullB, "1")
        for (bad in listOf(
            withIndex(fullB, "0"), withIndex(fullB, "-1"), withIndex(fullB, "4294967297"),
            withIndex(fullB, "2"), withIndex(fullB, "64"), fullB, "false",
            b.replace(""""b"""", """"a""""), b.replace("lookup", "unknown"),
            b.replace("function", "custom"), b.replace("\\\"苏州\\\"}", "\\\"苏州\\\""),
        )) rejectsWholeBatch(deepSeek, batch("$a,$bad"))
        rejectsWholeBatch(deepSeek, """{"choices":[{"delta":{"tool_calls":[$a]}}]}""", batch(withIndex(fullB, "0")))
        rejectsWholeBatch(deepSeek.copy(streaming = false), batch("$fullA,$fullA", "message"))
        rejectsWholeBatch(deepSeek, batch("$a,$b").replaceFirst("\"index\":0", "\"index\":1"))
    }

    @Test fun overBudgetLaterArgumentsCannotLeaveASideEffectFromTheFirstCall() {
        // Shorter than the parser's character limit but over the runtime's UTF-8 byte limit.
        val oversized = fullB.replace("苏州", "苏".repeat(333_334))
        rejectsWholeBatch(deepSeek.copy(streaming = false), batch("$fullA,$oversized", "message"))
        // Each item fits separately. Their canonical history would be unreadable on the next turn.
        val large = """{"text":"${"x".repeat(850_000)}"}"""
        val calls = List(5) { StreamEvent.ToolCall("id-$it", "lookup", large) }
        assertThrows(StError.Provider::class.java) { ProtocolMessages.checkCallBudgets(calls) }
    }

    @Test fun bothProtocolsRejectMissingDuplicateAndOrphanResultsBeforeSending() {
        for (p in listOf(gemini, deepSeek)) {
            if (p === gemini) exchange(p, listOf(geminiFrame("$first,$second")))
            else exchange(p.copy(streaming = false), listOf(batch("$fullA,$fullB", "message")))
            val history = replay()
            val count = bodies.size
            for (bad in listOf(history.dropLast(1), history.dropLast(1) + history[2], history + history[2], listOf(history.last()))) {
                val error = runCatching { exchange(p, emptyList(), bad) }.exceptionOrNull()
                assertTrue("expected validation, received $error", error is StError.Validation)
                assertEquals(count, bodies.size)
            }
        }
    }
}
