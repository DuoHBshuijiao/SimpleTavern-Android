package com.simpletavern.core.memory

import com.simpletavern.core.data.Jsonx
import com.simpletavern.core.model.*
import kotlinx.serialization.json.*

/** Both chat and assistant history must carry the same native turn and optional reasoning. */
internal fun MessageCandidate.historyContext(
    role: ChatRole = this.role,
    attachments: List<AttachmentRef> = emptyList(),
    sourceSenderName: String? = null,
) = ContextMessage(
    role = role, content = content, toolCallId = toolCallId, toolCallsJson = toolCallsJson,
    providerTurn = if (role == ChatRole.assistant) nativeHistoryTurn() else null,
    reasoningContent = if (role == ChatRole.assistant) reasoningContent else null,
    attachments = attachments, sourceCreatedAt = createdAt, sourceSenderName = sourceSenderName,
)

/** Cancellation may persist the native reply just before the local batch is saved. Drop only
 * actual orphan calls, preserving signatures on ordinary replies and built-in search results. */
private fun MessageCandidate.nativeHistoryTurn(): ProviderTurn? {
    val turn = Jsonx.decodeOrNull<GenerationMetadata>(generationMetadataJson)?.providerTurn ?: return null
    if (toolCallsJson != null) return turn
    val marker = when (turn.protocol) {
        LlmProtocol.GEMINI_GENERATE_CONTENT -> "functionCall"
        LlmProtocol.BEDROCK_CONVERSE -> "toolUse"
        LlmProtocol.OPENAI_RESPONSES -> "function_call"
        LlmProtocol.ANTHROPIC_MESSAGES -> "tool_use"
        LlmProtocol.OPENAI_COMPATIBLE -> return turn
    }
    if (marker !in turn.contentJson) return turn
    val parts = runCatching { Jsonx.json.parseToJsonElement(turn.contentJson).jsonArray }.getOrNull() ?: return turn
    return turn.takeUnless {
        parts.any { part ->
            val block = part as? JsonObject ?: return@any false
            when (turn.protocol) {
                LlmProtocol.GEMINI_GENERATE_CONTENT, LlmProtocol.BEDROCK_CONVERSE -> block[marker] is JsonObject
                else -> block["type"] == JsonPrimitive(marker)
            }
        }
    }
}

/** Only adjacent results belong to a batch. A later turn can legitimately reuse a previous ID. */
internal fun historyGroups(window: List<MessageCandidate>, notes: MutableList<String>): List<List<MessageCandidate>> {
    val groups = mutableListOf<List<MessageCandidate>>()
    var index = 0
    while (index < window.size) {
        val msg = window[index++]
        if (msg.role == ChatRole.tool) { notes += "orphan_tool_result_omitted"; continue }
        val raw = msg.toolCallsJson
        val ids = if (raw == null) emptyList() else runCatching {
            Jsonx.json.parseToJsonElement(raw).jsonArray.map {
                it.jsonObject["id"]?.jsonPrimitive?.takeIf { id -> id.isString && id.content.isNotBlank() }?.content
                    ?: error("call ID missing")
            }
        }.getOrNull()
        val visible = msg.content.isNotBlank() || msg.images.isNotEmpty() || msg.attachments.isNotEmpty()
        if (ids != null && ids.isEmpty()) {
            if (visible) groups += listOf(if (raw == null) msg else msg.copy(toolCallsJson = null))
            continue
        }
        val start = index
        while (index < window.size && window[index].role == ChatRole.tool) index++
        val results = window.subList(start, index).associateBy { it.toolCallId }
        if (msg.role == ChatRole.assistant && ids != null && ids.size == index - start &&
            ids.distinct().size == ids.size && ids.all { it in results }) {
            // Gemini calls without a wire ID still have a unique local ID. Restore their original
            // order so parallel invocations of the same function get the right positional results.
            groups += listOf(msg) + ids.map { results.getValue(it) }
        } else {
            notes += "incomplete_tool_exchange_omitted"
            // The native turn contains the original invocations too. Keep only the visible fallback
            // in this request's projection, leaving the stored message and its metadata untouched.
            if (visible) groups += listOf(msg.copy(toolCallsJson = null, toolCallId = null, generationMetadataJson = null))
        }
    }
    return groups
}
