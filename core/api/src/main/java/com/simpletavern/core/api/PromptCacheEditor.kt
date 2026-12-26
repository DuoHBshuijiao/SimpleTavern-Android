package com.simpletavern.core.api

import com.simpletavern.core.model.ChatSession
import com.simpletavern.core.model.LlmProtocol
import com.simpletavern.core.model.StError
import kotlinx.serialization.json.*

/** An empty mode removes this layer. It is distinct from an explicit opt-out and from auto mode. */
data class PromptCacheChoice(
    val mode: String = "",
    val ttl: String = "",
    val breakpoints: List<String> = listOf("system"),
    val cacheKey: String = "per_chat",
    val explicitMarkers: Boolean = false,
)

class PromptCacheSource internal constructor(
    val value: PromptCacheChoice = PromptCacheChoice(),
    val readOnly: Boolean = false,
    val providerId: String? = null,
)

class PromptCachePolicy internal constructor(val protocol: LlmProtocol, val options: PromptCacheCapabilities) {
    fun mode(choice: PromptCacheChoice) = if (choice.mode == "auto") options.autoMode else choice.mode
    fun markers(choice: PromptCacheChoice) = options.explicitMarkers &&
        (mode(choice) == "explicit" || choice.explicitMarkers && choice.mode in setOf("auto", "best_effort"))
    fun ttl(choice: PromptCacheChoice) = mode(choice) == "explicit" || markers(choice) ||
        mode(choice) == "implicit" && !options.ttlSeconds && !options.explicitMarkers && protocol != LlmProtocol.BEDROCK_CONVERSE
    fun key(choice: PromptCacheChoice) = options.cacheKey && mode(choice) in setOf("explicit", "implicit")
    fun points(choice: PromptCacheChoice) = mode(choice) == "explicit" || markers(choice)

    fun problem(choice: PromptCacheChoice): String? = when {
        choice.mode == "explicit" && !options.explicit -> "当前连接不支持显式缓存。请选择自动或尽力缓存。"
        choice.mode == "implicit" && !options.implicit -> "当前连接不支持隐式模式。请选择自动或尽力缓存。"
        choice.explicitMarkers && !markers(choice) -> "当前连接不能发送消息标记。请重新选择缓存模式。"
        choice.ttl.isNotEmpty() && (!ttl(choice) || if (options.ttlSeconds)
            choice.ttl.toIntOrNull()?.let { it in 1..604800 } != true else choice.ttl !in options.ttlOptions) ->
            if (options.ttlSeconds && ttl(choice)) "缓存时长请填写 1 到 604800 之间的整数秒。" else "当前连接不支持此缓存时长，请重新选择。"
        choice.breakpoints.any { it != "system" && (!points(choice) || it !in options.breakpoints) } ->
            "当前连接不支持已选断点。请重新选择缓存模式。"
        choice.cacheKey != "per_chat" && !key(choice) -> "当前连接不能指定缓存范围。请重新选择缓存模式。"
        else -> null
    }
}

/** The UI never handles an arbitrary cache key, native wire controls or an unrecognized extension. */
object PromptCacheEditor {
    private val aliases = setOf("promptCache", "anthropicPromptCache")
    private val native = setOf("prompt_cache_key", "prompt_cache_retention", "prompt_cache_options", "cache_control", "cache_breakpoints")
    private val fields = setOf("mode", "ttl", "breakpoints", "cacheKey", "explicitMarkers")
    private val modes = setOf("off", "auto", "best_effort", "implicit", "explicit")
    private val points = listOf("system", "tools", "history_tail")
    private val keys = setOf("per_chat", "per_character", "global", "off")

    fun read(raw: String): PromptCacheSource = read(Json.parseToJsonElement(raw).jsonObject)

    internal fun read(c: JsonObject): PromptCacheSource {
        val provider = (c["providerId"] as? JsonPrimitive)?.contentOrNull
        return try {
            val layers = listOfNotNull(c, c["generationConfig"]?.takeUnless { it == JsonNull }?.jsonObject)
            require(layers.none { layer -> native.any { layer[it] != null && layer[it] != JsonNull } })
            fun field(key: String) = layers.mapNotNull { it[key]?.takeUnless { v -> v == JsonNull } }
                .also { require(it.size <= 1) }.singleOrNull()
            val legacy = field("anthropicPromptCache")?.jsonPrimitive?.contentOrNull
            require(legacy == null || legacy in setOf("off", "5m", "1h"))
            val value = field("promptCache")?.jsonObject?.let(::parse) ?: when (legacy) {
                null -> PromptCacheChoice()
                "off" -> PromptCacheChoice("off")
                else -> PromptCacheChoice("explicit", legacy)
            }
            PromptCacheSource(value, providerId = provider)
        } catch (_: IllegalArgumentException) {
            PromptCacheSource(readOnly = true, providerId = provider)
        }
    }

