package com.simpletavern.app.stage.session

import com.simpletavern.core.data.Jsonx
import com.simpletavern.core.model.GenerationMetadata
import com.simpletavern.core.model.MessageCandidate
import com.simpletavern.core.model.UsageTokens
import kotlin.math.roundToLong

/** What a saved reply cost, as its provider reported it; null where it did not say. */
class ReplyUsage(
    val reasoningTokens: Long?,
    /** The answer alone where the reasoning can be told apart; with [mixed], the answer and reasoning together. */
    val answerTokens: Long?,
    val mixed: Boolean,
    val generatedTokens: Long?,
    val totalTokens: Long?,
    val cachedTokens: Long?,
    /** From the first token to the last. */
    val seconds: Double?,
)

/** The small print under a reply's card (feature S26). Choosing what shows changes nothing but the display. */
object CardStats {
    data class Show(
        val reasoning: Boolean = true,
        val answer: Boolean = true,
        val total: Boolean = false,
        val cached: Boolean = false,
        val speed: Boolean = false,
        /** Count reasoning, answer and speed in characters rather than tokens. The whole request only has tokens. */
        val inChars: Boolean = false,
    )

    @Volatile var show = Show()

    fun usageOf(c: MessageCandidate): ReplyUsage? {
        val meta = Jsonx.decodeOrNull<GenerationMetadata>(c.generationMetadataJson)
        val usage = meta?.usage ?: Jsonx.decodeOrNull<UsageTokens>(c.usageJson)
        val seconds = meta?.totalDurationMs?.let { total -> (total - (meta.firstTokenLatencyMs ?: 0L)).takeIf { it > 0 }?.div(1000.0) }
        if (usage == null) return seconds?.let { ReplyUsage(null, null, false, null, null, null, it) }
        val reasoning = usage.reasoningTokens
        val included = usage.outputTokensIncludeReasoning != false
        val output = usage.outputTokens
        return ReplyUsage(
            reasoningTokens = reasoning,
            answerTokens = output?.let { if (reasoning != null && included) (it - reasoning).coerceAtLeast(0) else it },
            mixed = reasoning == null && included,
            generatedTokens = output?.let { if (!included) it + (reasoning ?: 0) else it },
            totalTokens = usage.totalTokens ?: usage.inputTokens?.let { input -> output?.let { input + it + if (!included) reasoning ?: 0 else 0 } },
            cachedTokens = usage.cacheReadInputTokens,
            seconds = seconds,
        )
    }

    /** "思考 320 · 正文 580 · 整体 4200（缓存 3000） · 38 tps"; what was not reported is counted in characters or left out. */
    fun line(u: ReplyUsage?, reasoning: String, text: String, s: Show = show): String? {
        val chars = s.inChars
        val thought = reasoning.isNotBlank()
        val parts = buildList {
            if (s.reasoning && thought) add(if (!chars && u?.reasoningTokens != null) "思考 ${u.reasoningTokens}" else "思考 ${reasoning.length} 字")
            if (s.answer && text.isNotBlank()) add(when {
                chars || u?.answerTokens == null -> "正文 ${text.length} 字"
                thought && u.mixed -> "输出 ${u.answerTokens}"
                else -> "正文 ${u.answerTokens}"
            })
            val cached = u?.cachedTokens?.takeIf { s.cached && it > 0 }
            if (s.total && u?.totalTokens != null) {
                add("整体 ${u.totalTokens}" + (if (chars) " token" else "") + (cached?.let { "（缓存 $it）" } ?: ""))
            } else if (cached != null) add("缓存 $cached")
            val seconds = u?.seconds
            if (s.speed && seconds != null) {
                if (chars) add("${rate((reasoning.length + text.length) / seconds)} 字/秒")
                else u.generatedTokens?.let { add("${rate(it / seconds)} tps") }
            }
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    private fun rate(v: Double) = if (v >= 10) v.roundToLong().toString() else "%.1f".format(v)
}
