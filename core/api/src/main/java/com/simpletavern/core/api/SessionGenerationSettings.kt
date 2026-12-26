package com.simpletavern.core.api

import com.simpletavern.core.data.ContentRepository
import com.simpletavern.core.data.Jsonx
import com.simpletavern.core.model.*
import kotlinx.serialization.json.*

/** Null inherits. The independent context_size field is handled by the existing cutoff transaction. */
data class SessionGenerationSettings(
    val temperature: Double? = null,
    val topP: Double? = null,
    val maxTokens: Int? = null,
    val messageLimit: Int? = null,
) {
    internal fun validate() {
        if (temperature != null && (!temperature.isFinite() || temperature !in 0.0..2.0))
            throw StError.Validation("温度须在 0 到 2 之间。")
        if (topP != null && (!topP.isFinite() || topP !in 0.0..1.0))
            throw StError.Validation("Top P 须在 0 到 1 之间。")
        if (maxTokens != null && maxTokens < 1) throw StError.Validation("最大输出长度须为正整数。")
        if (messageLimit != null && messageLimit < 0) throw StError.Validation("消息条数上限不能为负数。")
    }
}

/** Only the numeric controls cross the UI boundary. No provider configuration or headers. */
data class SessionParameterLayer(val source: String, val generation: SessionGenerationSettings, val contextSize: Int? = null)
data class SessionParameterProfile(
    val name: String?, val member: SessionGenerationSettings, val inherited: List<SessionParameterLayer>,
    val temperatureCap: Int,
)
data class SessionParameterPreview(
    val current: SessionGenerationSettings, val profiles: List<SessionParameterProfile>,
)

private val temperatureKeys = setOf("temperature")
private val probabilityKeys = setOf("top_p", "topP")
private val outputKeys = setOf("max_tokens", "maxTokens", "maxOutputTokens", "max_output_tokens", "max_completion_tokens")
private val controls = temperatureKeys + probabilityKeys + outputKeys

private fun numericValues(source: JsonObject, count: Int? = null): SessionGenerationSettings {
    // Use the same aliases, canonical precedence and nested overrides as ProviderResolver.
    val filtered = source.filterKeys { it in controls }.toMutableMap()
    (source["generationConfig"] as? JsonObject)?.let { nested ->
        filtered["generationConfig"] = JsonObject(nested.filterKeys { it in controls })
    }
    val values = GenerationParameters.normalize(JsonObject(filtered))
    fun number(name: String) = values[name] as? JsonPrimitive
    return SessionGenerationSettings(
        number("temperature")?.doubleOrNull, number("top_p")?.doubleOrNull,
        number("max_tokens")?.intOrNull, count,
    )
}

private fun layer(source: String, config: JsonObject): SessionParameterLayer {
    val budget = config["context_size"] ?: config["contextSize"]
    return SessionParameterLayer(source, numericValues(config),
        if (budget == JsonNull) 0 else (budget as? JsonPrimitive)?.intOrNull)
}

