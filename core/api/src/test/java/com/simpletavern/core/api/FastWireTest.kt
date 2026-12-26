package com.simpletavern.core.api

import com.simpletavern.core.llm.*
import com.simpletavern.core.model.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class FastWireTest {
    // The native selector accepts only known official adapters. Capture the exact outgoing request
    // in-process and hand the HTTP client a recorded-format synthetic stream without network I/O.
    private fun exchange(
        frames: List<String>, protocol: LlmProtocol = LlmProtocol.OPENAI_COMPATIBLE,
        check: (Request, JsonObject) -> Unit = { _, body ->
            assertEquals("priority", body["service_tier"]?.jsonPrimitive?.content)
            assertFalse("fast_mode" in body)
        },
    ): UsageTokens = runBlocking {
        val claude = protocol == LlmProtocol.ANTHROPIC_MESSAGES
        val base = if (claude) "https://api.anthropic.com" else "https://api.openai.com"
        val model = if (claude) "claude-opus-4-8" else "gpt-5.4"
        val mode = ProviderFastSettings.select(buildJsonObject { put("fast_mode", true) },
            null, protocol, base, model, null)
        val provider = ProviderConfig("p", protocol, base, "fixture-key", model,
            extra = GenerationParameters.extras(mode.params), httpOptions = mode.apply(ProviderHttpOptions()))
        var calls = 0
        val client = LlmClient(OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            val req = chain.request()
            val raw = okio.Buffer()
            req.body!!.writeTo(raw)
            val body = Json.parseToJsonElement(raw.readUtf8()).jsonObject
            assertEquals(model, body["model"]?.jsonPrimitive?.content)
            check(req, body)
            val data = frames.joinToString("") { "data: $it\n\n" }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(data.toResponseBody("text/event-stream".toMediaType())).build()
        }.build())
        val req = LlmRequest("req", protocol, model, listOf(ContextMessage(ChatRole.user, "你好")), extra = provider.extra)
        val events = client.stream(provider, req).toList()
        assertEquals(1, calls)
        (events.last() as StreamEvent.Done).usage!!
    }

    private val first = """{"service_tier":"default","choices":[{"delta":{"content":"早安"},"finish_reason":"stop"}]}"""
    private val last = """{"choices":[],"usage":{"prompt_tokens":45,"completion_tokens":5,"total_tokens":50,"prompt_tokens_details":{"cached_tokens":12,"cache_write_tokens":3}}}"""

    @Test fun bundledFastLookupPreservesPerTokenReferencePricesWithoutRounding() {
        val match = ModelCatalog.capabilities("google/gemini-3.8-flash", "openrouter").matchedModel!!
        assertEquals("0.0000000416666666666667", match.openRouterCachePricePerToken["input_cache_write"])
    }

    @Test fun refreshedCatalogConvertsExactPerTokenPricesWithoutChangingThePerMillionScaleLimit() {
        val data = Json.parseToJsonElement("""{"data":[{"id":"fixture","pricing":{
            "input_cache_write":"0.0000000416666666666667","input_cache_read":"1e-25"}}]}""").jsonObject
        val normalized = ModelCatalogSources.normalize(JsonObject(emptyMap()), data, "2026-12-26")
        fun JsonObject.nested(vararg keys: String) = keys.fold(this) { o, k -> o.getValue(k).jsonObject }
        val reference = normalized.nested("openrouter", "fixture", "cachePricing")
        assertEquals("0.0000000416666666666667", reference.getValue("input_cache_write").jsonPrimitive.content)
        val model = normalized.nested("providers", "openrouter", "models", "fixture")
        assertEquals("0.0416666666666667", model.nested("cost").getValue("cache_write").jsonPrimitive.content)
        assertFalse("cache_read" in model.nested("cost"))
        assertTrue("input_cache_read" in model.nested("extraPricing"))
    }

    @Test fun actualTierCanArriveBeforeUsageAndDiffersFromTheRequest() {
        val usage = exchange(listOf(first, last, "[DONE]"))
        assertEquals(true, usage.fastRequested)
        assertEquals("priority", usage.requestedServiceTier)
        assertEquals("default", usage.serviceTier)
        assertEquals(12L, usage.cacheReadInputTokens)
        assertEquals(3L, usage.cacheWriteInputTokens)
        assertEquals(50L, usage.totalTokens)
    }

    @Test fun conflictingAndMissingTiersAreNotInventedAsSuccessful() {
        val conflict = exchange(listOf(first, last.replace("\"choices\"", "\"service_tier\":\"priority\",\"choices\""), "[DONE]"))
        assertTrue("inconsistent_service_tier" in conflict.pricingWarnings)
        val missing = exchange(listOf(first.replace("\"service_tier\":\"default\",", ""), "[DONE]"))
        assertTrue(missing.fastRequested == true)
        assertNull(missing.serviceTier)
        assertNull(missing.totalTokens)
        val unsafe = exchange(listOf(first.replace("default", "fixture-key"), last, "[DONE]"))
        assertNull(unsafe.serviceTier)
    }

    @Test fun responsesRetainsReportedPriorityAndUsesTheSameModel() {
        val usage = exchange(listOf(
            """{"type":"response.created","response":{"service_tier":"priority"}}""",
            """{"type":"response.output_text.delta","delta":"你好"}""",
            """{"type":"response.completed","response":{"status":"completed","output":[],"usage":{"input_tokens":4,"output_tokens":2,"total_tokens":6}}}""",
        ), LlmProtocol.OPENAI_RESPONSES)
        assertEquals(true, usage.fastRequested)
        assertEquals("priority", usage.serviceTier)
        assertEquals(6L, usage.totalTokens)
    }

    @Test fun claudeReportsSpeedSeparatelyFromTheAccountTierAndKeepsCacheBreakdown() {
        val usage = exchange(listOf(
            """{"type":"message_start","message":{"usage":{"input_tokens":9,"cache_read_input_tokens":6,"cache_creation_input_tokens":4,"speed":"fast","service_tier":"standard"}}}""",
            """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":"海风"}}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":2,"service_tier":"standard"}}""",
            """{"type":"message_stop"}""",
        ), LlmProtocol.ANTHROPIC_MESSAGES) { request, body ->
            assertEquals("fast", body["speed"]?.jsonPrimitive?.content)
            assertNull(body["service_tier"])
            assertTrue(request.header("anthropic-beta").orEmpty().contains("fast-mode-"))
        }
        assertEquals("fast", usage.serviceTier)
        assertEquals("fast", usage.requestedServiceTier)
        assertEquals(true, usage.fastRequested)
        assertEquals(4L, usage.cacheWriteInputTokens)
        assertEquals(6L, usage.cacheReadInputTokens)
        assertEquals(9L, usage.inputTokens)
        assertEquals(2L, usage.outputTokens)
        assertFalse("inconsistent_service_tier" in usage.pricingWarnings)
    }

    @Test fun changingModelsDropsPaidControlsOnlyAndKeepsAnExplicitOptOut() {
        assertNull(withoutSessionFast("""{"fastMode":true}"""))
        assertTrue(runCatching { withoutSessionFast("""{"fastMode":false,"fastMode":true}""") }
            .exceptionOrNull() is StError.Validation)
        val kept = withoutSessionFast("""{"fast_mode":false,"service_tier":"flex","generationConfig":{"fastMode":true,"speed":"fast","temperature":0.4},"other":{"fastMode":true}}""")
        val json = Json.parseToJsonElement(kept!!).jsonObject
        assertEquals(false, json["fast_mode"]?.jsonPrimitive?.boolean)
        assertEquals("flex", json["service_tier"]?.jsonPrimitive?.content)
        assertEquals(setOf("temperature"), json.getValue("generationConfig").jsonObject.keys)
        assertEquals(true, json.getValue("other").jsonObject["fastMode"]?.jsonPrimitive?.boolean)
    }
}
