package com.simpletavern.app.stage.session

import com.simpletavern.core.data.Jsonx
import com.simpletavern.core.model.ChatRole
import com.simpletavern.core.model.GenerationMetadata
import com.simpletavern.core.model.MessageCandidate
import com.simpletavern.core.model.UsageTokens
import org.junit.Assert.*
import org.junit.Test

class CardStatsTest {
    private fun reply(usage: UsageTokens?, total: Long? = null, first: Long? = null) = MessageCandidate(
        "c1", ChatRole.assistant, "正文", createdAt = "2026-11-06T00:00:00Z",
        generationMetadataJson = Jsonx.encode(GenerationMetadata(requestId = "r1", usage = usage, totalDurationMs = total, firstTokenLatencyMs = first)),
    )
    private val all = CardStats.Show(reasoning = true, answer = true, total = true, cached = true, speed = true)
    private val usage = UsageTokens(inputTokens = 3000, outputTokens = 900, totalTokens = 3900, reasoningTokens = 300,
        cacheReadInputTokens = 2000, outputTokensIncludeReasoning = true)

    @Test fun everythingInTokens() {
        val u = CardStats.usageOf(reply(usage, total = 31_000, first = 1_000))
        assertEquals("思考 300 · 正文 600 · 整体 3900（缓存 2000） · 30 tps", CardStats.line(u, "想了想", "写了字", all))
    }

    @Test fun byDefaultOnlyReasoningAndAnswer() {
        val u = CardStats.usageOf(reply(usage, total = 31_000, first = 1_000))
        assertEquals("思考 300 · 正文 600", CardStats.line(u, "想了想", "写了字", CardStats.Show()))
    }

    @Test fun inCharactersOnlyTheDisplayChanges() {
        val u = CardStats.usageOf(reply(usage, total = 2_000, first = 1_000))
        assertEquals("思考 3 字 · 正文 3 字 · 整体 3900 token（缓存 2000） · 6.0 字/秒",
            CardStats.line(u, "想了想", "写了字", all.copy(inChars = true)))
    }

    @Test fun geminiCountsReasoningApartFromOutput() {
        val u = CardStats.usageOf(reply(UsageTokens(inputTokens = 100, outputTokens = 50, reasoningTokens = 20, outputTokensIncludeReasoning = false), total = 1_000))
        assertEquals("思考 20 · 正文 50 · 整体 170 · 70 tps", CardStats.line(u, "想", "写", all))
    }

    @Test fun anUnsplitOutputIsNotCalledTheAnswer() {
        val u = CardStats.usageOf(reply(UsageTokens(outputTokens = 500, totalTokens = 600)))
        assertEquals("思考 1 字 · 输出 500", CardStats.line(u, "想", "写", CardStats.Show()))
        assertEquals("no reasoning, so it is the answer", "正文 500", CardStats.line(u, "", "写", CardStats.Show()))
    }

    @Test fun whatWasNotReportedFallsBackOrIsLeftOut() {
        assertEquals("思考 1 字 · 正文 2 字", CardStats.line(null, "想", "写字", all))
        assertNull("nothing chosen", CardStats.line(null, "想", "写字", CardStats.Show(reasoning = false, answer = false)))
        assertEquals("cached alone, and none is not worth saying", "缓存 5",
            CardStats.line(CardStats.usageOf(reply(UsageTokens(cacheReadInputTokens = 5))), "", "", CardStats.Show(cached = true)))
        assertNull(CardStats.line(CardStats.usageOf(reply(UsageTokens(cacheReadInputTokens = 0))), "", "", CardStats.Show(cached = true)))
    }

    @Test fun cacheWriteAndFastResultsAreIndependentAndLargeValuesExpandExactly() {
        val u = CardStats.usageOf(reply(usage.copy(inputTokens = 11000, outputTokens = 1400, totalTokens = 12400,
            cacheWriteInputTokens = 321, fastRequested = true, serviceTier = "default")))!!
        val on = CardStats.Show(false, false, total = true, cached = true, written = true)
        assertEquals("整体 12.4K（缓存读 2000 · 缓存写 321） · Fast 未生效", CardStats.line(u, "", "", on))
        assertEquals("缓存写 321", CardStats.line(u, "", "", on.copy(total = false, cached = false, fast = false)))
        assertTrue(CardStats.detail(u).contains("整体 12400 token"))
        assertTrue(CardStats.detail(u).contains("实际档位 default"))
    }

    @Test fun separateCacheWritesAndReadsAreIncludedOnlyWhenExcludedFromInput() {
        val counts = UsageTokens(inputTokens = 10, outputTokens = 20, cacheReadInputTokens = 35,
            cacheWriteShortTokens = 4, cacheWriteLongTokens = 6, inputTokensIncludeCache = false)
        val claude = CardStats.usageOf(reply(counts))!!
        assertEquals(75L, claude.totalTokens)
        assertEquals(10L, claude.writtenTokens)
        assertEquals(30L, CardStats.usageOf(reply(counts.copy(inputTokensIncludeCache = true)))!!.totalTokens)
        assertNull(CardStats.usageOf(reply(counts.copy(cacheWriteLongTokens = null)))!!.totalTokens)
        assertNull(CardStats.usageOf(reply(counts.copy(inputTokens = Long.MAX_VALUE)))!!.totalTokens)
    }

    @Test fun missingOrInconsistentTierCannotProveSuccessOrFallback() {
        fun result(tier: String?, warnings: List<String> = emptyList()) =
            CardStats.usageOf(reply(UsageTokens(fastRequested = true, serviceTier = tier, pricingWarnings = warnings)))!!
        assertEquals("Fast 已生效", result("PRIORITY").fastStatus)
        assertEquals("Fast 已生效", result("fast").fastStatus)
        assertEquals("Fast 未生效", result("standard").fastStatus)
        assertEquals("Fast 未确认", result(null).fastStatus)
        assertEquals("Fast 未确认", result("untrusted-tier").fastStatus)
        assertFalse(CardStats.detail(result("untrusted-tier")).contains("untrusted-tier"))
        assertEquals("Fast 档位不一致", result("fast", listOf("inconsistent_service_tier")).fastStatus)
        assertNull(CardStats.usageOf(reply(usage))?.fastStatus)
    }
}
