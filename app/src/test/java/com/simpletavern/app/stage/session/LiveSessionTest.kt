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

    companion object {
        const val PRESET = "fake-llm"
        const val HERO = "hero"
    }
}
