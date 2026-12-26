package com.simpletavern.core.llm

import com.simpletavern.core.model.StError
import kotlinx.serialization.json.*

/** Request-local copies only. Tool exchanges and signed reasoning parts must survive replay intact. */
internal object PromptCacheMessages {
    private val ephemeral = buildJsonObject { put("type", "ephemeral") }

    /** DashScope accepts a marker on the last text block of the first system and last user message. */
    fun chat(messages: JsonArray, points: Set<String>): JsonArray {
        if (points.isEmpty()) return messages
        if (points.any { it !in setOf("system", "history_tail") }) throw StError.Validation("invalid Chat cache breakpoint")
        val result = messages.toMutableList()
        fun mark(index: Int) {
            if (index < 0) return
            val message = result[index].jsonObject
            val content = when (val original = message["content"]) {
                is JsonPrimitive -> if (original.isString && original.content.isNotBlank())
                    buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", original) }) } else return
                is JsonArray -> original
                else -> return
            }
            val block = content.lastOrNull() as? JsonObject ?: return
            if (block["type"] != JsonPrimitive("text") || (block["text"] as? JsonPrimitive)?.contentOrNull.isNullOrBlank()) return
            val marked = JsonObject(block + ("cache_control" to ephemeral))
            result[index] = JsonObject(message + ("content" to JsonArray(content.dropLast(1) + marked)))
        }
        if ("system" in points) mark(messages.indexOfFirst { it.jsonObject["role"] == JsonPrimitive("system") })
        if ("history_tail" in points) mark(messages.indexOfLast { it.jsonObject["role"] == JsonPrimitive("user") })
        return JsonArray(result)
    }

    /** Bedrock's Claude InvokeModel endpoint does not accept top-level automatic caching. */
    fun bedrockTail(messages: JsonArray, control: JsonObject): JsonArray {
        val eligible = setOf("text", "image", "document", "tool_use", "tool_result")
        for (index in messages.indices.reversed()) {
            val message = messages[index].jsonObject
            val content = message["content"] as? JsonArray ?: continue
            val last = content.indexOfLast { (it.jsonObject["type"] as? JsonPrimitive)?.content in eligible }
            if (last < 0) continue
            val block = content[last].jsonObject
            if ("cache_control" in block && block["cache_control"] != control)
                throw StError.Validation("Bedrock cache breakpoint conflicts with existing content")
            val marked = content.toMutableList().also { it[last] = JsonObject(block + ("cache_control" to control)) }
            val updated = JsonObject(message + ("content" to JsonArray(marked)))
            return JsonArray(messages.toMutableList().also { it[index] = updated })
        }
        throw StError.Validation("history cache requires an eligible content block")
    }
}
