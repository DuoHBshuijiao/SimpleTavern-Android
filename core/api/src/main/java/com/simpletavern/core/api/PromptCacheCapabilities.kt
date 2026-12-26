package com.simpletavern.core.api

import com.simpletavern.core.model.*
import java.net.URI
import java.util.Locale

/** Local adapter capabilities for the cache editor. This does not probe the account or promise a hit. */
data class PromptCacheCapabilities(
    val autoMode: String = "best_effort",
    val explicit: Boolean = false,
    val implicit: Boolean = false,
    val breakpoints: List<String> = emptyList(),
    val ttlOptions: List<String> = emptyList(),
    val cacheKey: Boolean = false,
    val explicitMarkers: Boolean = false,
    val ttlSeconds: Boolean = false,
)

/** Public projection of the translated request. Never expose raw grouping keys or provider metadata. */
data class PromptCachePreview(
    val requestedMode: String,
    val mode: String,
    val ttl: String? = null,
    val breakpoints: List<String> = emptyList(),
    val cacheKey: String? = null,
    val explicitMarkers: Boolean = false,
)

private val bedrockHost = Regex("""bedrock-runtime\.([a-z]{2}(?:-[a-z0-9]+)+-[0-9]+)\.amazonaws\.com(?:\.cn)?""")
private val dashScopeHost = Regex("""dashscope(?:-[a-z0-9-]+)?\.aliyuncs\.com""")
private val optionsModel = Regex("""^gpt-(?:5\.(?:[6-9]|[1-9][0-9]+)|[6-9]|[1-9][0-9]+)(?:[.-]|$)""")
private val retentionModel = Regex("""^(?:gpt-(?:4o|4\.[15]|5)|o[1-9])(?:[.-]|$)""")
private val standardPoints = listOf("system", "tools", "history_tail")
private val cacheDurations = listOf("5m", "1h")

fun promptCacheCapabilities(
    protocol: LlmProtocol, baseUrl: String, model: String, catalogId: String? = null,
): PromptCacheCapabilities {
    val uri = runCatching { URI(baseUrl.trim()) }.getOrNull() ?: return PromptCacheCapabilities()
    val host = uri.host.orEmpty().lowercase(Locale.ROOT)
    val secure = uri.scheme.equals("https", true) && uri.port in setOf(-1, 443) && uri.rawUserInfo == null &&
        uri.rawQuery == null && uri.rawFragment == null
    val bedrock = secure && bedrockHost.matches(host) && uri.rawPath in setOf(null, "")
    val entry = catalogId?.let(ProviderCatalog::find)
    val id = model.lowercase(Locale.ROOT).removePrefix("models/")
    val fallback = PromptCacheCapabilities(autoMode = if (entry?.cacheStrategy == "none") "off" else "best_effort")
    return when (protocol) {
        LlmProtocol.BEDROCK_CONVERSE -> when {
            !bedrock -> fallback
            "nova" in id -> PromptCacheCapabilities(explicit = true, implicit = true,
                breakpoints = listOf("system", "history_tail"), ttlOptions = listOf("5m"))
            "claude" in id -> PromptCacheCapabilities(explicit = true, breakpoints = standardPoints, ttlOptions = cacheDurations)
            else -> fallback
        }
        LlmProtocol.GEMINI_GENERATE_CONTENT -> {
            val explicit = runCatching { GeminiCacheRoutes.select(baseUrl) }.isSuccess
            PromptCacheCapabilities("implicit", explicit, true,
                breakpoints = if (explicit) standardPoints else emptyList(), ttlSeconds = explicit)
        }
        LlmProtocol.ANTHROPIC_MESSAGES -> when {
            bedrock -> PromptCacheCapabilities("explicit", explicit = true, breakpoints = standardPoints, ttlOptions = cacheDurations)
            secure && host == "api.anthropic.com" -> PromptCacheCapabilities("explicit", true, true,
                breakpoints = standardPoints, ttlOptions = cacheDurations)
            else -> fallback
        }
        LlmProtocol.OPENAI_COMPATIBLE, LlmProtocol.OPENAI_RESPONSES -> when {
            !secure -> fallback
            catalogId == "openai-chatgpt" && host == "api.openai.com" ->
                PromptCacheCapabilities("implicit", implicit = true, cacheKey = true)
            host == "api.openai.com" || host.endsWith(".openai.azure.com") -> when {
                optionsModel.containsMatchIn(id) && protocol == LlmProtocol.OPENAI_RESPONSES ->
                    PromptCacheCapabilities(if (entry?.cacheStrategy == "explicit") "explicit" else "implicit",
                        true, true, listOf("system"), listOf("30m"), cacheKey = true)
                retentionModel.containsMatchIn(id) || optionsModel.containsMatchIn(id) ->
                    PromptCacheCapabilities("implicit", implicit = true,
                        ttlOptions = if (id == "gpt-5.5" || id.startsWith("gpt-5.5-")) listOf("24h")
                            else listOf("in_memory", "24h"), cacheKey = true)
                else -> fallback
            }
            protocol == LlmProtocol.OPENAI_COMPATIBLE &&
                (entry?.explicitCacheMarkers == true || dashScopeHost.matches(host)) ->
                PromptCacheCapabilities("best_effort", true, true,
                    listOf("system", "history_tail"), listOf("5m"), explicitMarkers = true)
            else -> fallback
        }
    }
}
