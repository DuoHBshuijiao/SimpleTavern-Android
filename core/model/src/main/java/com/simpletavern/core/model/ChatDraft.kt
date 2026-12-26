package com.simpletavern.core.model

import kotlinx.serialization.Serializable

@Serializable
data class ComposerValue(
    val text: String = "",
    val start: Int = text.length,
    val end: Int = start,
    val files: List<AttachmentRef> = emptyList(),
) {
    val empty get() = text.isEmpty() && files.isEmpty()
}

@Serializable
data class DraftDelivery(val token: String, val value: ComposerValue)

@Serializable
data class ChatDraft(
    val current: ComposerValue = ComposerValue(),
    val alternatives: List<ComposerValue> = emptyList(),
    val expanded: ComposerValue? = null,
    val pending: DraftDelivery? = null,
) {
    /** Recover an uncommitted send without replacing subsequent input. */
    fun recoverPending(): ChatDraft {
        val outgoing = pending?.value ?: return this
        return when {
            current.empty && expanded == null -> copy(current = outgoing, pending = null)
            outgoing == current || outgoing in alternatives -> copy(pending = null)
            else -> copy(alternatives = alternatives + outgoing, pending = null)
        }
    }
}

data class DraftSession(val chatId: String, val lease: String, val initial: ChatDraft)
