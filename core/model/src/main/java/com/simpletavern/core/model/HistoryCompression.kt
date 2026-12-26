package com.simpletavern.core.model

import kotlinx.serialization.Serializable

/** Describes the exact history the player reviewed. No copy of message text in the task payload. */
@Serializable
data class HistoryCompressionPlan(
    val chatId: String,
    val requestedKeep: Int,
    val kept: Int,
    val replaced: Int,
    val includedTexts: Int,
    val alternativeCount: Int,
    val attachmentCount: Int,
    val textCharacters: Int,
    val requests: Int,
    val throughMessageId: String,
    val snapshot: String,
)

data class HistoryCompressionDraft(
    val plan: HistoryCompressionPlan,
    val job: MemorySummaryJob,
    val appliedChatId: String?,
)
