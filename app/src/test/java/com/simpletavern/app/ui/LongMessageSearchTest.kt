package com.simpletavern.app.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import com.simpletavern.app.stage.pages.SessionSearch
import com.simpletavern.app.stage.session.StageCard
import com.simpletavern.app.stage.session.Suit
import org.junit.Assert.*
import org.junit.Test

class LongMessageSearchTest {
    private fun card(key: String, text: String) = StageCard(
        key, key, 1, Suit.CHARACTER, text, 1, 0, false, false, candidateIds = listOf(key),
    )

    @Test fun repeatedMatchesCanBeAddressedDirectlyAcrossVersionsAndMessages() {
        val text = "🌧雨".repeat(50_000)
        val hits = SessionSearch.matches(listOf(card("old", "有雨"), card("new", text)), "雨")
        assertEquals(50_001, hits.size)
        val index = searchBody(text, AnnotatedString(text), "雨")!!
        for (at in listOf(49_999, 0, 1024, 40_010, 4, 5, 6)) {
            val expected = 3 * at + 2
            assertEquals(expected, hits.offsetAt(at))
            assertEquals(expected, index.offsets[at])
            val excerpt = SessionSearch.preview(text, "雨", at, Color.Yellow, around = 1, offset = expected)
            val mark = excerpt.spanStyles.single()
            assertEquals("雨", excerpt.text.substring(mark.start, mark.end))
        }
        assertEquals(1, hits.offsetAt(50_000))
        assertEquals(50_000, hits.step(0, -1))
        assertEquals(0, hits.step(50_000, 1))
    }

    @Test fun useRenderedOffsetsAndPreserveMarkdownStyles() {
        val source = "风雨 **雨**，雨停了"
        val rendered = formatted(source, Color.Gray)
        val search = searchBody(source, rendered, "雨")!!
        assertSame(rendered, search.body)
        val marked = search.mark(search.offsets[1], 1, Color.Yellow)
        assertEquals("风雨 雨，雨停了", marked.text)
        assertEquals(FontWeight.Bold, marked.spanStyles.first().item.fontWeight)
        assertEquals(3, marked.spanStyles.last().start)
        assertEquals(Color.Yellow, marked.spanStyles.last().item.background)
    }

    @Test fun hiddenLinksNeverMakeTheNextVisibleHitStandInForTheFirst() {
        val source = "[资料](https://example.org/News) news"
        val rendered = formatted(source, Color.Gray)
        val search = searchBody(source, rendered, "news")!!
        assertEquals(source, search.body.text)
        assertEquals(source.indexOf("News"), search.offsets[0])
        assertEquals(source.indexOf("news"), search.offsets[1])
        assertNull(searchBody(source, rendered, "不存在"))
    }

    @Test fun reverseLayoutKeepsOneQuarterOfTheViewportBeforeTheHit() {
        assertEquals(-7800f, lineCorrection(8000f, 40f, 840), 0f)
        assertEquals(880f, lineCorrection(-780f, 40f, 440), 0f)
        assertEquals(0f, lineCorrection(0f, 40f, 15), 0f)
    }
}
