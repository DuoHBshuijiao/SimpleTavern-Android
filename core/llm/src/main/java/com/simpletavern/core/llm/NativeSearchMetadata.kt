package com.simpletavern.core.llm

import com.simpletavern.core.model.NativeSearchTrace
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** An optional display projection, separate from the provider's opaque history. Never trim the answer to fit it. */
internal object NativeSearchMetadata {
    private const val MAX_BYTES = 128 * 1024
    private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.index(key: String) = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }
        ?.intOrNull?.takeIf { it >= 0 }
    private fun JsonObject.array(key: String) = this[key] as? JsonArray
    private fun JsonObject.obj(key: String) = this[key] as? JsonObject
    private fun JsonElement.bytes() = toString().toByteArray(Charsets.UTF_8).size

    private class Projection(val provider: String, keys: List<String>) {
        private val secrets = keys.filter { it.isNotBlank() }.distinct().sortedByDescending { it.length }
        private val entries = mutableListOf<JsonObject>()
        private var remaining = MAX_BYTES - 2 // brackets, plus a comma for each entry after the first
        private var scanned = 0
        var truncated = false
        fun full(): Boolean {
            if (remaining > 0 && entries.size < 256 && scanned < 2048) return false
            truncated = true
            return true
        }

        fun add(value: JsonObject) {
            if (value.isEmpty() || entries.lastOrNull() == value) return
            // A nested array may have exhausted the scan limit. Keep the useful prefix already collected.
            if (entries.size >= 256) { truncated = true; return }
            val bytes = value.bytes() + if (entries.isEmpty()) 0 else 1
            if (bytes > remaining) { truncated = true; return }
            remaining -= bytes
            entries += value
        }

        fun finish(entriesForDisplay: (List<JsonObject>) -> List<JsonObject> = { it }): NativeSearchTrace? {
            if (entries.isEmpty() && !truncated) return null
            return NativeSearchTrace(provider, JsonArray(entriesForDisplay(entries)).toString(), truncated)
        }

        /** Limit projected bytes while iterating. Never retain the server's HTML, encrypted index or document. */
        fun array(input: JsonArray?, limit: Int = 128, budget: Int = 56 * 1024,
            project: (JsonElement) -> JsonElement?): JsonArray? {
            if (input.isNullOrEmpty()) return null
            val output = mutableListOf<JsonElement>()
            var used = 2
            for (item in input) {
                if (++scanned > 2048 || output.size >= limit) { truncated = true; break }
                val value = project(item) ?: continue
                used += value.bytes() + 1
                if (used > budget) { truncated = true; break }
                output += value
            }
            return output.takeIf { it.isNotEmpty() }?.let(::JsonArray)
        }

        fun text(raw: String?, limit: Int = 512): String? {
            if (raw.isNullOrBlank()) return null
            // Redact before shortening so a credential straddling the cutoff cannot leak a prefix.
            val end = limit + (secrets.firstOrNull()?.length ?: 0)
            if (raw.length > end) truncated = true
            val value = secrets.fold(raw.take(end)) { s, secret -> s.replace(secret, "<redacted>") }
            if (value.length <= limit) return value
            truncated = true
            return value.take(if (value[limit - 1].isHighSurrogate()) limit - 1 else limit)
        }

        fun url(raw: String?): String? {
            if (raw == null) return null
            if (raw.length > 4096) { truncated = true; return null } // A clipped URL might point elsewhere.
            val value = raw.trim()
            if (value.any(Char::isISOControl) || '\\' in value ||
                !(value.startsWith("https://", true) || value.startsWith("http://", true))) return null
            val parsed = value.toHttpUrlOrNull() ?: return null
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty() ||
                secrets.any { value.contains(it) || parsed.query?.contains(it) == true ||
                    parsed.pathSegments.any { part -> part.contains(it) } }) return null
            return value
        }

        /** Offsets are local to one text block. If code-point and UTF-16 indices can diverge,
         * keep the supplied indices and link, without guessing an excerpt from another position. */
        fun excerpts(annotations: JsonArray, text: String?): JsonArray {
            if (text.isNullOrEmpty() || secrets.any(text::contains)) return annotations
            val limit = text.indexOfFirst { it.isSurrogate() }.takeIf { it >= 0 } ?: text.length
            return array(annotations) { entry ->
                val item = entry.jsonObject
                val start = item.index("start_index") ?: return@array entry
                val end = item.index("end_index") ?: return@array entry
                if ("cited_text" in item || end > limit || end - start !in 1..1024) return@array entry
                JsonObject(item + ("cited_text" to JsonPrimitive(text.substring(start, end))))
            }?.takeIf { it.size == annotations.size } ?: annotations
        }

        fun source(value: JsonObject, uri: String = "url", citation: Boolean = false): JsonObject? {
            val link = url(value.string(uri)) ?: return null
            return buildJsonObject {
                put(uri, link)
                text(value.string("title"))?.let { put("title", it) }
                text(value.string("page_age"), 128)?.let { put("page_age", it) }
                text(value.string("type"), 64)?.let { put("type", it) }
                if (citation) {
                    text(value.string("cited_text"), 1024)?.let { put("cited_text", it) }
                    value.index("start_index")?.let { put("start_index", it) }
                    value.index("end_index")?.let { put("end_index", it) }
                }
            }
        }
    }

    /** Each grounding frame has its own chunk indices. Never zip them against a previous round's sources. */
    class Grounding(keys: List<String>) {
        private val out = Projection("gemini_generate_content", keys)
        var searched = false
            private set

        fun add(frame: JsonObject) {
            val queries = frame.array("webSearchQueries")
            val chunks = frame.array("groundingChunks")
            val supports = frame.array("groundingSupports")
            if (!queries.isNullOrEmpty() || !chunks.isNullOrEmpty()) searched = true
            if (out.full()) return
            out.add(buildJsonObject {
                out.array(queries, 32, 8192) { item ->
                    (item as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { out.text(it) }?.let(::JsonPrimitive)
                }?.let { put("webSearchQueries", it) }
                val sources = out.array(chunks) { item ->
                    // Preserve empty slots: compacting an invalid URL would shift every later citation.
                    buildJsonObject {
                        for (kind in listOf("web", "retrievedContext", "maps")) {
                            val source = (item as? JsonObject)?.obj(kind) ?: continue
                            out.source(source, "uri")?.let { put(kind, it) }
                        }
                    }
                }
                if (sources != null && sources.any { it.jsonObject.isNotEmpty() }) put("groundingChunks", sources)
                out.array(supports, budget = 48 * 1024) { item ->
                    val support = item as? JsonObject ?: return@array null
                    val ids = out.array(support.array("groundingChunkIndices"), 32) { value ->
                        val index = (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
                        index?.takeIf { if (chunks == null) it in 0..127
                            else (sources?.getOrNull(it) as? JsonObject)?.isNotEmpty() == true }?.let(::JsonPrimitive)
                    } ?: return@array null
                    buildJsonObject {
                        put("groundingChunkIndices", ids)
                        support.obj("segment")?.let { segment -> put("segment", buildJsonObject {
                            for (key in listOf("partIndex", "startIndex", "endIndex")) segment.index(key)?.let { put(key, it) }
                            out.text(segment.string("text"), 1024)?.let { put("text", it) }
                        }) }
                    }
                }?.let { put("groundingSupports", it) }
            })
        }
        fun finish() = out.finish join@{ frames ->
            // A few streaming adapters send the indices separately from the chunks. Join them only
            // for an unambiguous single source set in this response, never across requests or queries.
            // Dropping even one whole frame can turn two possible source sets into one.
            if (out.truncated) return@join frames
            val standalone = frames.filter { "groundingChunks" !in it }.flatMap { it.array("groundingSupports").orEmpty() }
            if (standalone.isEmpty() || frames.mapNotNull { it.array("webSearchQueries") }.distinct().size > 1)
                return@join frames
            val target = frames.singleOrNull { "groundingChunks" in it } ?: return@join frames
            val chunks = target.getValue("groundingChunks").jsonArray
            val valid = standalone.filter { support ->
                support.jsonObject.getValue("groundingChunkIndices").jsonArray.all { index ->
                    chunks.getOrNull(index.jsonPrimitive.int)?.jsonObject?.isNotEmpty() == true
                }
            }
            if (valid.size != standalone.size) return@join frames
            val merged = JsonArray((target.array("groundingSupports").orEmpty() + valid).distinct())
            frames.mapNotNull { frame ->
                if (frame === target) JsonObject(frame + ("groundingSupports" to merged))
                else JsonObject(frame - "groundingSupports").takeIf { it.isNotEmpty() }
            }
        }
    }

    fun gemini(frames: List<JsonObject>, keys: List<String>) = Grounding(keys).apply { frames.forEach(::add) }.finish()

    /** Some adapters emit annotation.added but omit the annotations from response.completed. */
    class Responses(keys: List<String>) {
        private val out = Projection("openai_responses", keys)
        private val streamed = mutableMapOf<Pair<Int, Int>, MutableMap<Int, Pair<String?, JsonObject>>>()
        private var streamedBytes = 0

        fun annotation(event: JsonObject) {
            val output = event.index("output_index") ?: return
            val part = event.index("content_index") ?: return
            val ordinal = event.index("annotation_index") ?: return
            val incoming = event.obj("annotation") ?: return
            if (incoming.string("type") != "url_citation") return
            val id = event.string("item_id")
            if (id != null && id.length > 512 || streamedBytes >= MAX_BYTES) { out.truncated = true; return }
            val source = out.source(incoming, citation = true) ?: return
            streamedBytes += source.bytes() + (id?.length ?: 0)
            streamed.getOrPut(output to part) { sortedMapOf() }[ordinal] = id to source
        }

        fun finish(output: JsonArray, items: Map<Int, JsonObject> = emptyMap()): NativeSearchTrace? {
            output.forEachIndexed { index, element ->
                val item = element as? JsonObject ?: return@forEachIndexed
                if (out.full()) return@forEachIndexed
                when (item.string("type")) {
                    "web_search_call" -> out.add(buildJsonObject {
                        put("type", "web_search_call")
                        put("output_index", index)
                        for (key in listOf("id", "status")) out.text(item.string(key))?.let { put(key, it) }
                        // Some streams only attach action.sources to output_item.done. The final
                        // output remains the authority, and the opaque turn is never edited.
                        val prior = items[index]?.takeIf { saved -> saved.string("type") == "web_search_call" &&
                            saved.string("id")?.let { it == item.string("id") } == true && saved.string("status") == "completed" }
                        val earlier = prior?.obj("action")
                        (item.obj("action") ?: earlier)?.let { action -> put("action", buildJsonObject {
                            for (key in listOf("type", "query", "pattern")) out.text(action.string(key))?.let { put(key, it) }
                            out.url(action.string("url"))?.let { put("url", it) }
                            out.array(action.array("queries"), 32, 8192) { q ->
                                (q as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { out.text(it) }?.let(::JsonPrimitive)
                            }?.let { put("queries", it) }
                            val links = action.array("sources") ?: earlier?.takeIf {
                                it - "sources" == action - "sources"
                            }?.array("sources")
                            out.array(links) { value ->
                                (value as? JsonObject)?.let { out.source(it) }
                            }?.let { put("sources", it) }
                        }) }
                    })
                    "message" -> item.array("content")?.forEachIndexed part@{ position, raw ->
                        val block = raw as? JsonObject ?: return@part
                        val direct = out.array(block.array("annotations")) { value ->
                            (value as? JsonObject)?.takeIf { it.string("type") == "url_citation" }
                                ?.let { out.source(it, citation = true) }
                        }
                        val annotations = direct ?: streamed[index to position]?.values
                            ?.filter { (id, _) -> id == null || id == item.string("id") }
                            ?.map { it.second }?.takeIf { it.isNotEmpty() }?.let(::JsonArray) ?: return@part
                        out.add(buildJsonObject {
                            put("output_index", index); put("content_index", position)
                            put("annotations", out.excerpts(annotations, block.string("text")))
                        })
                    }
                }
            }
            return out.finish()
        }
    }

    fun responses(output: JsonArray, keys: List<String>) = Responses(keys).finish(output)

    fun anthropic(output: JsonArray, keys: List<String>, truncated: Boolean = false): NativeSearchTrace? {
        val out = Projection("anthropic_messages", keys)
        out.truncated = truncated
        output.forEachIndexed { index, element ->
            val item = element as? JsonObject ?: return@forEachIndexed
            val type = item.string("type") ?: return@forEachIndexed
            if (out.full()) return@forEachIndexed
            out.add(buildJsonObject {
                when (type) {
                    "server_tool_use" -> {
                        if (item.string("name") !in setOf("web_search", "web_fetch")) return@buildJsonObject
                        put("type", type)
                        for (key in listOf("id", "name")) out.text(item.string(key))?.let { put(key, it) }
                        item.obj("input")?.let { input -> put("input", buildJsonObject {
                            out.text(input.string("query"))?.let { put("query", it) }
                            out.url(input.string("url"))?.let { put("url", it) }
                        }) }
                    }
                    "web_search_tool_result", "web_fetch_tool_result" -> {
                        put("type", type)
                        out.text(item.string("tool_use_id"))?.let { put("tool_use_id", it) }
                        out.array(item.array("content")) { hit ->
                            (hit as? JsonObject)?.let { out.source(it) }
                        }?.let { put("content", it) }
                        item.obj("content")?.let { fetch ->
                            val source = out.source(fetch) ?: return@let
                            val title = out.text(fetch.obj("content")?.string("title"))
                            put("content", if (title == null) source else JsonObject(source + ("content" to buildJsonObject { put("title", title) })))
                        }
                    }
                    "text" -> {
                        val citations = out.array(item.array("citations")) { raw ->
                            (raw as? JsonObject)?.let { out.source(it, citation = true) }
                        } ?: return@buildJsonObject
                        put("citations", citations)
                    }
                    else -> return@buildJsonObject
                }
                put("block_index", index)
            })
        }
        return out.finish()
    }
}
