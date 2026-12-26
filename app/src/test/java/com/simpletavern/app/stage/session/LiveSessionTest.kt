package com.simpletavern.app.stage.session

import android.app.Application
import com.simpletavern.app.CoreDatabaseTest
import android.content.Intent
import android.os.Looper
import android.os.ResultReceiver
import com.simpletavern.core.api.ForegroundTaskHost
import com.simpletavern.core.api.SearchSettingsEdit
import com.simpletavern.core.api.confirmedWebSearch
import com.simpletavern.core.model.WebSearchOptions
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.model.AttachmentRef
import com.simpletavern.core.model.CharacterCard
import com.simpletavern.core.model.ChatRole
import com.simpletavern.core.model.MessageCandidate
import com.simpletavern.core.model.MessageNode
import com.simpletavern.core.model.ModelPreset
import com.simpletavern.core.model.TaskKind
import com.simpletavern.core.model.TaskStatus
import com.simpletavern.app.stage.session.Suit
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import com.simpletavern.testing.fakes.FakeLlmServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.job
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
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
class LiveSessionTest : CoreDatabaseTest() {
    private lateinit var core: SimpleTavernCore
    private val fake = FakeLlmServer(port = 0, charsPerSecond = 4_000.0)
    private val at = "2026-11-02T00:00:00Z"
    private var session: LiveSession? = null
    private val watcher = CoroutineScope(Dispatchers.Main)

    @Before fun open() {
        FakeAndroidKeyStore.install()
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
        try {
            watcher.cancel()
            drive(10_000) {
                watcher.coroutineContext.job.join()
                session?.closeAndJoin()
            }
        } finally { fake.stop() }
    }

    private suspend fun allowSearch(s: LiveSession) {
        val settings = core.loadSearchSettings()
        core.saveSearchSettings(settings, SearchSettingsEdit("tavily", settings.options,
            mapOf("tavily" to "only-a-fake-search-secret")))
        val preference = WebSearchOptions(enabled = true, source = "independent")
        val preview = core.previewWebSearch(s.chatId, null, preference)
        assertTrue(preview.reason.orEmpty(), preview.available)
        val choice = SearchChoice(s.chatId, preference, confirmedWebSearch(listOf(preview)))
        assertTrue(onMain { s.chooseSearch(choice) })
    }

    @Test fun webSearchTravelsWithSendAndRegenerationUntilRevoked() = drive {
        val (s, _) = play("fake-fast")
        assertTrue(onMain { s.send("先不用搜索") })
        settle(s)
        allowSearch(s)
        assertTrue(onMain { s.send("再查潮汐") })
        settle(s)
        assertTrue(onMain { s.regenerateFrom(s.cards.value.lastIndex) })
        settle(s)
        assertTrue(onMain { s.chooseSearch(null) })
        assertTrue(onMain { s.send("现在不用了") })
        settle(s)
        assertEquals(listOf(false, true, true, false),
            fake.requests.map { it.body.optJSONArray("tools")?.toString()?.contains("web_search") == true })
        assertTrue(fake.requests.none { it.body.toString().contains("only-a-fake-search-secret") })
    }

