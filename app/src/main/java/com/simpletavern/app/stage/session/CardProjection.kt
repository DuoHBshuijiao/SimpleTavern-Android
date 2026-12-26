package com.simpletavern.app.stage.session

import com.simpletavern.core.model.ChatRole
import com.simpletavern.core.model.ContentRegexProjector
import com.simpletavern.core.model.MessageCandidate
import com.simpletavern.core.model.MessageNode
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Read-only text for a card. Neither field is a source for edits, persistence or model requests. */
internal class DisplayBody(val text: String = "", val reasoning: String = "")

internal suspend fun ContentRegexProjector.body(candidate: MessageCandidate): DisplayBody {
    currentCoroutineContext().ensureActive()
    val result = display(candidate)
    // A successful no-op replacement may have allocated a full copy of a long message.
    // Reuse the originals so the main thread only needs referential comparisons.
    val text = if (result.displayContent == candidate.content) candidate.content else result.displayContent
    val thought = if (result.displayReasoningContent == candidate.reasoningContent) candidate.reasoningContent
        else result.displayReasoningContent
    return DisplayBody(text, thought.orEmpty())
}

/** A detached page needs this map only while building its cards. Only the observed tail reuses it.
 * Compare the source fields that affect display, including imported RikkaHub processing markers.
 * Changes to accounting or selection alone do not run regexes again. */
internal class CardProjection private constructor(
    private val owner: ContentRegexProjector?,
    private val entries: Map<String, Entry>,
) {
    private class Entry(candidate: MessageCandidate, val body: DisplayBody) {
        val role = candidate.role
        val text = candidate.content
        val reasoning = candidate.reasoningContent
        val extra = candidate.extraJson
        fun matches(candidate: MessageCandidate) = role == candidate.role && text == candidate.content &&
            reasoning == candidate.reasoningContent && extra == candidate.extraJson
    }

    // A later Room emission can supply an equal source under a different String identity.
    fun text(candidate: MessageCandidate) = entries[candidate.id]?.takeUnless { it.text === it.body.text }
        ?.body?.text ?: candidate.content
    fun reasoning(candidate: MessageCandidate) = entries[candidate.id]?.takeUnless { it.reasoning === it.body.reasoning }
        ?.body?.reasoning ?: candidate.reasoningContent.orEmpty()

    companion object {
        val EMPTY = CardProjection(null, emptyMap())
        suspend fun build(
            projector: ContentRegexProjector?, nodes: List<MessageNode>, previous: CardProjection = EMPTY,
        ): CardProjection {
            if (projector?.active != true) return EMPTY
            val prior = previous.entries.takeIf { previous.owner === projector }
            val entries = HashMap<String, Entry>()
            for (node in nodes) for (candidate in node.candidates) {
                if (candidate.role == ChatRole.tool || candidate.content.isEmpty() && candidate.reasoningContent.isNullOrEmpty()) continue
                val cached = prior?.get(candidate.id)
                entries[candidate.id] = cached?.takeIf { it.matches(candidate) }
                    ?: Entry(candidate, projector.body(candidate))
            }
            return CardProjection(projector, entries)
        }
    }
}
