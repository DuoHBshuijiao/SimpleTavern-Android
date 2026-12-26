package com.simpletavern.app.stage.pages

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import com.simpletavern.app.stage.session.StageCard
import com.simpletavern.app.stage.session.Suit
import org.junit.Assert.*
import org.junit.Test

class SessionSearchBarTest {
    private fun card(key: String, vararg versions: String, live: Boolean = false) = StageCard(
        key, key, 1, Suit.CHARACTER, versions.last(), versions.size, versions.lastIndex,
        live, thinking = false, texts = versions.toList(),
        candidateIds = List(versions.size - if (live) 1 else 0) { "$key-$it" },
    )

    @Test fun everyOccurrenceIncludingOtherVersionsCanBeReachedInBothDirections() {
        val cards = List(101) { card("old$it", "lAnTern") } +
            card("new", "LANTERN", "lantern and Lantern")
        val hits = SessionSearch.matches(cards, " lantern ")
        assertEquals(104, hits.size)
        assertEquals(SearchHit(101, 1, "new-1", "lantern", 0), hits.first())
        assertEquals(SearchHit(101, 1, "new-1", "lantern", 1), hits[1])
        assertEquals(SearchHit(101, 0, "new-0", "lantern", 0), hits[2])
        assertEquals("old0-0", hits.last().candidateId)
        assertEquals(103, hits.step(0, -1))
        assertEquals(0, hits.step(103, 1))
        assertEquals(2, hits.step(1, 1))
        assertEquals(1, hits.step(2, -1))
        assertEquals(-1, SessionSearch.matches(emptyList(), "a").step(-1, 1))
        assertTrue(SessionSearch.matches(cards, "  ").isEmpty())
    }

    @Test fun aSavedCandidateRemainsAddressableAfterTheCardIndexChanges() {
        val older = card("old", "雨")
        val result = card("target", "雨雨", "晴")
        val first = SessionSearch.matches(listOf(older, result), "雨")
        val selected = first[1]
        val second = SessionSearch.matches(listOf(result, card("new", "雨雨雨")), "雨")
        val index = second.find(selected.candidateId!!, selected.occurrence)
        assertEquals(4, index)
        assertEquals(selected.copy(card = 0), second[index])
        assertEquals(-1, second.find("removed", 0))
        assertEquals(4, second.find("target-0", 20))
        assertEquals(0, second.step(-1, 1))
        assertEquals(4, second.step(-1, -1))
    }

    @Test fun aStreamingRerollIncludesSavedVersionsAndOmitsDrafts() {
        val hits = SessionSearch.matches(
            listOf(card("pending", "雨"), card("reply", "雨", "雨雨", live = true)), "雨",
        )
        assertEquals(listOf(SearchHit(1, 0, "reply-0", "雨", 0)), hits)
    }

    @Test fun highlightingKeepsTheOriginalStylesAndMarksOnlyTheChosenOccurrence() {
        val text = buildAnnotatedString {
            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append("雪") }
            append("后，雪停了。")
        }
        val marked = SessionSearch.highlight(text, "雪", 1, Color.Yellow)
        assertEquals(text.text, marked.text)
        assertEquals(text.spanStyles.single(), marked.spanStyles.first())
        val mark = marked.spanStyles.last()
        assertEquals(3, mark.start)
        assertEquals(4, mark.end)
        assertEquals(Color.Yellow, mark.item.background)
        assertSame(text, SessionSearch.highlight(text, "雪", 2, Color.Yellow))
        assertNull(SessionSearch.range("aaaa", "aa", 2))
        assertEquals(2..3, SessionSearch.range("aaaa", "aa", 1))
        assertNull(SessionSearch.range("文字", "", 0))
    }

    @Test fun thePreviewShowsTheSelectedMatchInLongTextWithoutSplittingEmoji() {
        val text = "还在下雨" + "。".repeat(80_000) + "🌧雨🌧结尾"
        val preview = SessionSearch.preview(text, "雨", 1, Color.Yellow, around = 1)
        assertEquals("…🌧雨🌧…", preview.text)
        val span = preview.spanStyles.single()
        assertEquals("雨", preview.text.substring(span.start, span.end))
        val noMatch = AnnotatedString("无")
        assertSame(noMatch, SessionSearch.highlight(noMatch, "雨", 0, Color.Yellow))
    }
}
