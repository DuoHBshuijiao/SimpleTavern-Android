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

class NativeSearchWireTest {
    private val key = "fixture-search-credential"
    private val user = ContextMessage(ChatRole.user, "查资料")
    private lateinit var request: JsonObject
    private lateinit var events: List<StreamEvent>
    private val done get() = events.last() as StreamEvent.Done
    private val answer get() = events.filterIsInstance<StreamEvent.Delta>().filterNot { it.reasoning }.joinToString("") { it.text }

    private fun receive(protocol: LlmProtocol, stream: Boolean, vararg frames: String) {
        val provider = ProviderConfig("test", protocol, "https://example.invalid", key, "test", streaming = stream)
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val buffer = okio.Buffer()
            chain.request().body!!.writeTo(buffer)
            request = Json.parseToJsonElement(buffer.readUtf8()).jsonObject
            val body = if (stream) frames.joinToString("") { "data: ${it.replace("\n", "")}\n\n" } else frames.single()
            val mime = if (stream) "text/event-stream" else "application/json"
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(body.toResponseBody(mime.toMediaType())).build()
        }.build()
        val input = LlmRequest("search-round", protocol, provider.model, listOf(user), nativeWebSearch = true)
        events = runBlocking { LlmClient(transport).stream(provider, input).toList() }
    }

    @Test fun geminiLargeStreamKeepsAnAnswerAndSourcesWhenUsageArrivesBeforeGrounding() {
        val longText = "中文🪴".repeat(45_000)
        val title = "长".repeat(135_000)
        val metadata = """{"groundingChunks":[{"web":{"title":"$title","uri":"https://example.org/article"}}],
            "webSearchQueries":["query $key"],"searchEntryPoint":{"renderedContent":"html-private"}}"""
        receive(LlmProtocol.GEMINI_GENERATE_CONTENT, true,
            """{"candidates":[{"index":0,"content":{"parts":[{"text":"$longText"}]}}],"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":20}}""",
            """{"candidates":[{"index":0,"groundingMetadata":$metadata}]}""",
            """{"candidates":[{"index":0,"groundingMetadata":$metadata,"finishReason":"STOP"}]}""")
        assertTrue("google_search" in request.toString())
        assertEquals(longText, answer)
        val trace = done.search!!
        assertTrue(trace.truncated)
        assertEquals(1, Json.parseToJsonElement(trace.metadataJson).jsonArray.size)
        assertTrue("https://example.org/article" in trace.metadataJson)
        assertFalse(key in trace.metadataJson || "html-private" in trace.metadataJson)
        assertTrue("additional_tool_billing" in done.usage!!.pricingWarnings)
        assertFalse("groundingChunks" in done.providerTurn!!.contentJson)
    }

    @Test fun geminiOrdinaryJsonGroundingAndMissingSourcesAreIndependent() {
        receive(LlmProtocol.GEMINI_GENERATE_CONTENT, false,
            """{"candidates":[{"content":{"parts":[{"text":"回答"}]},"finishReason":"STOP",
                "groundingMetadata":{"groundingChunks":[{"web":{"uri":"https://example.org/one","title":"来源"}}],
                    "groundingSupports":[{"segment":{"startIndex":0,"endIndex":6,"text":"回答"},"groundingChunkIndices":[0]}]}}]}""")
        assertEquals("回答", answer)
        assertTrue("来源" in done.search!!.metadataJson && "groundingSupports" in done.search!!.metadataJson)
        receive(LlmProtocol.GEMINI_GENERATE_CONTENT, false,
            """{"candidates":[{"content":{"parts":[{"text":"没有引用"}]},"finishReason":"STOP"}]}""")
        assertEquals("没有引用", answer)
        assertNull(done.search)
    }

    @Test fun responsesRetainsOnlyMatchingStreamedAnnotationsWhenTheCompletedBlockOmitsThem() {
        fun annotation(id: String, index: Int) = """{"type":"response.output_text.annotation.added","output_index":1,
            "content_index":0,"annotation_index":$index,"item_id":"$id","annotation":{"type":"url_citation",
            "start_index":0,"end_index":2,"title":"$id","url":"https://example.org/$id"}}"""
        receive(LlmProtocol.OPENAI_RESPONSES, true,
            """{"type":"response.output_text.delta","delta":"回答"}""", annotation("other", 0), annotation("this", 1),
            """{"type":"response.completed","response":{"status":"completed","output":[
                {"type":"web_search_call","id":"search","status":"completed","action":{"type":"search","query":"query",
                    "sources":[{"type":"url","url":"https://example.org/source","title":"Source"}]}},
                {"type":"message","id":"this","content":[{"type":"output_text","text":"回答"}]}]}}""")
        assertEquals("回答", answer)
        assertTrue("web_search_call.action.sources" in request.toString())
        assertEquals("openai_responses", done.search!!.provider)
        assertTrue("/source" in done.search!!.metadataJson && "/this" in done.search!!.metadataJson)
        assertFalse("/other" in done.search!!.metadataJson)
    }

    @Test fun responsesNormalJsonKeepsCitationOffsetsAndDoesNotPersistCredentialEchoes() {
        receive(LlmProtocol.OPENAI_RESPONSES, false,
            """{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"abc",
                "annotations":[{"type":"url_citation","title":"test $key","url":"https://example.org","start_index":0,"end_index":3}]}]}]}""")
        val trace = done.search!!
        assertTrue("test <redacted>" in trace.metadataJson)
        assertTrue("\"end_index\":3" in trace.metadataJson)
        assertTrue("\"cited_text\":\"abc\"" in trace.metadataJson)
        assertNull(done.providerTurn)
        assertEquals("abc", answer)
    }

    @Test fun claudeKeepsTheSignedTurnButOnlyDisplaysPublicSearchFields() {
        val call = """{"type":"server_tool_use","id":"srv","name":"web_search","input":{"query":"example"}}"""
        val result = """{"type":"web_search_tool_result","tool_use_id":"srv","content":[{"type":"web_search_result",
            "url":"https://example.org","title":"标题","encrypted_content":"private-signature"}]}"""
        val citation = """{"type":"web_search_result_location","url":"https://example.org","title":"标题",
            "cited_text":"摘录","encrypted_index":"private-index"}"""
        receive(LlmProtocol.ANTHROPIC_MESSAGES, true,
            """{"type":"content_block_start","index":0,"content_block":$call}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"content_block_start","index":1,"content_block":$result}""",
            """{"type":"content_block_stop","index":1}""",
            """{"type":"content_block_start","index":2,"content_block":{"type":"text","text":"回答"}}""",
            """{"type":"content_block_delta","index":2,"delta":{"type":"citations_delta","citation":$citation}}""",
            """{"type":"content_block_stop","index":2}""",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""",
            """{"type":"message_stop"}""")
        val trace = done.search!!
        assertEquals("anthropic_messages", trace.provider)
        assertTrue("标题" in trace.metadataJson && "摘录" in trace.metadataJson)
        assertFalse("private-" in trace.metadataJson)
        assertTrue("private-signature" in done.providerTurn!!.contentJson)
        receive(LlmProtocol.ANTHROPIC_MESSAGES, false,
            """{"content":[$call,$result,{"type":"text","text":"回答","citations":[$citation]}],"stop_reason":"end_turn"}""")
        assertEquals(trace, done.search)
    }

    @Test fun bedrockDoesNotDispatchHostedSearchOrFetchEvenForDirectCalls() {
        val transport = OkHttpClient.Builder().addInterceptor { error("no request is permitted") }.build()
        val client = LlmClient(transport)
        for (protocol in listOf(LlmProtocol.ANTHROPIC_MESSAGES, LlmProtocol.BEDROCK_CONVERSE)) {
            val provider = ProviderConfig("test", protocol, "https://example.invalid", key, "test", bedrockBackend = true)
            for (fetch in listOf(false, true)) {
                val input = LlmRequest("bedrock", protocol, provider.model, listOf(user),
                    nativeWebSearch = !fetch, nativeWebFetch = fetch)
                val error = runCatching { runBlocking { client.stream(provider, input).toList() } }.exceptionOrNull()
                assertTrue(error is StError.Unsupported && "Bedrock native server search" in error.message.orEmpty())
            }
        }
    }

    @Test fun desktopSearchStreamRetainsSourcesMissingFromTheFinalItem() {
        val done = """{"type":"response.output_item.done","output_index":0,"item":{"type":"web_search_call",
            "id":"search","status":"completed","action":{"type":"search","query":"example",
            "sources":[{"type":"url","url":"https://example.org/source"}]}}}"""
        val completion = """{"type":"response.completed","response":{"output":[
            {"type":"web_search_call","id":"search","status":"completed"},
            {"type":"message","id":"msg","content":[{"type":"output_text","text":"回答","annotations":[
                {"type":"url_citation","title":"标题","url":"https://example.org/article"}]}]}]}}"""
        receive(LlmProtocol.OPENAI_RESPONSES, true, done, """{"type":"response.output_text.delta","delta":"回答"}""", completion)
        val trace = this.done.search!!
        assertTrue("https://example.org/source" in trace.metadataJson)
        assertTrue("https://example.org/article" in trace.metadataJson)
        assertFalse("https://example.org/source" in this.done.providerTurn!!.contentJson)
        try {
            receive(LlmProtocol.OPENAI_RESPONSES, true, done, completion.replace("\"id\":\"search\"", "\"id\":\"different\""))
            fail("a source must never attach to a replaced item")
        } catch (_: StError.Provider) {}
        val executable = done.replace("web_search_call", "function_call")
        val rejection = runCatching { receive(LlmProtocol.OPENAI_RESPONSES, true, executable, completion) }.exceptionOrNull()
        assertTrue(rejection is StError.Provider && rejection.message == "orphan Responses completed item")
    }
}
