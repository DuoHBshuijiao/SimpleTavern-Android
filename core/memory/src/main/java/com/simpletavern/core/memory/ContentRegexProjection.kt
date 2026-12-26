package com.simpletavern.core.memory

import com.simpletavern.core.data.Jsonx
import com.simpletavern.core.model.*
import kotlinx.serialization.json.*

/** Imported Rikka messages already passed their original nonvisual transforms. Treat edits independently. */
internal fun sourceProcessed(candidate: MessageCandidate, reasoning: Boolean = false): Boolean {
    val source = Jsonx.decodeOrNull<JsonObject>(candidate.extraJson) ?: return false
    if ((source["rikkaRegexProcessed"] as? JsonPrimitive)?.booleanOrNull != true) return false
    val parts = (source["parts"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    fun text(value: JsonObject, key: String) = (value[key] as? JsonPrimitive)?.contentOrNull
    val original = if (reasoning) parts.filter { text(it, "type") == "reasoning" }.joinToString("\n") { text(it, "reasoning").orEmpty() }
        .ifBlank { text(source, "reasoning") ?: text(source, "reasoningContent").orEmpty() }
    else text(source, "content") ?: parts.filter { text(it, "type") == "text" }.joinToString("\n") { text(it, "text").orEmpty() }
    return original == if (reasoning) candidate.reasoningContent.orEmpty() else candidate.content
}

/** One resolved snapshot for the whole message window. All operations below are storage free. */
internal class RegexProjector(private val config: ContentRegexService.Rules) : ContentRegexProjector {
    private val rules = config.rules.filter { it.enabled && (it.pattern.isNotBlank() || it.engine == "kotlin") }
    private val usesSource = rules.any { it.engine == "kotlin" }
    override val signature: String by lazy { regexSignature(config.json) }
    override val active = rules.any { it.action != "extract" }
    val requestActive = rules.any { !it.visualOnly && (it.action == "remove" || it.action == "replace") }
    override val maxDepth: Int = rules.maxOfOrNull { if (it.scanAllHistory) Int.MAX_VALUE else it.scanDepthOverride ?: config.depth } ?: 0
    // Even with unlimited rules present a preview only needs to count up to the last finite cutoff.
    val finiteDepth = rules.filterNot { it.scanAllHistory }.maxOfOrNull { it.scanDepthOverride ?: config.depth } ?: 0
    val checkOpening = rules.any { it.skipOpeningMessage && ChatRole.assistant in it.roles }

    private fun applicable(candidate: MessageCandidate) = when (candidate.role) {
        ChatRole.user -> candidate.content.isNotBlank()
        ChatRole.assistant -> candidate.content.isNotBlank() || !candidate.reasoningContent.isNullOrBlank()
        else -> false
    }

    override fun eligible(candidate: MessageCandidate): Boolean {
        if (!applicable(candidate)) return false
        // awaiting_tools is a completed model turn, even when its body only contains reasoning.
        return when (Jsonx.decodeOrNull<GenerationMetadata>(candidate.generationMetadataJson)?.status?.lowercase()) {
            "queued", "running", "stopping", "stopped", "failed", "interrupted" -> false
            else -> true
        }
    }

    private fun original(c: MessageCandidate) = MessageContentProjection(
        c.id, c.content, c.content, c.reasoningContent, c.reasoningContent)

    private suspend fun evaluate(c: MessageCandidate, selected: List<ContentRegexRule>): MessageContentProjection {
        if (selected.isEmpty() || !applicable(c)) return original(c)
        val body = if (c.content.isEmpty()) null else ContentRegexEngine.apply(c.content, selected, c.role,
            usesSource && sourceProcessed(c))
        val reasoning = c.reasoningContent?.takeIf { it.isNotEmpty() && c.role == ChatRole.assistant &&
            selected.any { rule -> rule.applyToReasoning } }?.let {
            ContentRegexEngine.apply(it, selected, c.role, usesSource && sourceProcessed(c, reasoning = true), reasoning = true)
        }
        return MessageContentProjection(c.id, body?.persistedText ?: c.content, body?.displayText ?: c.content,
            reasoning?.persistedText ?: c.reasoningContent, reasoning?.displayText ?: c.reasoningContent,
            body?.errors.orEmpty() + reasoning?.errors.orEmpty())
    }

    private fun requestRules(c: MessageCandidate, opening: Boolean, distance: Int): List<ContentRegexRule> =
        rules.filter { rule ->
            (rule.scanAllHistory || distance <= (rule.scanDepthOverride ?: config.depth)) &&
                !(opening && c.role == ChatRole.assistant && rule.skipOpeningMessage)
        }

    override suspend fun display(candidate: MessageCandidate) = if (!active) original(candidate) else
        evaluate(candidate, rules).copy(content = candidate.content, reasoningContent = candidate.reasoningContent)

    override suspend fun project(candidate: MessageCandidate, opening: Boolean, distance: Int): MessageContentProjection {
        require(distance > 0)
        if (!eligible(candidate)) return display(candidate)
        val requested = requestRules(candidate, opening, distance)
        val full = evaluate(candidate, rules)
        if (requested.size == rules.size) return full
        val sent = evaluate(candidate, requested)
        return full.copy(content = sent.content, reasoningContent = sent.reasoningContent,
            errors = (full.errors + sent.errors).distinct())
    }

    /** Called only for eligible history rows. Don't evaluate display-only stages outside the request window. */
    suspend fun request(candidate: MessageCandidate, opening: Boolean, distance: Int): MessageCandidate {
        val selected = requestRules(candidate, opening, distance)
        if (selected.none { !it.visualOnly && !it.action.startsWith("extract") && candidate.role in it.roles }) return candidate
        val result = evaluate(candidate, selected)
        if (result.content == candidate.content && result.reasoningContent == candidate.reasoningContent) return candidate
        // Opaque native signatures still describe the original text and thinking. Remove the turn
        // only from this projection so it cannot bypass an actual edit on replay.
        val metadata = candidate.generationMetadataJson?.let { raw ->
            val fields = Jsonx.decodeOrNull<JsonObject>(raw)
            if (fields != null && "providerTurn" in fields) JsonObject(fields - "providerTurn").toString() else raw
        }
        return candidate.copy(content = result.content, reasoningContent = result.reasoningContent,
            generationMetadataJson = metadata)
    }
}
