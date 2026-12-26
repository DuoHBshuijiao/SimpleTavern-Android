package com.simpletavern.core.llm

import com.simpletavern.core.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class GeminiCacheSearchTest {
    private val provider = ProviderConfig("fixture", LlmProtocol.GEMINI_GENERATE_CONTENT,
        "https://generativelanguage.googleapis.com", "fixture-key", "gemini-2.5-flash")
    private val metadata = GeminiCacheMetadata("cachedContents/test", provider.model, "2099-01-01T00:00:00Z", 1)
    private val request = Json.parseToJsonElement("""{"contents":[{"role":"user","parts":[{"text":"问题"}]}]}""").jsonObject
    private val native = Json.parseToJsonElement("""[{"google_search":{}}]""")
    private val function = Json.parseToJsonElement("""[{"functionDeclarations":[{"name":"web_search"}]}]""")

    @Test fun neitherModeCanRestoreAWebToolAbsentFromTheCurrentRequest() {
        for (mode in GeminiCacheContentMode.entries) {
            for ((tool, expected) in listOf(native to "native", function to "independent")) {
                val prefix = buildJsonObject { put("tools", tool) }
                val cache = GeminiCachedContext(metadata, provider, prefix, contentMode = mode)
                assertEquals(expected, cache.webSearchMode)
                assertFalse(cache.matches(provider, request))
                val other = if (tool == native) function else native
                assertFalse(cache.matches(provider, JsonObject(request + ("tools" to other))))
                val result = cache.apply(provider, JsonObject(request + prefix))
                assertFalse("tools" in result)
                assertEquals(metadata.name, result.getValue("cachedContent").jsonPrimitive.content)
            }
        }
    }

    @Test fun prependStillSupportsAStoredSystemInstructionAndOrdinaryMatchingFunctions() {
        val system = Json.parseToJsonElement("""{"parts":[{"text":"缓存规则"}]}""")
        val ordinary = Json.parseToJsonElement("""[{"functionDeclarations":[{"name":"lookup"}]}]""")
        val prefix = buildJsonObject { put("systemInstruction", system); put("tools", ordinary) }
        val cache = GeminiCachedContext(metadata, provider, prefix, contentMode = GeminiCacheContentMode.PREPEND)
        assertEquals("disabled", cache.webSearchMode)
        assertTrue(cache.matches(provider, request))
        assertTrue(cache.matches(provider, JsonObject(request + ("tools" to ordinary))))
        assertFalse(cache.matches(provider, JsonObject(request + ("tools" to native))))
    }
}
