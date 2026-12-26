package com.simpletavern.core.memory

import com.simpletavern.core.model.*
import kotlinx.serialization.json.*

/** Request-local continuation. Reasoning never enters the maintenance task's visible progress. */
internal class StateToolTurn(private val replayReasoning: Boolean) {
    private val content = StringBuilder()
    private var reasoning: StringBuilder? = null

    fun append(event: StreamEvent.Delta) {
        val target = if (!event.reasoning) content else {
            if (!replayReasoning) return
            reasoning ?: StringBuilder().also { reasoning = it }
        }
        if (target.length + event.text.length > 200_000) throw StError.Provider("state agent output exceeds budget")
        target.append(event.text)
    }

    fun message(calls: List<StreamEvent.ToolCall>, providerTurn: ProviderTurn?): ContextMessage {
        val callsJson = buildJsonArray { calls.forEach { call -> add(buildJsonObject {
            put("id", call.callId); put("type", "function")
            put("function", buildJsonObject { put("name", call.name); put("arguments", call.argumentsJson) })
        }) } }
        return ContextMessage(ChatRole.assistant, content.toString(), toolCallsJson = callsJson.toString(),
            providerTurn = providerTurn, reasoningContent = reasoning?.toString())
    }
}
