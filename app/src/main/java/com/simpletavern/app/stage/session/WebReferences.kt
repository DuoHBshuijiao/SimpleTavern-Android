package com.simpletavern.app.stage.session

import com.simpletavern.core.model.MessageCandidate
import com.simpletavern.core.model.NativeSearchTrace
import java.net.URI
import kotlinx.serialization.json.*

/** Store only references to the existing result strings. Decode when the reply becomes visible. */
data class SearchStep(
    internal val task: String?,
    internal val actor: String?,
    internal val trace: NativeSearchTrace? = null,
    internal val providerRecord: String? = null,
    internal val hostedResult: String? = null,
) {
    override fun toString() = "SearchStep(<private>)"
    internal companion object {
        fun fromTool(task: String?, actor: String?, name: String, answer: MessageCandidate): SearchStep? {
            val record = answer.toolRecordJson ?: return null
            return when {
                name == "web_search" && "\"hits\"" in record -> SearchStep(task, actor, providerRecord = record)
                name in setOf("deepseek_web_search", "deepseek_web_fetch") && record == """{"provider":"deepseek"}""" ->
                    SearchStep(task, actor, hostedResult = answer.content)
                else -> null
            }
        }

        fun forReply(prior: List<SearchStep>, task: String?, actor: String?, trace: NativeSearchTrace?,
                     versions: Int): List<SearchStep> {
            if (trace == null && prior.isEmpty()) return emptyList()
            return buildList {
                prior.filterTo(this) {
                    it.actor == actor && it.task == task && (task != null || versions == 1)
                }
                if (trace != null) add(SearchStep(task, actor, trace))
            }
        }
    }
}

internal data class WebReference(
    val url: String, val host: String, val title: String, val detail: String, val citations: List<String>,
)

internal data class WebReferences(
    val links: List<WebReference>, val queries: List<String>, val incomplete: Boolean,
)

/** A model and an imported transcript can each supply arbitrary strings. Never interpret a tool body as a URL. */
internal fun webAddress(raw: String): URI? {
    if (raw.length !in 8..4096 || raw.any { it.isWhitespace() || it.isISOControl() ||
            it.category == CharCategory.FORMAT || it == '\\' }) return null
    val address = try { URI(raw) } catch (_: Exception) { return null }
    if (address.scheme?.lowercase() !in setOf("http", "https") || address.rawUserInfo != null ||
        address.port != -1 && address.port !in 1..65535) return null
    val host = address.host?.lowercase()?.trimEnd('.') ?: return null
    if ('.' !in host || host.substringAfterLast('.').all { it.isDigit() } ||
        host.substringAfterLast('.').startsWith("0x") ||
        listOf(".localhost", ".internal", ".local", ".lan", ".home.arpa").any { host.endsWith(it) }) return null
    return address
}

private fun String?.tidy(limit: Int) = orEmpty().take(limit).map {
    if (it.isISOControl() || it.category == CharCategory.FORMAT) ' ' else it
}.joinToString("").trim()
private fun JsonObject.text(key: String) =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.parts(key: String) = (get(key) as? JsonArray).orEmpty()
private fun JsonObject.objects(key: String) = parts(key).asSequence().filterIsInstance<JsonObject>()

private class Collected(val address: URI) {
    var title = ""
    var detail = ""
    val citations = linkedSetOf<String>()
    fun freeze() = WebReference(address.toString(), address.host, title.ifBlank { address.host }, detail, citations.toList())
}