    @Test fun webSearchReconfigurationCannotSendOrTruncateAnOldBranch() = drive {
        val (s, _) = play("fake-fast")
        allowSearch(s)
        assertTrue(onMain { s.send("查港口") })
        settle(s)
        val user = s.cards.value.indexOfLast { it.suit == Suit.USER }
        val before = s.cards.value.map { it.markdown }
        val snapshot = core.loadSearchSettings()
        core.saveSearchSettings(snapshot, SearchSettingsEdit("brave", snapshot.options,
            mapOf("brave" to "another-fake-service-secret")))
        assertTrue(onMain { s.regenerateFrom(user) })
        settle(s)
        assertEquals(before, s.cards.value.map { it.markdown })
        assertTrue(runCatching { withContext(Dispatchers.Main) { s.editAndSend(user, "另一个查询") } }.isFailure)
        assertTrue(onMain { s.send("不能发送到新的服务") })
        settle(s)
        assertEquals(1, fake.requests.size)
        assertEquals(before, s.cards.value.map { it.markdown })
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

    /** Synthetic rows in this test's disposable Room database. Skip 10,000 per-message transactions. */
    private fun seed(chatId: String, count: Int) {
        val db = AppDatabase.get(RuntimeEnvironment.getApplication()).openHelper.writableDatabase
        db.execSQL("""
            WITH RECURSIVE seq(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM seq WHERE i < ?)
            INSERT INTO message_nodes(id, chatId, orderIndex, selectedIndex)
            SELECT 'n'||i, ?, i+10, 0 FROM seq
        """.trimIndent(), arrayOf(count, chatId))
        db.execSQL("""
            INSERT INTO message_candidates(id, nodeId, chatId, candidateIndex, role, content, imagesJson, attachmentsJson, createdAt)
            SELECT 'c'||(orderIndex-10), id, chatId, 0, 'assistant', '记录'||(orderIndex-10), '[]', '[]', ?
            FROM message_nodes WHERE chatId = ? AND orderIndex > 10
        """.trimIndent(), arrayOf(at, chatId))
    }

    private suspend fun openSession(chatId: String): LiveSession = withContext(Dispatchers.Main) {
        LiveSession(core, chatId).also { session = it; it.load() }
    }

    @Test fun tenThousandMessagesOpenAtTheTailThenPrependAndSearchWithoutRenumbering() = drive(60_000) {
        val chat = core.createChat(HERO)
        seed(chat.id, 9_999)
        val s = openSession(chat.id)
        val initial = s.cards.value
        assertEquals(LiveSession.PAGE, initial.size)
        assertEquals(10_001 - LiveSession.PAGE, initial.first().number)
        assertEquals("记录9999", initial.last().markdown)
        assertTrue(s.hasOlder.value)
        withContext(Dispatchers.Main) { s.loadOlder() }
        val partial = s.cards.value
        assertEquals(LiveSession.PAGE * 2, partial.size)
        assertEquals(initial.map { it.key }, partial.takeLast(initial.size).map { it.key })
        assertEquals(10_000, partial.last().number)
        assertTrue(s.hasOlder.value)
        withContext(Dispatchers.Main) { s.loadHistory() }
        val full = s.cards.value
        assertEquals(10_000, full.size)
        assertEquals(10_000, full.map { it.key }.toSet().size)
        assertTrue(full.indices.all { full[it].number == it + 1 })
        assertSame(partial.first(), full[partial.first().number - 1])
        assertEquals("c1", full[1].candidateIds.single())
        assertFalse(s.hasOlder.value)
        assertFalse(s.loadingOlder.value)
        withContext(Dispatchers.Main) { s.loadOlder(); s.loadHistory() }
        assertSame(full, s.cards.value)
    }

    @Test fun toolRoundsCrossingAPageBoundaryKeepTheirReplyAnchorAndAbsoluteNumber() = drive {
        val chat = core.createChat(HERO)
        seed(chat.id, 170)
        val db = AppDatabase.get(RuntimeEnvironment.getApplication()).openHelper.writableDatabase
        val call = """[{"id":"lookup","function":{"name":"search","arguments":"{}"}}]"""
        db.execSQL("UPDATE message_candidates SET content = '' WHERE id IN ('c3','c4','c11')")
        db.execSQL("UPDATE message_candidates SET reasoningContent = '思考' WHERE id = 'c4'")
        db.execSQL("UPDATE message_candidates SET role = 'user' WHERE id = 'c8'")
        db.execSQL("UPDATE message_candidates SET toolCallsJson = ? WHERE id IN ('c6','c9','c12','c89')", arrayOf(call))
        db.execSQL("UPDATE message_candidates SET role = 'tool', toolCallId = 'lookup' WHERE id IN ('c5','c7','c10','c13','c90')")
        core.saveChat(chat.copy(overrides = chat.overrides.copy(contextStartMessageId = "n89")))
        val s = openSession(chat.id)
        val boundary = s.cards.value.first()
        assertEquals("n91", boundary.key)
        assertEquals(listOf("n89", "n90"), boundary.runNodes)
        assertTrue(boundary.contextStart)
        assertEquals("记录90", boundary.process.filterIsInstance<ProcessBlock.ToolUse>().single().result)
        assertEquals(83, boundary.number)
        withContext(Dispatchers.Main) { s.loadHistory() }
        val full = s.cards.value
        assertTrue(full.single { it.key == "n6" }.processOnly)
        // Four different assistant turns reuse the exact same provider ID.
        for ((reply, result) in listOf("n6" to "记录7", "n11" to "记录10", "n14" to "记录13", "n91" to "记录90")) {
            val step = full.single { it.key == reply }.process.filterIsInstance<ProcessBlock.ToolUse>().single()
            assertEquals(result, step.result)
            assertEquals("lookup", step.callId)
        }
        assertTrue(full.single { it.key == "n11" }.process.isNotEmpty())
        assertEquals("n91", full[boundary.number - 1].key)
        assertEquals(listOf("n91"), full.filter { it.contextStart }.map { it.key })
        assertTrue(full.indices.all { full[it].number == it + 1 })
        assertEquals(162, full.size)
    }

    @Test fun aLoadedPrefixSurvivesStreamingAndCanChangeVersionsOrBeEdited() = drive {
        val chat = core.createChat(HERO)
        useModel(chat.id, "fake-fast")
        seed(chat.id, 180)
        core.addCandidate("n1", MessageCandidate("extra", ChatRole.assistant, "新版本", createdAt = at), select = false)
        val s = openSession(chat.id)
        withContext(Dispatchers.Main) { s.loadHistory() }
        val first = s.cards.value.first()
        assertTrue(onMain { s.send("继续") })
        settle(s)
        assertSame(first, s.cards.value.first())
        assertEquals(183, s.cards.value.last().number)
        assertTrue(onMain { s.swipe(1, 1) })
        while (s.cards.value[1].version != 1) delay(10)
        assertEquals("新版本", s.cards.value[1].markdown)
        withContext(Dispatchers.Main) { s.edit(1, "改写旧页") }
        assertEquals("改写旧页", s.cards.value[1].markdown)
        assertFalse(s.hasOlder.value)
        assertEquals(183, s.cards.value.size)
    }

    @Test fun aThousandDeltasNeverReadTheTenThousandCardHistory() {
        val saved = StageCard("saved", "saved", 1, Suit.USER, "你好", 1, 0, live = false, thinking = false)
        var reads = 0
        val history = object : AbstractList<StageCard>() {
            override val size = 10_000
            override fun get(index: Int): StageCard {
                require(index in indices)
                reads++
                return saved
            }
        }
        val reply = StageCard(
            "reply", "reply", history.size + 1, Suit.CHARACTER, "", 2, 1, live = true, thinking = true,
            texts = listOf("旧版本", ""), reasonings = listOf("旧思考", ""), candidateIds = listOf("previous"),
            process = listOf(ProcessBlock.ToolUse("search", "{}", "结果")), runNodes = listOf("call", "result"),
            contextStart = true,
        )
        val initial = StreamingCards(history, reply)
        val state = MutableStateFlow<List<StageCard>>(initial)
        repeat(1_000) { i ->
            val current = state.value as StreamingCards
            state.value = current.withDelta(if (i == 0) "" else "正文$i", "思考")
            assertEquals(i == 0, state.value.last().thinking)
        }
        // Includes the equality check that StateFlow performs on every assignment.
        assertEquals(0, reads)
        val final = state.value
        assertSame(saved, final.first())
        assertSame(saved, final[9_999])
        assertEquals(2, reads)
        assertEquals(10_001, final.size)
        assertSame(reply, initial.last())
        assertEquals("", initial.last().markdown)
        val updated = final.last()
        assertEquals("正文999", updated.markdown)
        assertEquals(listOf("旧版本", "正文999"), updated.texts)
        assertEquals(listOf("旧思考", "思考"), updated.reasonings)
        assertSame(reply.candidateIds, updated.candidateIds)
        assertSame(reply.process, updated.process)
        assertSame(reply.runNodes, updated.runNodes)
        assertTrue(updated.contextStart)
        assertEquals(1, updated.version)
        assertEquals(reply.key, updated.key)
        assertEquals(final.toList(), final)
        assertEquals(final, final.toList())
    }

    @Test fun replyCardHoldsItsPlaceFromSendingToSaved() = drive {
        fake.charsPerSecond = 800.0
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
        assertTrue("successive deltas reuse both earlier cards", seen.zipWithNext().any { (a, b) ->
            a.size == 3 && b.size == 3 && a[2].live && b[2].live && a[2].markdown != b[2].markdown &&
                a[0] === b[0] && a[1] === b[1]
        })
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

    @Test fun switchingVersionsBeforeTheObservedTailUpdatesTheVisibleCard() = drive {
        val chat = core.createChat(HERO)
        val opening = core.pageMessages(chat.id, 1, 0).single()
        core.addCandidate(opening.id, MessageCandidate("alternate", ChatRole.assistant, "第二个开场", createdAt = at), select = false)
        repeat(45) { i ->
            core.appendMessage(chat.id, MessageCandidate("later-$i", ChatRole.assistant, "后文 $i", createdAt = at))
        }
        val s = withContext(Dispatchers.Main) { LiveSession(core, chat.id).also { it.load() } }
        session = s
        assertTrue(onMain { s.swipe(0, 1) })
        while (s.cards.value.first().version != 1) delay(10)
        assertEquals("第二个开场", s.cards.value.first().markdown)
        assertEquals("alternate", core.getMessageNode(opening.id).selected?.id)
        assertEquals(46, s.cards.value.size)
    }

    @Test fun onlyAnAcceptedButUnsentMessageRestoresTheDraft() = drive {
        val (s, _) = play("fake-fast")
        val missing = AttachmentRef("missing", "设定.txt", "text/plain", "missing.txt")
        var restores = 0
        assertFalse(onMain { s.send("   ") { restores++ } })
        assertTrue(onMain {
            val accepted = s.send("看看这个", listOf(missing)) {
                assertSame(Looper.getMainLooper(), Looper.myLooper())
                restores++
            }
            assertEquals("the editor clears after send returns", 0, restores)
            accepted
        })
        settle(s)
        assertEquals(1, restores)
        assertEquals(listOf(Suit.CHARACTER), s.cards.value.map { it.suit })
        assertEquals(1, core.pageMessages(s.chatId, 10, 0).size)
        assertTrue(onMain { s.send("看看这个") { restores++ } })
        settle(s)
        assertEquals(1, restores)
        assertEquals(listOf(Suit.CHARACTER, Suit.USER, Suit.CHARACTER), s.cards.value.map { it.suit })
    }

    @Test fun leavingImmediatelyAfterSendStillRecoversAnUnsentDraft() = drive {
        val (s, _) = play("fake-fast")
        val missing = AttachmentRef("missing", "设定.txt", "text/plain", "missing.txt")
        val recovered = CompletableDeferred<Unit>()
        assertTrue(onMain {
            val accepted = s.send("看看这个", listOf(missing)) { recovered.complete(Unit) }
            s.close()
            accepted
        })
        recovered.await()
        assertEquals(1, core.pageMessages(s.chatId, 10, 0).size)
        assertFalse(onMain { s.send("已关闭") })
    }

    @Test fun stoppingBeforeDispatchWithdrawsOnlyThatMessageAndRestoresOnce() = drive {
        val (s, _) = play("fake-fast")
        var restores = 0
        assertTrue(onMain {
            assertTrue(s.send("不要发出去") { restores++ })
            s.stop()
            s.stop()
            assertEquals(1, restores)
            assertFalse(s.generating.value)
            assertEquals(1, s.cards.value.size)
            s.send("接着说") { restores++ }
        })
        settle(s)
        assertEquals(1, restores)
        assertEquals("接着说", s.cards.value[1].markdown)
        assertEquals(3, s.cards.value.size)
        assertFalse(fake.requests.single().body.toString().contains("不要发出去"))
        val task = core.recentTasks().single { it.chatId == s.chatId && it.kind == TaskKind.CHAT_GENERATION }
        assertEquals(TaskStatus.SUCCEEDED, task.status)
    }

    @Test fun stoppingDuringRegistrationWaitsForThisTasksIdAndChecksWhetherTheUserNodeWasSaved() = drive {
        val (s, _) = play("fake-hang")
        var restores = 0
        // Hold Room's transaction queue. The first main-loop turn schedules registration, the next
        // observes it in progress, before the task row can become visible to observeActiveTasks.
        val held = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        AppDatabase.get(RuntimeEnvironment.getApplication()).transactionExecutor.execute {
            held.complete(Unit)
            release.await(10, TimeUnit.SECONDS)
        }
        try {
            held.await()
            assertTrue(onMain { s.send("正在登记") { restores++ } })
            assertTrue(onMain {
                s.stop()
                s.stop()
                s.generating.value && !s.send("不能抢先开始")
            })
        } finally {
            release.countDown()
        }
        settle(s)
        val task = core.recentTasks().single { it.chatId == s.chatId && it.kind == TaskKind.CHAT_GENERATION }
        assertEquals(TaskStatus.STOPPED, task.status)
        val users = core.pageMessages(s.chatId, 10, 0).count { it.selected?.role == ChatRole.user }
        assertEquals("a stopped send is either saved or restored", 1, users + restores)
        assertEquals(users, s.cards.value.count { it.suit == Suit.USER })
        assertFalse(s.cards.value.any { it.live || it.key == "pending" })
        useModel(s.chatId, "fake-fast")
        assertTrue(onMain { s.send("下一条") })
        settle(s)
        assertEquals("下一条", s.cards.value.dropLast(1).last().markdown)
        assertEquals(Suit.CHARACTER, s.cards.value.last().suit)
    }

    @Test fun stoppingAfterTheUserMessageWasSavedLeavesItRetryableWithoutRestoringADuplicate() = drive {
        val (s, _) = play("fake-hang")
        var restores = 0
        assertTrue(onMain { s.send("留下我说的话") { restores++ } })
        while (fake.requests.isEmpty()) delay(10)
        onMain { s.stop(); s.stop(); true }
        settle(s)
        assertEquals(0, restores)
        assertEquals("留下我说的话", s.cards.value.last().markdown)
        assertNotNull(s.cards.value.last().nodeId)
        useModel(s.chatId, "fake-fast")
        assertTrue(onMain { s.retry() })
        settle(s)
        assertEquals(listOf(Suit.CHARACTER, Suit.USER, Suit.CHARACTER), s.cards.value.map { it.suit })
        assertEquals(0, restores)
    }

    @Test fun aFailedReplyLeavesThePlayersCardLastAndRetryAnswersIt() = drive {
        val (s, _) = play("fake-500")
        var restores = 0
        var delivered = 0
        var unknown = 0
        assertTrue(onMain {
            s.sendDraft("在吗？", emptyList(), null, null, { restores++ },
                onUnknown = { unknown++; null }, onDelivered = { delivered++ })
        })
        settle(s)
        assertEquals("the saved user message is already retryable", 0, restores)
        assertEquals(1, delivered)
        assertEquals(0, unknown)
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
        assertEquals("the retry does not acknowledge the old draft twice", 1, delivered)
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

    private suspend fun imageAttachment(chatId: String): AttachmentRef {
        val png = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
        )
        return core.importChatAttachment(chatId, png, "图片.png", "image/png")
    }

    @Test fun anAssistantImageOrFileWithoutTextIsReadyToReplaceTheLivePlaceholder() = drive {
        val chat = core.createChat(HERO)
        val image = imageAttachment(chat.id)
        val file = core.importChatAttachment(chat.id, "资料".toByteArray(), "资料.txt", "text/plain")
        val empty = MessageCandidate("empty", ChatRole.assistant, "", createdAt = at)
        val picture = empty.copy(id = "picture", images = listOf(image))
        val document = empty.copy(id = "document", attachments = listOf(file))
        val imageNode = core.appendMessage(chat.id, picture)
        val fileNode = core.appendMessage(chat.id, document)
        val nodes = listOf(imageNode, fileNode)
        assertFalse(listOf(imageNode.copy(candidates = listOf(empty))).hasSavedReply(empty.id, null))
        assertTrue(nodes.hasSavedReply(picture.id, null))
        assertTrue(nodes.hasSavedReply(document.id, fileNode.id))
        assertFalse("a reroll must land on its target", nodes.hasSavedReply(picture.id, fileNode.id))
        val s = openSession(chat.id)
        val cards = s.cards.value.drop(1)
        assertEquals(listOf(2, 3), cards.map { it.number })
        assertEquals(listOf(image.id, file.id), cards.map { it.attachments.single().id })
        assertTrue(cards.all { it.suit == Suit.CHARACTER && it.markdown.isEmpty() && !it.live })
    }

    @Test fun anImageWithoutTextKeepsItsCardAndNumberFromPendingToOlderHistory() = drive {
        val (s, _) = play("fake-fast")
        val image = imageAttachment(s.chatId)
        var restores = 0
        assertFalse(onMain { s.sendDraft("  ", emptyList(), null, null) { restores++ } })
        assertTrue(onMain {
            val accepted = s.sendDraft("  ", listOf(image), null, null) { restores++ }
            val pending = s.cards.value.single { it.key == "pending" }
            assertEquals(2, pending.number)
            assertEquals("", pending.markdown)
            assertEquals(image.id, pending.attachments.single().id)
            accepted
        })
        settle(s)
        assertEquals(0, restores)
        val sent = s.cards.value.single { it.suit == Suit.USER }
        assertNotNull(sent.nodeId)
        assertEquals("", sent.markdown)
        assertEquals(image.id, sent.attachments.single().id)
        assertEquals(2, sent.number)
        val previousCount = s.cards.value.size
        s.closeAndJoin()
        seed(s.chatId, 85)
        val again = openSession(s.chatId)
        assertTrue(again.hasOlder.value)
        assertFalse("the completed reply outside this page must not replay as live", again.cards.value.any { it.live })
        assertEquals("n85", again.cards.value.last().key)
        assertEquals(previousCount + 85, again.cards.value.last().number)
        withContext(Dispatchers.Main) { again.loadHistory() }
        assertEquals(sent.key, again.cards.value[1].key)
        assertEquals(image.id, again.cards.value[1].attachments.single().id)
        assertEquals(previousCount + 85, again.cards.value.size)
    }

    @Test fun aDraftPreparationTimeoutRestoresTheEditorAndAllowsAnotherSend() = drive {
        val (s, _) = play("fake-fast")
        var restores = 0
        var delivered = 0
        assertTrue(onMain {
            s.sendDraft("超时", emptyList(), "timeout", { withTimeout(5) { delay(5_000) } },
                onUnsent = { restores++ }, onDelivered = { delivered++ })
        })
        settle(s)
        assertEquals(1, restores)
        assertEquals(0, delivered)
        assertFalse(s.generating.value)
        assertTrue(fake.requests.isEmpty())
        assertTrue(onMain {
            s.sendDraft("重试", emptyList(), null, null, { restores++ }, onDelivered = { delivered++ })
        })
        settle(s)
        assertEquals(1, restores)
        assertEquals(1, delivered)
    }

    @Test fun deliveryUsesTheTokenOnlyWhenTheSecondReadFailsAndPreservesUnknownStatus() = drive {
        val message = MessageCandidate("sent", ChatRole.user, "消息", createdAt = at)
        val saved = MessageNode("node", "chat", 2, listOf(message))
        var lookups = 0
        var status: Boolean? = null
        val pending = LiveSession.Pending("消息", emptyList(), 1L, null, { lookups++; status }, null)
        assertEquals(true, pending.delivery(Result.success(listOf(saved))))
        assertEquals(false, pending.delivery(Result.success(listOf(saved.copy(orderIndex = 1L)))))
        assertEquals(0, lookups)
        for (answer in listOf(true, false, null)) {
            status = answer
            assertEquals(answer, pending.delivery(Result.failure(IllegalStateException("无法读取消息"))))
        }
        assertEquals(3, lookups)
    }

    @Test fun stoppingBeforeDraftPreparationAndFailingToPrepareBothRestoreWithoutStarting() = drive {
        val (s, _) = play("fake-fast")
        var prepares = 0
        var restores = 0
        assertTrue(onMain {
            val accepted = s.sendDraft("撤回", emptyList(), "first", { prepares++ }) { restores++ }
            s.stop()
            accepted
        })
        assertEquals(0, prepares)
        assertEquals(1, restores)
        assertTrue(onMain {
            s.sendDraft("未能保存", emptyList(), "second", { prepares++; error("暂时无法保存草稿") }) { restores++ }
        })
        settle(s)
        assertEquals(1, prepares)
        assertEquals(2, restores)
        assertEquals(1, core.messageCount(s.chatId).toInt())
        assertTrue(fake.requests.isEmpty())
    }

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
        s.closeAndJoin()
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
