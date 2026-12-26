package com.simpletavern.core.api

import com.simpletavern.core.model.*
import kotlinx.serialization.json.*

/** Translate the same policy for generation and the read-only settings preview. */
internal object ProviderPromptCacheSettings {
    data class GeminiSettings(val ttlSeconds: Long, val historyTail: Boolean)
    data class Selection(
        val params: JsonObject,
        val gemini: GeminiSettings? = null,
        val preview: PromptCachePreview? = null,
    )
    private val nativeKeys = setOf("prompt_cache_key", "prompt_cache_retention", "prompt_cache_options", "cache_control", "cache_breakpoints")
    private val scopes = setOf("per_chat", "per_character", "global")
    private val durations = Regex("""([0-9]+)\s*([smhd]?)""")
    private val pointNames = setOf("system", "tools", "history_tail")

    fun select(params: JsonObject, protocol: LlmProtocol, baseUrl: String, model: String, catalogId: String?,
        chat: ChatSession, characterId: String?): Selection {
        val config = params["promptCache"]?.takeIf { it != JsonNull }?.let { it as? JsonObject ?: invalid() }
            ?: params["anthropicPromptCache"]?.takeIf { it != JsonNull }?.let { value ->
                val ttl = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid()
                if (ttl !in setOf("off", "5m", "1h")) invalid()
                buildJsonObject { put("mode", if (ttl == "off") "off" else "explicit"); if (ttl != "off") put("ttl", ttl) }
            } ?: return Selection(params, preview = nativePreview(params))
        if (config.keys.any { it !in setOf("mode", "ttl", "breakpoints", "cacheKey", "explicitMarkers") })
            throw StError.Unsupported("unknown source prompt-cache control")
        fun text(name: String): String? = config[name]?.takeIf { it != JsonNull }?.let {
            (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: invalid()
        }
        val requested = text("mode") ?: "auto"
        if (requested !in setOf("auto", "off", "implicit", "explicit", "best_effort")) invalid()
        val output = params.toMutableMap().apply { remove("promptCache"); remove("anthropicPromptCache") }
        if (config["explicitMarkers"] !in setOf(null, JsonNull, JsonPrimitive(false), JsonPrimitive(true))) invalid()
        // A deliberate opt-out also suppresses legacy native fields inherited from lower layers.
        if (requested == "off") return Selection(JsonObject(output - nativeKeys), preview = PromptCachePreview(requested, "off"))
        if (params.keys.any { it in nativeKeys }) throw StError.Validation("source promptCache conflicts with native cache controls")
        val caps = promptCacheCapabilities(protocol, baseUrl, model, catalogId)
        val mode = if (requested == "auto") caps.autoMode else requested
        fun translated(actual: String, ttl: String? = null, points: List<String> = emptyList(), key: String? = null,
            markers: Boolean = false, gemini: GeminiSettings? = null) = Selection(JsonObject(output), gemini,
            PromptCachePreview(requested, actual, ttl, points, key, markers))
        if (mode == "off") return translated(mode)
        val markers = config["explicitMarkers"] == JsonPrimitive(true)
        if (markers && !caps.explicitMarkers) throw StError.Unsupported("message-level cache markers require a DashScope Chat connection")
        val sourceTtl = config["ttl"]?.takeIf { it != JsonNull }
        val ttl = if (sourceTtl is JsonPrimitive && !sourceTtl.isString) {
            sourceTtl.longOrNull?.takeIf { it in 1..604_800 }?.toString() ?: invalid()
        } else text("ttl")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val points = config["breakpoints"]?.takeIf { it != JsonNull }?.let { value ->
            val array = value as? JsonArray ?: invalid()
            val names = array.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: invalid() }
            if (names.size !in 1..3 || names.distinct().size != names.size || names.any { it !in pointNames }) invalid()
            names
        } ?: listOf("system")
        if (caps.explicitMarkers) {
            val mark = mode == "explicit" || mode == "best_effort" && markers
            if (!mark) return translated(mode)
            val supported = points.filter { it in caps.breakpoints }
            if (supported.isEmpty()) throw StError.Unsupported("DashScope markers require system or history_tail")
            return translated(mode, "5m", supported, markers = true)
        }
        if (mode == "best_effort") return translated(mode)
        when (protocol) {
            LlmProtocol.GEMINI_GENERATE_CONTENT -> {
                if (mode == "implicit") {
                    if (requested == "implicit" && ttl != null) throw StError.Unsupported("Gemini implicit caching cannot enforce a TTL")
                    return translated(mode)
                }
                if (!caps.explicit) throw StError.Unsupported("Gemini explicit cache requires official Developer API or Vertex native routes")
                val seconds = ttl?.let(::seconds) ?: 3600L
                // Gemini binds system and tool declarations together; only history is optional.
                val history = "history_tail" in points
                return translated(mode, "${seconds}s", caps.breakpoints.filter { it != "history_tail" || history },
                    gemini = GeminiSettings(seconds, history))
            }
            LlmProtocol.ANTHROPIC_MESSAGES, LlmProtocol.BEDROCK_CONVERSE -> {
                val converse = protocol == LlmProtocol.BEDROCK_CONVERSE
                if (!caps.explicit) throw StError.Unsupported("cache controls need a supported Claude or Bedrock adapter")
                if (mode == "implicit" && !caps.implicit) throw StError.Unsupported("this adapter requires explicit cache breakpoints")
                if (mode == "implicit" && converse) {
                    if (ttl != null) throw StError.Unsupported("Bedrock implicit caching cannot enforce a TTL")
                    return translated(mode)
                }
                val duration = when {
                    ttl == null -> "5m"
                    ttl in caps.ttlOptions -> ttl
                    converse -> throw StError.Unsupported("unsupported cache TTL for this Converse model")
                    seconds(ttl) > 900 -> "1h"
                    else -> "5m"
                }
                output["cache_control"] = buildJsonObject { put("type", "ephemeral"); put("ttl", duration) }
                if (mode == "explicit") {
                    if (points.any { it !in caps.breakpoints }) throw StError.Unsupported("unsupported cache breakpoint for this model")
                    output["cache_breakpoints"] = JsonArray(points.map(::JsonPrimitive))
                }
                return translated(mode, duration, if (mode == "explicit") points else emptyList())
            }
            LlmProtocol.OPENAI_COMPATIBLE, LlmProtocol.OPENAI_RESPONSES -> {
                if (!caps.cacheKey) return translated("best_effort")
                val selector = if ("cacheKey" !in config) "per_chat" else
                    text("cacheKey")?.trim()?.takeUnless { it.isEmpty() || it == "off" }
                selector?.let { output["prompt_cache_key"] = JsonPrimitive(cacheKey(it, chat, characterId)) }
                val key = selector?.let { if (it in scopes) it else "custom" }
                if (caps.explicit) {
                    val explicit = mode == "explicit" && "system" in points
                    val actual = if (explicit) "explicit" else "implicit"
                    output["prompt_cache_options"] = buildJsonObject { put("mode", actual); put("ttl", "30m") }
                    if (explicit) output["cache_breakpoints"] = JsonArray(listOf(JsonPrimitive("system")))
                    return translated(actual, "30m", if (explicit) listOf("system") else emptyList(), key)
                }
                if (caps.ttlOptions.isEmpty()) return translated("implicit", key = key)
                val retention = when {
                    caps.ttlOptions == listOf("24h") -> "24h"
                    ttl == null -> null // Leave the organization's retention default unchanged.
                    seconds(ttl) >= 21_600 -> "24h"
                    else -> "in_memory"
                }
                retention?.let { output["prompt_cache_retention"] = JsonPrimitive(it) }
                return translated("implicit", retention, key = key)
            }
        }
    }