/** No DNS lookup, URL fetching or HTML rendering. Preserve the encounter order and each Gemini frame's local indices. */
internal fun collectWebReferences(steps: List<SearchStep>): WebReferences {
    val found = linkedMapOf<String, Collected>()
    val queries = linkedSetOf<String>()
    var incomplete = false
    var remaining = 768 * 1024
    fun parse(raw: String): JsonElement? {
        if (raw.length > minOf(remaining, 256 * 1024)) { incomplete = true; return null }
        remaining -= raw.length
        return try { Json.parseToJsonElement(raw) } catch (_: Exception) { incomplete = true; null }
    }
    fun query(raw: String?) {
        if (queries.size >= 24) { incomplete = true; return }
        raw.tidy(512).takeIf { it.isNotEmpty() }?.let(queries::add)
    }
    fun cite(link: Collected?, raw: String?) {
        if (link == null || raw.isNullOrBlank()) return
        if (link.citations.size >= 6) { incomplete = true; return }
        link.citations += raw.tidy(1024)
    }
    fun add(item: JsonObject?, nestedTitle: String? = null): Collected? {
        if (item == null) return null
        val raw = item.text("url") ?: item.text("uri") ?: item.text("link") ?: return null
        val url = webAddress(raw) ?: run { incomplete = true; return null }
        if (found.size >= 100 && raw !in found) { incomplete = true; return null }
        val link = found.getOrPut(raw) { Collected(url) }
        if (link.title.isBlank()) link.title = (item.text("title") ?: nestedTitle).tidy(512)
        if (link.detail.isBlank()) link.detail = (item.text("snippet") ?: item.text("description")).tidy(1024)
        cite(link, item.text("cited_text"))
        return link
    }
    fun grounding(frame: JsonObject) {
        frame.parts("webSearchQueries").filterIsInstance<JsonPrimitive>().forEach { if (it.isString) query(it.content) }
        val links = frame.parts("groundingChunks").map { part ->
            val chunk = part as? JsonObject
            add((chunk?.get("web") ?: chunk?.get("retrievedContext") ?: chunk?.get("maps")) as? JsonObject)
        }
        frame.objects("groundingSupports").forEach { support ->
            val text = (support["segment"] as? JsonObject)?.text("text")
            support.parts("groundingChunkIndices").forEach { index ->
                (index as? JsonPrimitive)?.intOrNull?.let { cite(links.getOrNull(it), text) }
            }
        }
    }
    fun frame(frame: JsonObject) {
        if ("groundingChunks" in frame || "webSearchQueries" in frame) grounding(frame)
        (frame["action"] as? JsonObject)?.let { action ->
            query(action.text("query"))
            action.parts("queries").filterIsInstance<JsonPrimitive>().forEach { if (it.isString) query(it.content) }
            action.objects("sources").forEach { add(it) }
            add(action)
        }
        frame.objects("annotations").forEach { add(it) }
        frame.objects("citations").forEach { add(it) }
        when (frame.text("type")) {
            "server_tool_use" -> query((frame["input"] as? JsonObject)?.text("query"))
            "web_search_tool_result" -> frame.objects("content").forEach { add(it) }
            "web_fetch_tool_result" -> (frame["content"] as? JsonObject)?.let { add(it, (it["content"] as? JsonObject)?.text("title")) }
            "url_citation", "web_search_result_location" -> add(frame)
        }
    }
    fun results(obj: JsonObject) {
        if ((obj["truncated"] as? JsonPrimitive)?.booleanOrNull == true) incomplete = true
        listOf("hits", "results", "data", "items").forEach { key -> obj.objects(key).forEach { add(it) } }
        add(obj)
    }
    for (step in steps) {
        step.trace?.let { trace ->
            if (trace.truncated) incomplete = true
            when (val metadata = parse(trace.metadataJson)) {
                is JsonArray -> metadata.filterIsInstance<JsonObject>().forEach(::frame)
                is JsonObject -> frame(metadata)
                else -> incomplete = true
            }
        }
        step.providerRecord?.let { raw -> (parse(raw) as? JsonObject)?.let(::results) }
        step.hostedResult?.let { raw ->
            (parse(raw) as? JsonObject)?.let {
                results(it)
                (it["data"] as? JsonObject)?.let(::results)
            }
        }
    }
    return WebReferences(found.values.map { it.freeze() }, queries.toList(), incomplete)
}
