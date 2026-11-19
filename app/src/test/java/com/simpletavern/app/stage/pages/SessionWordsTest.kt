package com.simpletavern.app.stage.pages

import android.app.Application
import com.simpletavern.app.stage.session.ModelSettings
import com.simpletavern.core.model.StError
import com.simpletavern.core.model.UsageSummary
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class SessionWordsTest {
    @Test fun extraHeadersAreReadLineByLine() {
        assertEquals(mapOf("X-Title" to "SimpleTavern", "HTTP-Referer" to "https://a.example/b"),
            ModelSettings.parseHeaders("X-Title: SimpleTavern\n\n  HTTP-Referer: https://a.example/b  \n"))
        assertTrue(ModelSettings.parseHeaders(" \n").isEmpty())
    }

    @Test fun aHeaderWithoutAColonOrHoldingAKeyIsRefused() {
        for (bad in listOf("没有冒号", "Authorization: Bearer abc", "X-Api-Key: abc")) {
            try { ModelSettings.parseHeaders(bad); fail(bad) } catch (_: StError.Validation) {}
        }
    }

    @Test fun headersComeBackAsTheyWereWritten() {
        assertEquals("X-Title: SimpleTavern", ModelSettings.headersText(JSONObject().put("headers", JSONObject().put("X-Title", "SimpleTavern"))))
        assertEquals("", ModelSettings.headersText(null))
    }

    @Test fun theContextSizeLeavesTheOtherParametersAlone() {
        val params = """{"model":"m"}"""
        val set = SessionPromptWords.withBudget(params, 256_000)
        assertEquals(256_000, SessionPromptWords.budgetOf(set))
        assertEquals("m", JSONObject(set!!).getString("model"))
        assertEquals(params, SessionPromptWords.withBudget(set, null))
        assertNull(SessionPromptWords.budgetOf(params))
        assertNull(SessionPromptWords.withBudget(null, null))
    }

    @Test fun theUsageRangesStartWhereTheySay() {
        val zone = ZoneId.of("Asia/Shanghai")
        val now = Instant.parse("2026-11-06T10:00:00Z")
        assertEquals("2026-11-05T16:00:00Z", UsageWords.since("today", now, zone))
        assertEquals("2026-10-30T10:00:00Z", UsageWords.since("7", now, zone))
        assertNull(UsageWords.since("all", now, zone))
    }

    private fun summary(full: String, read: String) = UsageSummary(1, emptyMap(), "0", "0", read, "0", 0, 0, 0, emptyList(), 0, 0, "e", fullInputTokens = full)

    @Test fun theCacheRateIsOfAllInput() {
        assertEquals("75.0%", UsageWords.cacheRate(summary("4000", "3000")))
        assertNull("no input", UsageWords.cacheRate(summary("0", "0")))
    }
}
