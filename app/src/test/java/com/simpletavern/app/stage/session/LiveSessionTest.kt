package com.simpletavern.app.stage.session

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.os.ResultReceiver
import com.simpletavern.core.api.ForegroundTaskHost
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.model.CharacterCard
import com.simpletavern.core.model.ModelPreset
import com.simpletavern.app.stage.scene.CardPrint.Suit
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import com.simpletavern.testing.fakes.FakeLlmServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.util.Collections

/**
 * The stage's session layer against the whole backend and the fake model (M0): what the column of cards does
 * while a reply is written. These are the regressions found on the phone in stages 3 and 4: the reply card
 * jumping when the reply is saved, regeneration showing an extra card, retry after a failed reply, and
 * switching versions.
 *
 * [drive] keeps the main looper (LiveSession's dispatcher) turning, with the clock moving, and plays the
 * foreground service every generation task waits for.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class LiveSessionTest {
    private lateinit var core: SimpleTavernCore
    private val fake = FakeLlmServer(port = 0, charsPerSecond = 4_000.0)
    private val at = "2026-11-02T00:00:00Z"
    private var session: LiveSession? = null
    private val watcher = CoroutineScope(Dispatchers.Main)

    @Before fun open() {
        FakeAndroidKeyStore.install()
        listOf(SimpleTavernCore::class.java, AppDatabase::class.java).forEach {
            it.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        }
        fake.start()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        drive {
            core.onProcessStart()
            val config = JSONObject().put("protocol", "openai_compatible_chat").put("baseUrl", fake.baseUrl)
                .put("model", "fake-think").put("models", JSONArray(FakeLlmServer.Mode.entries.map { it.model }))
            core.savePreset(ModelPreset(PRESET, "假模型", config.toString(), at, at))
            core.setProviderCredential(PRESET, FakeLlmServer.KEY)
            core.saveCharacter(CharacterCard(HERO, "掌柜", firstMessage = "（开场白）店里还亮着灯。", createdAt = at, updatedAt = at))
        }
    }

    @After fun close() {
        watcher.cancel()
        session?.close()
        fake.stop()
    }

    private fun drive(timeoutMs: Long = 30_000, block: suspend CoroutineScope.() -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        val job = CoroutineScope(Dispatchers.Default).async { withTimeout(timeoutMs) { block() } }
        while (!job.isCompleted) {
            shadowOf(app).nextStartedService?.let(::serve)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5))
            Thread.sleep(2)
        }
        runBlocking { job.await() }
    }

    private fun serve(intent: Intent) {
        if (intent.action != ForegroundTaskHost.ACTION_ENSURE_HOST) return
        core.taskHost.promoted("test-host")
        @Suppress("DEPRECATION")
        intent.getParcelableExtra<ResultReceiver>(ForegroundTaskHost.EXTRA_READY_RECEIVER)?.send(ForegroundTaskHost.RESULT_READY, null)
    }

    private suspend fun useModel(chatId: String, model: String) {
        val params = JSONObject().put("model", model).toString()
        core.saveChat(core.getChat(chatId).let { it.copy(overrides = it.overrides.copy(presetId = PRESET, paramsJson = params)) })
    }

    /** A new session on [model], opened on the stage; every card list it publishes is kept in [seen]. */
    private suspend fun play(model: String): Pair<LiveSession, MutableList<List<StageCard>>> {
        val chat = core.createChat(HERO)
        useModel(chat.id, model)
        val seen = Collections.synchronizedList(mutableListOf<List<StageCard>>())
        val s = withContext(Dispatchers.Main) { LiveSession(core, chat.id).also { it.load() } }
        // Collected on the stage's own dispatcher, as the stage does; outside withContext, which would wait for it.
        watcher.launch { s.cards.collect { seen += it } }
        session = s
        return s to seen
    }

    /** Waits until no reply is being written and the newest card is a saved one. */
    private suspend fun settle(s: LiveSession) {
        delay(50)
        while (s.generating.value || s.cards.value.lastOrNull()?.live == true) delay(10)
        delay(100)
    }

    private suspend fun onMain(block: () -> Boolean) = withContext(Dispatchers.Main) { block() }

    @Test fun replyCardHoldsItsPlaceFromSendingToSaved() = drive {
        val (s, seen) = play("fake-think")
        assertEquals(1, s.cards.value.size)
        assertTrue(onMain { s.send("这么晚还开着？") })
        settle(s)
        val cards = s.cards.value
        assertEquals(3, cards.size)
        assertEquals(Suit.USER, cards[1].suit)
        assertEquals(Suit.CHARACTER, cards[2].suit)
        assertTrue(cards[2].markdown.startsWith("（第 1 次回复）"))
        assertEquals(FakeLlmServer.REASONING, cards[2].reasonings.single())
        // From the moment it was sent the column only grows, card by card, and the reply never blinks out.
        val sizes = seen.map { it.size }
        val after = sizes.dropWhile { it == 1 }
        assertTrue("sizes $sizes", after.zipWithNext().all { (a, b) -> b >= a })
        assertTrue("the reply card shows while thinking: $sizes", seen.any { it.size == 3 && it[2].live && it[2].thinking })
        // The card that stood for the reply while it was written is the one that holds the saved reply.
        val liveIds = seen.filter { it.size == 3 && it[2].live }.map { it[2].key }.toSet()
        assertTrue("live ids $liveIds, saved ${cards[2].key}", cards[2].key in liveIds)
    }

    @Test fun regenerationNeverShowsAnExtraCard() = drive {
        val (s, seen) = play("fake-fast")
        onMain { s.send("这么晚还开着？") }
        settle(s)
        val before = s.cards.value
        val from = seen.size
        assertTrue(onMain { s.swipe(2, before[2].versions) })
        settle(s)
        val during = seen.drop(from).map { it.size }
        assertTrue("sizes while regenerating: $during", during.all { it == 3 })
        val card = s.cards.value[2]
        assertEquals(2, card.versions)
        assertEquals(1, card.version)
        assertTrue(card.markdown.startsWith("（第 2 次回复）"))
        assertEquals(before[2].key, card.key)
    }

    @Test fun switchingVersionsShowsEachVersionsText() = drive {
        val (s, _) = play("fake-fast")
        onMain { s.send("这么晚还开着？") }
        settle(s)
        onMain { s.swipe(2, 1) }
        settle(s)
        assertTrue(onMain { s.swipe(2, 0) })
        while (s.cards.value[2].version != 0) delay(10)
        assertTrue(s.cards.value[2].markdown.startsWith("（第 1 次回复）"))
        assertTrue(onMain { s.swipe(2, 1) })
        while (s.cards.value[2].version != 1) delay(10)
        assertTrue(s.cards.value[2].markdown.startsWith("（第 2 次回复）"))
    }

    @Test fun aFailedReplyLeavesThePlayersCardLastAndRetryAnswersIt() = drive {
        val (s, _) = play("fake-500")
        onMain { s.send("在吗？") }
        settle(s)
        val cards = s.cards.value
        assertEquals("no reply card after the error", listOf(Suit.CHARACTER, Suit.USER), cards.map { it.suit })
        useModel(s.chatId, "fake-fast")
        assertTrue(onMain { s.retry() })
        settle(s)
        val after = s.cards.value
        assertEquals(3, after.size)
        assertEquals("在吗？", after[1].markdown)
        assertTrue(after[2].markdown.startsWith("（第 1 次回复）"))
        assertFalse("nothing left to retry", onMain { s.retry() })
    }

    // --- long-press operations (M1a) ---

    /** Two rounds on [model]: cards are the opening, then player, reply, player, reply. */
    private suspend fun twoRounds(model: String = "fake-fast"): LiveSession {
        val (s, _) = play(model)
        onMain { s.send("第一句") }
        settle(s)
        onMain { s.send("第二句") }
        settle(s)
        assertEquals(5, s.cards.value.size)
        return s
    }

    @Test fun editingACardChangesWhatItShows() = drive {
        val s = twoRounds()
        withContext(Dispatchers.Main) { s.edit(2, "改过的回复") }
        assertEquals("改过的回复", s.cards.value[2].markdown)
        assertEquals(5, s.cards.value.size)
    }

    @Test fun deletingACardLeavesTheOthersInOrder() = drive {
        val s = twoRounds()
        withContext(Dispatchers.Main) { s.delete(1) }
        val cards = s.cards.value
        assertEquals(4, cards.size)
        assertTrue(cards[1].markdown.startsWith("（第 1 次回复）"))
        assertEquals("第二句", cards[2].markdown)
    }

    @Test fun deletingAVersionShowsTheOneLeft() = drive {
        val (s, _) = play("fake-fast")
        onMain { s.send("在吗？") }
        settle(s)
        onMain { s.swipe(2, 1) }
        settle(s)
        assertEquals(2, s.cards.value[2].versions)
        withContext(Dispatchers.Main) { s.deleteVersion(2) }
        val card = s.cards.value[2]
        assertEquals(1, card.versions)
        assertTrue(card.markdown.startsWith("（第 1 次回复）"))
    }

    @Test fun regeneratingFromAnEarlierReplyDeletesWhatFollowsFirst() = drive {
        val s = twoRounds()
        assertEquals(2, s.after(2))
        assertTrue(onMain { s.regenerateFrom(2) })
        settle(s)
        val cards = s.cards.value
        assertEquals("only the cards up to the reply are left", 3, cards.size)
        assertEquals(2, cards[2].versions)
        assertTrue(cards[2].markdown.startsWith("（第 3 次回复）"))
    }

    @Test fun regeneratingFromAPlayerCardAnswersItAgain() = drive {
        val s = twoRounds()
        assertTrue(onMain { s.regenerateFrom(1) })
        settle(s)
        val cards = s.cards.value
        assertEquals(3, cards.size)
        assertEquals("第一句", cards[1].markdown)
        assertEquals(1, cards[2].versions)
        assertTrue(cards[2].markdown.startsWith("（第 3 次回复）"))
    }

    @Test fun nothingChangesWhileAReplyIsWritten() = drive {
        val (s, _) = play("fake-slow")
        onMain { s.send("慢慢说") }
        // Words coming: the task is running, so stopping it later ends it.
        while (s.cards.value.lastOrNull()?.let { it.live && !it.thinking } != true) delay(10)
        assertFalse(onMain { s.regenerateFrom(0) })
        assertTrue(runCatching { withContext(Dispatchers.Main) { s.delete(0) } }.isFailure)
        onMain { s.stop(); true }
        settle(s)
    }

    @Test fun forkingMakesASessionUpToTheCard() = drive {
        val s = twoRounds()
        val id = withContext(Dispatchers.Main) { s.fork(2) }
        assertNotEquals(s.chatId, id)
        val copied = core.pageMessages(id, 50, 0).filter { it.selected?.content?.isNotBlank() == true }
        assertEquals(3, copied.size)
        assertEquals(5, s.cards.value.size)
    }

    // --- found on the phone with stage-m1a: stopping and cut-off replies ---

    /** Waits for the reply being written to show [what]: some reasoning (thinking) or some answer. */
    private suspend fun writing(s: LiveSession, answer: Boolean) {
        while (s.cards.value.lastOrNull()?.let { it.live && if (answer) !it.thinking && it.markdown.length > 8 else it.reasonings.lastOrNull().orEmpty().length > 8 } != true) delay(10)
    }

    @Test fun aReplyCutOffKeepsWhatArrivedOnItsOwnCard() = drive {
        val (s, seen) = play("fake-cut")
        onMain { s.send("讲个故事") }
        settle(s)
        val cards = s.cards.value
        assertEquals(3, cards.size)
        assertTrue(cards[2].markdown.startsWith("（第 1 次回复）"))
        assertTrue(cards[2].markdown.length < FakeLlmServer.REPLY.length)
        assertTrue("never a fourth card: ${seen.map { it.size }}", seen.all { it.size <= 3 })
    }

    @Test fun aRerollCutOffBecomesANewVersionNotANewCard() = drive {
        val (s, seen) = play("fake-fast")
        onMain { s.send("在吗？") }
        settle(s)
        useModel(s.chatId, "fake-cut")
        val from = seen.size
        assertTrue(onMain { s.swipe(2, 1) })
        settle(s)
        assertTrue("sizes: ${seen.drop(from).map { it.size }}", seen.drop(from).all { it.size == 3 })
        val card = s.cards.value[2]
        assertEquals(2, card.versions)
        assertEquals(1, card.version)
        assertTrue(card.markdown, card.markdown.startsWith("（第 2 次回复）"))
        assertTrue(card.texts[0].startsWith("（第 1 次回复）"))
    }

    @Test fun stoppingMidAnswerKeepsWhatWasWritten() = drive {
        fake.charsPerSecond = 15.0
        val (s, seen) = play("fake-fast")
        onMain { s.send("慢慢说") }
        writing(s, answer = true)
        onMain { s.stop(); true }
        settle(s)
        val cards = s.cards.value
        assertEquals(3, cards.size)
        assertTrue(cards[2].markdown.startsWith("（第 1 次回复）"))
        assertTrue(seen.dropWhile { it.size < 3 }.all { it.size == 3 })
    }

    @Test fun stoppingWhileThinkingKeepsTheCardAndItsReasoning() = drive {
        val (s, seen) = play("fake-slow")
        onMain { s.send("慢慢说") }
        writing(s, answer = false)
        onMain { s.stop(); true }
        settle(s)
        val cards = s.cards.value
        assertEquals("the stopped reply keeps its card", 3, cards.size)
        assertTrue(cards[2].markdown.isBlank())
        assertTrue(cards[2].reasonings.single().isNotBlank())
        assertTrue("the card never blinks out: ${seen.map { it.size }}", seen.dropWhile { it.size < 3 }.all { it.size == 3 })
    }

    @Test fun stoppingARerollKeepsItAsAVersion() = drive {
        val (s, _) = play("fake-fast")
        onMain { s.send("在吗？") }
        settle(s)
        fake.charsPerSecond = 15.0
        assertTrue(onMain { s.swipe(2, 1) })
        writing(s, answer = true)
        onMain { s.stop(); true }
        settle(s)
        assertEquals(3, s.cards.value.size)
        val card = s.cards.value[2]
        assertEquals(2, card.versions)
        assertEquals(1, card.version)
        assertTrue(card.markdown.startsWith("（第 2 次回复）"))
    }

    @Test fun aRerollThatFailsGoesBackToTheVersionBefore() = drive {
        val s = twoRounds()
        useModel(s.chatId, "fake-500")
        assertTrue(onMain { s.swipe(4, 1) })
        settle(s)
        s.cards.value[4].let { assertEquals(1, it.versions); assertFalse(it.live); assertTrue(it.markdown.startsWith("（第 2 次回复）")) }
        val seen = Collections.synchronizedList(mutableListOf<List<StageCard>>())
        watcher.launch { s.cards.collect { seen += it } }
        delay(50)
        val from = seen.size
        assertTrue(onMain { s.regenerateFrom(2) })
        // The card being rewritten shows so straight away, without the cards after it.
        assertTrue(s.cards.value.size == 3 && s.cards.value[2].live)
        settle(s)
        val cards = s.cards.value
        assertEquals(3, cards.size)
        assertEquals(1, cards[2].versions)
        assertFalse(cards[2].live)
        assertTrue(cards[2].markdown.startsWith("（第 1 次回复）"))
        assertTrue("sizes: ${seen.drop(from).map { it.size }}", seen.drop(from).all { it.size == 3 })
    }

    // --- M1b ---

    @Test fun aFileGoesWithTheMessageAndShowsOnItsCard() = drive {
        val (s, _) = play("fake-fast")
        val ref = core.importChatAttachment(s.chatId, "老陈的铺子在巷口第三家。".toByteArray(), "设定.txt", "text/plain")
        val said = Collections.synchronizedList(mutableListOf<String>())
        watcher.launch { s.notices.collect { said += it } }
        assertTrue(onMain { s.send("看看这个", listOf(ref)) })
        settle(s)
        assertTrue("no error: $said", said.isEmpty())
        val card = s.cards.value[1]
        assertEquals("看看这个", card.markdown)
        assertEquals(listOf(ref.id), card.attachments.map { it.id })
        assertTrue("the model is sent the file", fake.requests.last().body.toString().contains("巷口第三家"))
    }

    @Test fun anErrorRightAfterOpeningIsSaidButNotAgainOnReopening() = drive {
        val (s, _) = play("fake-500")
        val said = Collections.synchronizedList(mutableListOf<String>())
        watcher.launch { s.notices.collect { said += it } }
        onMain { s.send("在吗？") }
        settle(s)
        assertTrue("said: $said", said.any { "500" in it })
        s.close()
        val again = withContext(Dispatchers.Main) { LiveSession(core, s.chatId).also { it.load() } }
        session = again
        val heard = Collections.synchronizedList(mutableListOf<String>())
        watcher.launch { again.notices.collect { heard += it } }
        delay(600)
        assertTrue("the old error is history: $heard", heard.isEmpty())
    }

    companion object {
        const val PRESET = "fake-llm"
        const val HERO = "hero"
    }
}