/** Mirror scoped presets and generationDefaults without authenticating or starting a request. */
internal suspend fun previewSessionParameters(
    chat: ChatSession, content: ContentRepository, providers: ProviderResolver,
): SessionParameterPreview {
    val base = chat.overrides
    fun parse(raw: String?) = Jsonx.decodeOrNull<JsonObject>(raw) ?: JsonObject(emptyMap())
    val sessionParams = parse(base.paramsJson)
    val assistant = base.assistant?.let { binding ->
        val config = content.getAssistant(binding.assistantId) ?: throw StError.NotFound("助手设置不存在")
        val settings = parse(config.settingsJson)
        val inherited = providers.assistantConnection(chat.copy(overrides = base.copy(paramsJson = null)), config, settings)
        val count = (settings["contextMessageLimit"] as? JsonPrimitive)?.intOrNull
        val budget = (settings["context_size"] as? JsonPrimitive)?.intOrNull
        inherited.overrides.presetId to SessionParameterLayer("助手", numericValues(settings, count), budget)
    }
    val profiles = mutableListOf<SessionParameterProfile>()
    val cache = mutableMapOf<String?, Pair<JsonObject, List<SessionParameterLayer>>>()
    val ids: List<String?> = if (chat.isGroup && chat.memberIds.isNotEmpty()) chat.memberIds else listOf(null)
    for (id in ids) {
        val member = id?.let(chat.memberSettings::get)
        val presetId = member?.presetId ?: base.presetId ?: assistant?.first
        val (connection, layers) = cache.getOrPut(presetId) {
            val preset = presetId?.let { content.getPreset(it) }
            val namespace = if (preset != null) preset.sourceNamespace else chat.sourceNamespace
            if (presetId != null && preset == null) JsonObject(emptyMap()) to emptyList()
            else {
                val settings = parse(if (namespace == null) content.getSettingsJson() else content.getSourceSettingsJson(namespace))
                val config = if (preset != null) parse(preset.configJson) else settings["llm"] as? JsonObject ?: settings
                val ownDefaults = if (preset != null) config["generationDefaults"] as? JsonObject else null
                val defaults = ownDefaults ?: settings["generationDefaults"] as? JsonObject ?: JsonObject(emptyMap())
                val values = listOf(
                    layer(if (preset == null) "全局连接" else "预设", config),
                    layer(if (ownDefaults != null) "预设默认" else "全局默认", defaults),
                )
                // An assistant may inherit model sampling from its connection, but its context
                // budget and count come only from the assistant settings, never the character.
                config to if (assistant == null) values else listOf(assistant.second) + values.map { it.copy(contextSize = null) }
            }
        }
        fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
        val model = member?.model ?: sessionParams.text("model") ?: connection.text("model").orEmpty()
        val protocol = runCatching {
            ProviderProtocolSelection.select(connection, model, connection.text("baseUrl").orEmpty()).protocol
        }.getOrNull()
        val cap = if (protocol == LlmProtocol.ANTHROPIC_MESSAGES || protocol == LlmProtocol.BEDROCK_CONVERSE) 1 else 2
        profiles += SessionParameterProfile(
            id?.let { content.getCharacter(it)?.name ?: "未知成员" },
            SessionGenerationSettings(member?.temperature, member?.topP), layers, cap,
        )
    }
    return SessionParameterPreview(numericValues(sessionParams, base.contextMessageLimit), profiles)
}

/** Only dirty fields participate in the write and the optimistic comparison. A concurrent model,
 * sampling or extension edit to another field survives, including unknown nested generation keys. */
internal fun mergeSessionParameters(
    before: JsonObject, latest: JsonObject, oldLimit: Int?, currentLimit: Int?, next: SessionGenerationSettings,
): Pair<JsonObject, Int?> {
    next.validate()
    val old = numericValues(before, oldLimit)
    val merged = latest.toMutableMap()
    fun conflict(): Nothing = throw StError.Conflict("会话生成参数已变化，请重新载入后核对。")
    fun patch(keys: Set<String>, name: String, value: Number?) {
        fun relevant(source: JsonObject) = source.filterKeys { it in keys } to
            (source["generationConfig"] as? JsonObject)?.filterKeys { it in keys }.orEmpty()
        if (relevant(before) != relevant(latest)) conflict()
        val nested = merged["generationConfig"] as? JsonObject
        val completion = name == "max_tokens" && value != null &&
            listOfNotNull(nested, latest).any { it["max_completion_tokens"]?.let { v -> v != JsonNull } == true }
        keys.forEach { merged.remove(it) }
        if (nested != null && nested.keys.any { it in keys }) {
            val rest = nested.filterKeys { it !in keys }
            if (rest.isEmpty()) merged.remove("generationConfig")
            else merged["generationConfig"] = JsonObject(rest)
        }
        if (value != null) merged[if (completion) "max_completion_tokens" else name] = JsonPrimitive(value)
    }
    if (next.temperature != old.temperature) patch(temperatureKeys, "temperature", next.temperature)
    if (next.topP != old.topP) patch(probabilityKeys, "top_p", next.topP)
    if (next.maxTokens != old.maxTokens) patch(outputKeys, "max_tokens", next.maxTokens)
    val limit = if (next.messageLimit == oldLimit) currentLimit else {
        if (oldLimit != currentLimit) conflict()
        next.messageLimit
    }
    return JsonObject(merged) to limit
}
