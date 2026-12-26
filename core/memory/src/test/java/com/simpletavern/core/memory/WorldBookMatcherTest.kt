package com.simpletavern.core.memory

import com.simpletavern.core.model.ChatRole
import com.simpletavern.core.model.ContextMessage
import com.simpletavern.core.model.WorldBook
import com.simpletavern.core.model.WorldBookAttachment
import com.simpletavern.core.model.WorldBookEntry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class WorldBookMatcherTest {
    private fun row(pattern: String, id: String = pattern) = WorldBookEntry(id, regex = pattern, content = "正文")
    private fun book(vararg entries: WorldBookEntry) =
        WorldBook("book", "书", entries.toList(), createdAt = "", updatedAt = "")
    private fun input(vararg lines: String) = lines.map { ContextMessage(ChatRole.user, it) }

    @Test fun desktopEditorAndLiveMultilineHaveDifferentDefaults() = runBlocking {
        // Same cases run against regexCompat.ts and match_worldbook_entries in desktop generate.py.
        val rules = listOf("/keyWORD/iu", "^old$", "/old.*keyword/is", "  keyword  ", "", "[", "keyword",
            "/keyword/ig", "/keyword/ii", "/a[//]b/u", "(?i:KEYWORD)")
        val entries = rules.mapIndexed { i, regex -> row(regex, i.toString()).copy(enabled = i != 6) }
        val books = listOf(book(*entries.toTypedArray()))
        val messages = input("old", "keyword a/b")
        val report = WorldBookMatcher.preview(books, messages, singleEntry = true)
        assertEquals(listOf("0", "1", "2", "3", "9", "10"), report.filter { it.triggered }.map { it.entry.id })
        assertEquals("keyword", report[0].editorHit?.sample)
        assertNull(report[1].editorHit?.sample)
        assertEquals("old", report[1].hit?.sample)
        assertEquals("old\nkeyword", report[2].editorHit?.sample)
        assertNull(report[4].editorHit)
        assertEquals(WorldBookProblem.INVALID, report[5].hit?.problem)
        assertEquals("keyword", report[6].editorHit?.sample)
        val notes = mutableListOf<String>()
        val live = WorldBookPlan(books, emptyList(), 2).match(messages, notes)
        assertEquals(report.filter { it.triggered }.map { it.entry }, live.single().entries)
        assertEquals(listOf("invalid_worldbook_regex_skipped"), notes)
        assertEquals(listOf("0", "3", "9", "10"), WorldBookMatcher.preview(books, messages,
            listOf(WorldBookAttachment("book", 1))).filter { it.triggered }.map { it.entry.id })
    }

    @Test fun flagsAreCaseInsensitiveAndUnknownSuffixesPreserveTheRawPattern() = runBlocking {
        val rules = book(row("/a\\/b/IU"), row("/^End$/Im"), row("/case/ig"), row("/case/iI"), row("/x/y/"))
        val result = WorldBookMatcher.preview(listOf(rules), input("A/b\nEND\n/case/ig /case/iI /x/y/"), singleEntry = true)
        assertEquals(listOf("A/b", "END", "/case/ig", "/case/iI", "/x/y/"), result.map { it.editorHit?.sample })
        assertEquals(result.map { it.editorHit }, result.map { it.hit })
    }

    @Test fun attachmentZeroInheritsWhileAnExplicitZeroScansAnEmptyString() = runBlocking {
        val books = listOf(book(
            row("missing"), row(""), row("["), row("missing").copy(enabled = false),
            row("missing").copy(scanDepth = 0), row("^$").copy(scanDepth = 0),
            row("").copy(scanDepth = 0, constantActive = true),
        ))
        val attachments = listOf(WorldBookAttachment("book", 0, 9), WorldBookAttachment("book", 1, 1))
        val rows = WorldBookMatcher.preview(books, input("test"), attachments, defaultScanDepth = 0)
        assertEquals(listOf(true, true, true, false, false, true, true), rows.map { it.triggered })
        assertEquals(WorldBookProblem.INVALID, rows[2].hit?.problem)
        assertTrue(rows.all { it.insertDepth == 9 })
        assertEquals("", rows[5].hit?.sample)
        val positive = WorldBookMatcher.preview(books, input("test"), attachments, defaultScanDepth = 2)
        assertEquals(2, positive.first().scanDepth)
        assertFalse(positive.first().triggered)
        assertFalse(positive[1].triggered)
    }

    @Test fun explicitDepthExcludesSystemAndToolsAndRikkaPreservesCaseAndPosition() = runBlocking {
        fun rikka(regex: String) = row(regex).copy(scanDepth = 2, position = "at_depth", injectDepth = 3)
        val books = listOf(book(
            rikka("(?i:(?:\\QKEY.WORD\\E)|(?:\\Qanother\\E))"), rikka("(?-i:(?:\\QKEY.WORD\\E))"),
            rikka("(?!)"), rikka("^first$"), rikka("hidden"), row("hidden"),
            rikka("key").copy(position = "unknown"), row("hidden").copy(content = "  "),
        ))
        val messages = listOf(ContextMessage(ChatRole.user, "first"), ContextMessage(ChatRole.assistant, "key.word"),
            ContextMessage(ChatRole.system, "hidden"), ContextMessage(ChatRole.tool, "hidden"))
        val report = WorldBookMatcher.preview(books, messages)
        assertEquals(listOf(true, false, false, false, false, true, true, true), report.map { it.triggered })
        assertEquals(3, report.first().insertDepth)
        assertEquals("key.word", report.first().hit?.sample)
        assertFalse(report[6].positionSupported)
        assertFalse(report[7].hasBody)
        assertEquals(2, report.count { it.injectable })
        assertTrue(report.all { it.hit?.problem == null })
    }

    @Test fun sortOrderAndBudgetTrimmingAreRecomputedFromTheCurrentWindow() = runBlocking {
        val rules = book(row("recent").copy(orderIndex = 2), row("old"), row("recent", "duplicate"))
        val plan = WorldBookPlan(listOf(rules), emptyList(), 3)
        val first = plan.match(input("old", "recent")).single().entries
        val trimmed = plan.match(input("recent")).single().entries
        val next = plan.match(input("old")).single().entries
        assertEquals(listOf("old", "duplicate", "recent"), first.map { it.id })
        assertEquals(listOf("duplicate", "recent"), trimmed.map { it.id })
        assertEquals(listOf("old"), next.map { it.id })
    }

    @Test fun lookaroundsBackreferencesAndImportedSelectiveKeywordsStillWork() = runBlocking {
        val rules = book(row("(?<=灯)塔(?=见)"), row("(abc)\\1"), row("(?i:(?s)(?=.*(?:\\Qdragon\\E))(?=.*(?:\\Qcave\\E)).*)"))
        rules.entries.forEach { assertNull(WorldBookMatcher.validationError(it)) }
        val result = WorldBookMatcher.preview(listOf(rules), input("灯塔见 abcabc Dragon", "CAVE"))
        assertEquals("塔", result[0].hit?.sample)
        assertEquals("abcabc", result[1].hit?.sample)
        assertTrue(result.all { it.triggered })
        assertFalse(WorldBookMatcher.preview(listOf(rules), input("dragon")).last().triggered)
    }

    @Test(timeout = 5000) fun expensiveFailuresDoNotHideLaterEntriesAndLimitsNeverTruncateSilently() = runBlocking {
        val tooLong = row("a".repeat(4001))
        assertNotNull(WorldBookMatcher.validationError(tooLong))
        assertNotNull(WorldBookMatcher.validationError(row("/[/")))
        assertNull(WorldBookMatcher.validationError(row(" ")))
        val rules = book(tooLong, row("(a+)+$"), row("(?=(a+)+$)"), row("!"))
        val report = WorldBookMatcher.preview(listOf(rules), input("a".repeat(8192) + "!"))
        assertEquals(WorldBookProblem.TOO_LONG, report[0].hit?.problem)
        assertFalse(report[1].triggered)
        assertNull(report[1].hit?.problem)
        assertTrue(report[2].hit?.problem in setOf(WorldBookProblem.TIMEOUT, WorldBookProblem.COMPLEX))
        assertTrue(report.last().triggered)
        val long = WorldBookMatcher.preview(listOf(book(row("(?=x)"), row("x+"))), input("x".repeat(32_769)))
        assertEquals(WorldBookProblem.COMPAT_WINDOW, long.first().hit?.problem)
        assertEquals(161, long.last().hit?.sample?.length)
        val oversized = WorldBookMatcher.preview(listOf(book(row("x"), row("").copy(constantActive = true))),
            input("x".repeat(250_000), "x".repeat(250_000)))
        assertEquals(WorldBookProblem.WINDOW, oversized.first().hit?.problem)
        assertTrue(oversized.last().triggered)
    }
}