    private fun seconds(raw: String): Long {
        if (raw == "in_memory") return 600
        val match = durations.matchEntire(raw) ?: invalid()
        val number = match.groupValues[1].toLongOrNull()?.takeIf { it in 1..604_800 } ?: invalid()
        val seconds = number * when (match.groupValues[2]) { "d" -> 86400; "h" -> 3600; "m" -> 60; else -> 1 }
        return seconds.takeIf { it in 1..604_800 } ?: invalid()
    }

    private fun nativePreview(params: JsonObject): PromptCachePreview? {
        if (params.keys.none { it in nativeKeys }) return null
        val options = params["prompt_cache_options"] as? JsonObject
        val control = params["cache_control"] as? JsonObject
        val points = (params["cache_breakpoints"] as? JsonArray)?.mapNotNull {
            (it as? JsonPrimitive)?.content?.takeIf(pointNames::contains)
        }.orEmpty()
        val mode = if (points.isNotEmpty() || options?.get("mode") == JsonPrimitive("explicit")) "explicit" else "implicit"
        val ttl = ((options?.get("ttl") ?: control?.get("ttl") ?: params["prompt_cache_retention"]) as? JsonPrimitive)?.content
            ?.takeIf { it in setOf("5m", "30m", "1h", "24h", "in_memory") }
        return PromptCachePreview(mode, mode, ttl, points, "custom".takeIf { params.containsKey("prompt_cache_key") })
    }

    private fun cacheKey(selector: String, chat: ChatSession, characterId: String?): String {
        fun part(value: String) = "${value.length}:$value"
        val namespace = chat.sourceNamespace ?: "local"
        val key = when (selector) {
            "per_chat" -> "st:${part(namespace)}:chat:${part(chat.id)}"
            "per_character" -> "st:${part(namespace)}:character:${part(characterId ?: chat.characterId)}"
            "global" -> "st:${part(namespace)}:global"
            else -> selector
        }
        if (key.isBlank() || key.length > 256 || key.any(Char::isISOControl))
            throw StError.Validation("cache key exceeds public identifier budget; configure a shorter key")
        return key // Deliberately no hashing or secret-derived identity.
    }
    private fun invalid(): Nothing = throw StError.Validation("invalid source prompt-cache controls")
}
