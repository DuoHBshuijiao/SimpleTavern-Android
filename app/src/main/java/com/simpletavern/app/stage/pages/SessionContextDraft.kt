package com.simpletavern.app.stage.pages

import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.api.SessionGenerationSettings
import com.simpletavern.core.api.SessionParameterPreview
import com.simpletavern.core.model.ChatSession
import com.simpletavern.core.model.MessageNode
import com.simpletavern.core.model.StError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class SessionContextDraft(
    val enabled: Boolean,
    val mode: String,
    val prompt: String,
    val budget: Int?,
    val start: String?,
    val keep: String,
    val temperature: String = "",
    val topP: String = "",
    val maxTokens: String = "",
    val messageLimit: String = "",
    val invalidBudget: String? = null,
) {
    val validKeep get() = keep.isEmpty() || (keep.toIntOrNull() ?: -1) >= 0
    val budgetText get() = invalidBudget ?: budget?.toString().orEmpty()
    fun withBudget(input: String): SessionContextDraft {
        val value = input.trim().toIntOrNull()?.takeIf { it >= 0 }
        return copy(budget = value, invalidBudget = input.takeIf { it.isNotBlank() && value == null })
    }
    fun inherit() = copy(temperature = "", topP = "", maxTokens = "", budget = null, invalidBudget = null, messageLimit = "")
    fun generation() = SessionGenerationSettings(
        temperature.trim().toDoubleOrNull(), topP.trim().toDoubleOrNull(),
        maxTokens.trim().toIntOrNull(), messageLimit.trim().toIntOrNull(),
    )
}

internal fun Double.parameterText() = if (isFinite()) toBigDecimal().stripTrailingZeros().toPlainString() else toString()

/** Only retain short previews. The same scenario can be shared, but each chat has its own cutoff. */
internal class SessionContextEditor private constructor(
    private val session: ChatSession,
    val parameters: SessionParameterPreview,
    val marker: String?,
    val markerText: String?,
    private val startText: String?,
) {
    val original = with(session.overrides) {
        SessionContextDraft(sessionSystemPromptEnabled, sessionSystemPromptMode, prompt.orEmpty(),
            SessionPromptWords.budgetOf(paramsJson), contextStartMessageId, contextStartKeepBeforeMessages?.toString().orEmpty(),
            temperature = parameters.current.temperature?.parameterText().orEmpty(),
            topP = parameters.current.topP?.parameterText().orEmpty(),
            maxTokens = parameters.current.maxTokens?.toString().orEmpty(),
            messageLimit = parameters.current.messageLimit?.toString().orEmpty())
    }
    val temperatureCap = parameters.profiles.filter { it.member.temperature == null }.minOfOrNull { it.temperatureCap } ?: 2

    fun preview(draft: SessionContextDraft) = when (draft.start) {
        null -> null
        original.start -> startText
        marker -> markerText
        else -> null
    }

    fun fromMemory(draft: SessionContextDraft) = if (markerText == null) draft else draft.copy(start = marker)

    suspend fun save(core: SimpleTavernCore, draft: SessionContextDraft): ChatSession {
        if (!draft.validKeep) throw StError.Validation("向前保留条数超出范围。")
        parameterErrors(draft, temperatureCap).values.firstOrNull()?.let { throw StError.Validation(it) }
        return core.saveSessionContext(
            expected = session,
            prompt = if (draft.prompt == original.prompt) session.overrides.prompt else draft.prompt.ifBlank { null },
            enabled = draft.enabled, mode = draft.mode, contextSize = draft.budget,
            contextStartMessageId = draft.start, keepBefore = draft.keep.toIntOrNull(),
            generation = draft.generation(),
        )
    }

    companion object {
        suspend fun read(core: SimpleTavernCore, chatId: String): SessionContextEditor = withContext(Dispatchers.IO) {
            val chat = core.getChat(chatId)
            val marker = core.getMemory(chatId)?.anchorMessageId ?: chat.overrides.lastAutoMemorySummaryAfterMessageId
            val start = chat.overrides.contextStartMessageId
            suspend fun node(id: String?): MessageNode? {
                if (id == null) return null
                return try {
                    core.getMessageNodeForCandidate(id)
                } catch (_: StError.NotFound) {
                    try { core.getMessageNode(id) } catch (_: StError.NotFound) { null }
                }?.takeIf { it.chatId == chatId }
            }
            fun MessageNode.preview() = selected?.content?.take(240)?.trim()?.replace(Regex("\\s+"), " ")
                ?.take(72).orEmpty().ifBlank { "（没有正文）" }
            val saved = node(marker)
            val active = if (start == marker) saved else node(start)
            // A manual start follows a node. A saved summary covers only the originally selected version.
            val marked = saved?.takeIf { it.id == marker || it.selected?.id == marker }
            SessionContextEditor(chat, core.sessionParameterPreview(chat), marker, marked?.preview(), active?.preview())
        }
    }
}
