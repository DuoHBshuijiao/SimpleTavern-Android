package com.simpletavern.app.stage.pages

import android.app.Application
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class GlobalSearchStateTest {
    private class Source(val size: Int = 120) : GlobalSearchSource {
        val offsets = mutableListOf<Int>()
        var lookups = 0
        var loading: CompletableDeferred<Unit>? = null
        var checking: CompletableDeferred<Unit>? = null
        var deleted = false
        var failing = false
        var duplicate = false
        override suspend fun fetch(term: String, offset: Int, limit: Int): List<GlobalHit> {
            offsets += offset
            loading?.await()
            if (failing) error("暂时不可用")
            return (offset until minOf(offset + limit, size)).map { i ->
                val id = if (duplicate && i == 50) 49 else i
                GlobalHit("chat", "node$id", "id$id", "标题", term, canOpen = i != 2)
            }
        }

        override suspend fun resolve(hit: GlobalHit, term: String): GlobalHit? {
            lookups++
            checking?.await()
            return hit.takeUnless { deleted }
        }
    }

    @Test fun returningReusesTheSameListAndSelectedResultWithoutFetchingEarlierPagesAgain() = runBlocking {
        val state = GlobalSearchState()
        val source = Source()
        state.edit(" 雨声 ")
        val page = state.results
        state.load(page, source)
        assertTrue(page.more)
        state.load(page, source)
        val anchor = page.list
        val hit = page.rows[85]
        assertSame(hit, state.resolve(page, hit, source))
        // Re-enter the page with the same navigation state, and revalidate only the selected row.
        val returned = state.results
        val previous = returned.rows.single { it.candidateId == returned.selected }
        assertSame(hit, state.resolve(returned, previous, source))
        assertEquals(" 雨声 ", state.query)
        assertEquals("雨声", returned.term)
        assertSame(anchor, returned.list)
        assertEquals("id85", returned.selected)
        assertEquals(100, returned.rows.size)
        assertEquals(listOf(0, 50), source.offsets)
        assertEquals(2, source.lookups)
        state.load(returned, source)
        assertEquals(120, returned.rows.size)
        assertFalse(returned.more)
        state.load(returned, source)
        assertEquals(listOf(0, 50, 100), source.offsets)
    }

    @Test fun aPendingLookupCannotOpenAnOldQueryEvenWhenTheSameTextIsTypedAgain() = runBlocking {
        val state = GlobalSearchState()
        val source = Source()
        state.edit("巷口")
        val old = state.results
        state.load(old, source)
        val gate = CompletableDeferred<Unit>()
        source.checking = gate
        val opening = async(start = CoroutineStart.UNDISPATCHED) { state.resolve(old, old.rows[0], source) }
        assertTrue(old.checking)
        assertNull(state.resolve(old, old.rows[1], source))
        state.edit("")
        state.edit("巷口")
        gate.complete(Unit)
        assertNull(opening.await())
        assertNull(state.results.selected)
        assertTrue(state.results.rows.isEmpty())
        assertEquals(1, source.lookups)
    }

    @Test fun repeatedLoadAndLateCompletionCannotPolluteANewQuery() = runBlocking {
        val state = GlobalSearchState()
        val source = Source()
        state.edit("天晴")
        val old = state.results
        val gate = CompletableDeferred<Unit>()
        source.loading = gate
        val pending = async(start = CoroutineStart.UNDISPATCHED) { state.load(old, source) }
        state.load(old, source)
        assertEquals(listOf(0), source.offsets)
        state.edit("夜晚")
        gate.complete(Unit)
        pending.await()
        assertTrue(old.rows.isEmpty())
        assertTrue(state.results.rows.isEmpty())
        state.load(state.results, source)
        assertTrue(state.results.rows.all { it.snippet == "夜晚" })
    }

    @Test fun aDeletedCandidateOrPreviewCannotOpenAndTheFollowingPageCanFillTheGap() = runBlocking {
        val state = GlobalSearchState()
        val source = Source()
        state.edit("灯光")
        val page = state.results
        state.load(page, source)
        assertNull(state.resolve(page, page.rows[2], source))
        assertEquals(0, source.lookups)
        val hit = page.rows.first()
        state.resolve(page, hit, source)
        source.deleted = true
        assertNull(state.resolve(page, hit, source))
        assertNull(page.selected)
        assertFalse(hit in page.rows)
        assertNotNull(page.notice)
        state.load(page, source)
        assertEquals(listOf(0, 49), source.offsets)
        assertEquals(page.rows.size, page.rows.distinctBy { it.candidateId }.size)
    }

    @Test fun failuresRetryAtTheSameOffsetAndDuplicateSourceRowsDoNotBreakPaging() = runBlocking {
        val state = GlobalSearchState()
        val source = Source()
        state.edit("书店")
        val page = state.results
        state.load(page, source)
        source.failing = true
        state.load(page, source)
        assertNotNull(page.error)
        assertFalse(page.loading)
        assertEquals(50, page.rows.size)
        source.failing = false
        source.duplicate = true
        state.load(page, source)
        assertNull(page.error)
        assertEquals(99, page.rows.size)
        state.load(page, source)
        assertEquals(listOf(0, 50, 50, 100), source.offsets)
        assertFalse(page.more)
    }
}
