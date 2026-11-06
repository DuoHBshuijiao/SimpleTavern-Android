package com.simpletavern.core.llm

import kotlinx.serialization.json.*

/**
 * Puts a logged stream back together as the one response the provider would have sent unstreamed (feature G10).
 * For reading only: nothing in a generation goes through here. Each protocol streams differently, so the four
 * are told apart by their events; anything else is left for the page to show as it came.
 */
object StreamedResponse {
    private val pretty = Json { prettyPrint = true; prettyPrintIndent = "  " }
    /** The fields a stream sends in pieces. Every other string is sent whole, and some providers repeat it. */
    private val pieces = setOf("content", "text", "arguments", "reasoning_content", "reasoning", "refusal", "transcript", "thinking", "signature")

    /** [raw] holds one event per line. Null when it is not JSON, like a plain-text error. */
    fun assemble(raw: String): String? {
        val lines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() && it != "[DONE]" }
        if (lines.isEmpty()) return null
        val parsed = lines.map { line -> runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull() }
        // A log cut at its limit ends in half an event; any other line that is not JSON means this is no stream.
        if (parsed.dropLast(1).any { it == null }) return whole(raw)
        val frames = parsed.filterNotNull()
        if (frames.isEmpty()) return whole(raw)
        fun type(f: JsonObject) = (f["type"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val assembled = when {
            frames.any { type(it).startsWith("response.") } -> responses(frames)
            frames.any { type(it) == "message_start" || type(it).startsWith("content_block") } -> anthropic(frames)
            frames.any { (it["choices"] as? JsonArray)?.any { c -> (c as? JsonObject)?.containsKey("delta") == true } == true } -> openAi(frames)
            frames.size > 1 && frames.any { "candidates" in it || "usageMetadata" in it } -> gemini(frames)
            frames.size == 1 -> frames.single()
            else -> return null
        }
        return pretty.encodeToString(JsonElement.serializer(), assembled)
    }

    private fun whole(raw: String) = runCatching {
        pretty.encodeToString(JsonElement.serializer(), Json.parseToJsonElement(raw))
    }.getOrNull()

    private fun openAi(frames: List<JsonObject>): JsonObject {
        val merged = frames.fold(JsonObject(emptyMap())) { all, frame ->
            val choices = (frame["choices"] as? JsonArray)?.map { choice ->
                val c = choice as? JsonObject ?: return@map choice
                JsonObject(c.mapKeys { (key, _) -> if (key == "delta") "message" else key })
            }
            merge(all, if (choices == null) frame else JsonObject(frame + ("choices" to JsonArray(choices))))
        }
        return if ("object" in merged) JsonObject(merged + ("object" to JsonPrimitive("chat.completion"))) else merged
    }

    private fun anthropic(frames: List<JsonObject>): JsonObject {
        var message = JsonObject(emptyMap())
        val blocks = sortedMapOf<Int, JsonObject>()
        val inputs = mutableMapOf<Int, StringBuilder>()
        for (f in frames) {
            val index = (f["index"] as? JsonPrimitive)?.intOrNull ?: 0
            when ((f["type"] as? JsonPrimitive)?.contentOrNull) {
                "message_start" -> message = f["message"] as? JsonObject ?: message
                "content_block_start" -> blocks[index] = f["content_block"] as? JsonObject ?: JsonObject(emptyMap())
                "content_block_delta" -> (f["delta"] as? JsonObject)?.forEach { (key, value) ->
                    if (key == "type") return@forEach
                    if (key == "partial_json") inputs.getOrPut(index) { StringBuilder() }.append((value as? JsonPrimitive)?.contentOrNull.orEmpty())
                    else blocks[index] = merge(blocks[index] ?: JsonObject(emptyMap()), JsonObject(mapOf(key to value)))
                }
                "message_delta" -> message = merge(merge(message, f["delta"] as? JsonObject ?: JsonObject(emptyMap())),
                    (f["usage"] as? JsonObject)?.let { JsonObject(mapOf("usage" to it)) } ?: JsonObject(emptyMap()))
                "error" -> message = JsonObject(message + ("error" to (f["error"] ?: f)))
            }
        }
        val content = blocks.map { (index, block) ->
            val input = inputs[index]?.toString() ?: return@map block
            JsonObject(block + ("input" to (runCatching { Json.parseToJsonElement(input) }.getOrNull() ?: JsonPrimitive(input))))
        }
        return JsonObject(message + ("content" to JsonArray(content)))
    }

    private fun gemini(frames: List<JsonObject>): JsonObject {
        val candidates = sortedMapOf<Int, JsonObject>()
        var top = JsonObject(emptyMap())
        for (f in frames) {
            top = merge(top, JsonObject(f - "candidates"))
            (f["candidates"] as? JsonArray)?.forEachIndexed { position, element ->
                val c = element as? JsonObject ?: return@forEachIndexed
                val index = (c["index"] as? JsonPrimitive)?.intOrNull ?: position
                val before = candidates[index] ?: JsonObject(emptyMap())
                val beforeContent = before["content"] as? JsonObject ?: JsonObject(emptyMap())
                val content = c["content"] as? JsonObject ?: JsonObject(emptyMap())
                val parts = ((beforeContent["parts"] as? JsonArray).orEmpty() + (content["parts"] as? JsonArray).orEmpty()).fold(emptyList<JsonElement>()) { all, part ->
                    val last = all.lastOrNull() as? JsonObject
                    val next = part as? JsonObject
                    if (last != null && next != null && "text" in last && "text" in next && last["thought"] == next["thought"]) all.dropLast(1) + merge(last, next)
                    else all + part
                }
                candidates[index] = JsonObject(merge(JsonObject(before - "content"), JsonObject(c - "content")) +
                    ("content" to JsonObject(merge(beforeContent, JsonObject(content - "parts")) + ("parts" to JsonArray(parts)))))
            }
        }
        return JsonObject(mapOf("candidates" to JsonArray(candidates.values.toList())) + top)
    }

    private fun responses(frames: List<JsonObject>): JsonObject {
        fun type(f: JsonObject) = (f["type"] as? JsonPrimitive)?.contentOrNull
        // A stream that ran to its end carries the whole response in its last event.
        frames.lastOrNull { type(it) in setOf("response.completed", "response.incomplete", "response.failed") }
            ?.let { (it["response"] as? JsonObject)?.let { whole -> return whole } }
        var response = JsonObject(emptyMap())
        val items = sortedMapOf<Int, JsonObject>()
        for (f in frames) {
            val index = (f["output_index"] as? JsonPrimitive)?.intOrNull ?: 0
            when (type(f)) {
                "response.created", "response.in_progress" -> response = f["response"] as? JsonObject ?: response
                "response.output_item.added", "response.output_item.done" -> items[index] = f["item"] as? JsonObject ?: JsonObject(emptyMap())
                "response.function_call_arguments.delta" -> items[index] = merge(items[index] ?: JsonObject(emptyMap()), JsonObject(mapOf("arguments" to (f["delta"] ?: JsonPrimitive("")))))
                "response.output_text.delta" -> {
                    val item = items[index] ?: JsonObject(emptyMap())
                    val at = (f["content_index"] as? JsonPrimitive)?.intOrNull ?: 0
                    val text = JsonObject(mapOf("index" to JsonPrimitive(at), "type" to JsonPrimitive("output_text"), "text" to (f["delta"] ?: JsonPrimitive(""))))
                    items[index] = merge(item, JsonObject(mapOf("content" to JsonArray(List(at) { JsonObject(emptyMap()) } + text))))
                }
                "error" -> response = JsonObject(response + ("error" to f))
            }
        }
        return JsonObject(response + ("output" to JsonArray(items.values.toList())))
    }

    /** [next] laid over [base]: objects field by field, lists item by item, [pieces] joined on. Nulls add nothing. */
    private fun merge(base: JsonObject, next: JsonObject): JsonObject {
        val out = LinkedHashMap(base)
        for ((key, value) in next) {
            val before = out[key]
            out[key] = when {
                value is JsonNull -> before ?: continue
                before is JsonObject && value is JsonObject -> merge(before, value)
                before is JsonArray && value is JsonArray && (key == "choices" || key == "tool_calls" || key == "content" || key == "reasoning_details") -> mergeList(before, value)
                before is JsonPrimitive && value is JsonPrimitive && before.isString && value.isString ->
                    if (key in pieces) JsonPrimitive(before.content + value.content) else if (value.content.isBlank()) before else value
                else -> value
            }
        }
        return JsonObject(out)
    }

    private fun mergeList(base: JsonArray, next: JsonArray): JsonArray {
        fun indexOf(element: JsonElement, position: Int) = ((element as? JsonObject)?.get("index") as? JsonPrimitive)?.intOrNull ?: position
        val out = sortedMapOf<Int, JsonElement>()
        base.forEachIndexed { position, element -> out[indexOf(element, position)] = element }
        next.forEachIndexed { position, element ->
            val index = indexOf(element, position)
            val before = out[index] as? JsonObject
            out[index] = if (before != null && element is JsonObject) merge(before, element) else element
        }
        return JsonArray(out.values.toList())
    }
}