    private fun parse(c: JsonObject): PromptCacheChoice {
        require(c.keys.all { it in fields })
        fun text(key: String) = c[key]?.takeUnless { it == JsonNull }?.jsonPrimitive?.let { require(it.isString); it.content }
        val mode = text("mode") ?: "auto"
        val scope = if (c["cacheKey"] == JsonNull) "off" else text("cacheKey") ?: "per_chat"
        val selected = c["breakpoints"]?.takeUnless { it == JsonNull }?.jsonArray?.map { it.jsonPrimitive.content } ?: listOf("system")
        val markers = c["explicitMarkers"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.let {
            require(!it.isString); requireNotNull(it.booleanOrNull)
        } ?: false
        val ttl = c["ttl"]?.jsonPrimitive?.contentOrNull.orEmpty()
        require(ttl in setOf("", "in_memory", "5m", "30m", "1h", "24h") || ttl.toIntOrNull()?.let { it in 1..604800 } == true)
        require(mode in modes && scope in keys && selected.size == selected.distinct().size &&
            "system" in selected && selected.all { it in points })
        return PromptCacheChoice(mode, ttl, points.filter { it in selected }, scope, markers)
    }

    /** Decode only public connection fields. This resolves the same native protocol as a real request. */
    fun preview(protocol: String?, baseUrl: String, model: String, providerId: String? = null): PromptCachePolicy {
        val config = buildJsonObject {
            put("baseUrl", baseUrl.trim().trimEnd('/'))
            protocol?.takeIf(String::isNotBlank)?.let { put("protocol", it) }
            providerId?.takeIf(String::isNotBlank)?.let { put("providerId", it) }
        }
        val selected = connection(config, model, providerId == "google-vertex")
        return preview(selected, model)
    }

    private fun connection(c: JsonObject, model: String, vertex: Boolean): ProviderConnectionSettings.Selection {
        // The IAM project is chosen in the next step. No credential or account file is needed for a preview.
        if (vertex && c["googleVertex"] !is JsonObject) return ProviderConnectionSettings.Selection(
            LlmProtocol.GEMINI_GENERATE_CONTENT, "https://aiplatform.googleapis.com/v1/projects/preview/locations/global/publishers/google",
            "google_service_account", null, "google-vertex")
        return ProviderConnectionSettings.select(c, model)
    }

    private fun preview(selected: ProviderConnectionSettings.Selection, model: String) = PromptCachePolicy(selected.protocol,
        promptCacheCapabilities(selected.protocol, selected.baseUrl, model, selected.catalogProviderId))

    /** Only these fields participate in optimistic locking. Unrelated generation options can be edited concurrently. */
    internal fun version(c: JsonObject): JsonObject = buildJsonObject {
        fun layer(obj: JsonObject) = JsonObject(obj.filterKeys { it in aliases || it in native }.toSortedMap())
        put("direct", layer(c))
        c["generationConfig"]?.let { put("nested", if (it is JsonObject) layer(it) else it) }
    }

    internal fun clear(c: JsonObject): JsonObject {
        val result = (c - aliases).toMutableMap()
        val nested = c["generationConfig"] as? JsonObject
        if (nested != null && nested.keys.any { it in aliases }) result["generationConfig"] = JsonObject(nested - aliases)
        return JsonObject(result)
    }

    fun update(raw: String, choice: PromptCacheChoice, model: String, vertex: Boolean = false): String =
        update(Json.parseToJsonElement(raw).jsonObject, choice, model, vertex).toString()

    internal fun update(c: JsonObject, choice: PromptCacheChoice, model: String, vertex: Boolean = false): JsonObject {
        if (read(c).readOnly) throw StError.Validation("请在原来源管理此缓存配置。")
        if (choice.mode.isEmpty()) return clear(c)
        if (choice.mode !in modes || choice.cacheKey !in keys || choice.breakpoints != points.filter { it in choice.breakpoints } ||
            "system" !in choice.breakpoints) throw StError.Validation("请重新选择缓存模式和断点。")
        val selected = try { connection(c, model, vertex) }
            catch (_: Exception) { throw StError.Validation("请先检查连接协议、地址和模型，再设置提示词缓存。") }
        val preview = preview(selected, model)
        preview.problem(choice)?.let { throw StError.Validation(it) }
        val prompt = buildJsonObject {
            put("mode", choice.mode)
            if (choice.ttl.isNotEmpty()) {
                if (preview.options.ttlSeconds) put("ttl", choice.ttl.toInt()) else put("ttl", choice.ttl)
            }
            if (preview.points(choice)) put("breakpoints", JsonArray(choice.breakpoints.map(::JsonPrimitive)))
            if (preview.key(choice)) put("cacheKey", if (choice.cacheKey == "off") JsonNull else JsonPrimitive(choice.cacheKey))
            if (choice.explicitMarkers) put("explicitMarkers", true)
        }
        val layer = buildJsonObject { put("promptCache", prompt) }
        try {
            ProviderPromptCacheSettings.select(layer, selected.protocol, selected.baseUrl, model, selected.catalogProviderId,
                ChatSession("preview", "preview", createdAt = "", updatedAt = ""), null)
        } catch (_: Exception) {
            throw StError.Validation("当前连接不支持这组缓存参数。请检查模式、时长和断点。")
        }
        return JsonObject(clear(c) + layer)
    }
}
