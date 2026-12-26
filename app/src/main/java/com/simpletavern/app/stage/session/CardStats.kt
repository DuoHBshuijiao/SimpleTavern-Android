package com.simpletavern.app.stage.session

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.simpletavern.core.data.Jsonx
import com.simpletavern.core.model.GenerationMetadata
import com.simpletavern.core.model.MessageCandidate
import com.simpletavern.core.model.UsageTokens
import kotlin.math.roundToLong

private val fastTiers = setOf("fast", "priority")
private val ordinaryTiers = setOf("default", "standard", "flex", "batch")
private val displayedTiers = fastTiers + ordinaryTiers + setOf("auto", "reserved")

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
    val thinkingSeconds: Double? = null,
    val writtenTokens: Long? = null,
    val fastRequested: Boolean = false,
    val reportedTier: String? = null,
    val conflictingTiers: Boolean = false,
) {
    val fastStatus: String? get() = when {
        !fastRequested -> null
        conflictingTiers -> "Fast 档位不一致"
        reportedTier in fastTiers -> "Fast 已生效"
        reportedTier in ordinaryTiers -> "Fast 未生效"
        else -> "Fast 未确认"
    }
}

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
        val written: Boolean = false,
        val fast: Boolean = true,
    )

    var show by mutableStateOf(Show())

    private fun Long?.count() = this?.takeIf { it >= 0 }
    private fun Long?.plusCount(other: Long?): Long? =
        if (this == null || other == null || this > Long.MAX_VALUE - other) null else this + other

    private fun compact(count: Long): String {
        if (count < 10_000) return count.toString()
        val tenths = count / 100 + if (count % 100 >= 50) 1 else 0
        return if (tenths % 10 == 0L) "${tenths / 10}K" else "${tenths / 10}.${tenths % 10}K"
    }

    fun usageOf(c: MessageCandidate): ReplyUsage? =
        usageOf(c, Jsonx.decodeOrNull<GenerationMetadata>(c.generationMetadataJson))

    internal fun usageOf(c: MessageCandidate, meta: GenerationMetadata?): ReplyUsage? {
        val usage = meta?.usage ?: Jsonx.decodeOrNull<UsageTokens>(c.usageJson)
        val seconds = meta?.totalDurationMs?.let { total -> (total - (meta.firstTokenLatencyMs ?: 0L)).takeIf { it > 0 }?.div(1000.0) }
        if (usage == null) return if (seconds == null && c.reasoningDurationSec == null) null
            else ReplyUsage(null, null, false, null, null, null, seconds, c.reasoningDurationSec)
        val reasoning = usage.reasoningTokens.count()
        val included = usage.outputTokensIncludeReasoning != false
        val output = usage.outputTokens.count()
        val generated = if (included) output else output.plusCount(reasoning)
        val read = usage.cacheReadInputTokens.count()
        val write = usage.cacheWriteInputTokens.count() ?:
            usage.cacheWriteShortTokens.count().plusCount(usage.cacheWriteLongTokens.count())
        // Claude reports uncached input separately. Inclusive-input adapters already count cache hits.
        val input = usage.inputTokens.count()
        val prompt = if (usage.inputTokensIncludeCache == false) input.plusCount(read).plusCount(write) else input
        return ReplyUsage(
            reasoningTokens = reasoning,
            answerTokens = output?.let { if (reasoning != null && included) (it - reasoning).coerceAtLeast(0) else it },
            mixed = reasoning == null && included,
            generatedTokens = generated,
            totalTokens = usage.totalTokens.count() ?: prompt.plusCount(generated),
            cachedTokens = read,
            writtenTokens = write,
            fastRequested = usage.fastRequested == true || usage.requestedServiceTier?.lowercase() in fastTiers,
            reportedTier = usage.serviceTier?.trim()?.lowercase()?.takeIf { it in displayedTiers },
            conflictingTiers = "inconsistent_service_tier" in usage.pricingWarnings,
            seconds = seconds,
            thinkingSeconds = c.reasoningDurationSec,
        )
    }

    /** "思考 320 · 正文 580 · 整体 4200（缓存 3000） · 38 tps"; what was not reported is counted in characters or left out. */
    fun line(u: ReplyUsage?, reasoning: String, text: String, s: Show = show): String? {
        val chars = s.inChars
        val thought = reasoning.isNotBlank()
        val parts = buildList {
            if (s.reasoning && thought) add(if (!chars && u?.reasoningTokens != null) "思考 ${compact(u.reasoningTokens)}" else "思考 ${reasoning.length} 字")
            if (s.answer && text.isNotBlank()) add(when {
                chars || u?.answerTokens == null -> "正文 ${text.length} 字"
                thought && u.mixed -> "输出 ${compact(u.answerTokens)}"
                else -> "正文 ${compact(u.answerTokens)}"
            })
            val cache = buildList {
                if (s.cached) u?.cachedTokens?.takeIf { it > 0 }?.let { add(if (s.written) "缓存读 ${compact(it)}" else "缓存 ${compact(it)}") }
                if (s.written) u?.writtenTokens?.takeIf { it > 0 }?.let { add("缓存写 ${compact(it)}") }
            }.joinToString(" · ")
            if (s.total && u?.totalTokens != null) {
                add("整体 ${compact(u.totalTokens)}" + (if (chars) " token" else "") + (if (cache.isEmpty()) "" else "（$cache）"))
            } else if (cache.isNotEmpty()) add(cache)
            val seconds = u?.seconds
            if (s.speed && seconds != null) {
                if (chars) add("${rate((reasoning.length + text.length) / seconds)} 字/秒")
                else u.generatedTokens?.let { add("${rate(it / seconds)} tps") }
            }
            if (s.fast) u?.fastStatus?.let { add(it) }
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }

    fun detail(u: ReplyUsage, hasThought: Boolean = true): String = buildList {
        fun Long?.raw() = this?.toString() ?: "未报告"
        add("整体 ${u.totalTokens.raw()} token")
        val thought = if (hasThought || u.reasoningTokens != null) "思考 ${u.reasoningTokens.raw()} · " else ""
        val output = if (u.mixed && hasThought) "输出" else "正文"
        add("$thought$output ${u.answerTokens.raw()}")
        add("缓存读取 ${u.cachedTokens.raw()} · 缓存写入 ${u.writtenTokens.raw()}")
        if (u.fastRequested || u.reportedTier != null) {
            val requested = if (u.fastRequested) "已请求 Fast · " else ""
            add("${requested}实际档位 ${if (u.conflictingTiers) "报告不一致" else u.reportedTier ?: "未报告"}")
        }
    }.joinToString("\n")

    private fun rate(v: Double) = if (v >= 10) v.roundToLong().toString() else "%.1f".format(v)
}
