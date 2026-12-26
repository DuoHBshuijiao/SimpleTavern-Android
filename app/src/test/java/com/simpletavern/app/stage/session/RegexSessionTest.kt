package com.simpletavern.app.stage.session

import android.app.Application
import android.os.Looper
import android.os.ResultReceiver
import com.simpletavern.app.CoreDatabaseTest
import com.simpletavern.app.stage.pages.SessionSearch
import com.simpletavern.core.api.ForegroundTaskHost
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import com.simpletavern.testing.fakes.FakeLlmServer
import java.time.Duration
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class RegexSessionTest : CoreDatabaseTest() {
    private lateinit var core: SimpleTavernCore
    private val at = "2026-12-20T00:00:00Z"
    private val speaker = setOf(ChatRole.assistant)
    private val visible = ContentRegexRule("visual", pattern = "红", action = "replace", replacement = "蓝",
        visualOnly = true, roles = speaker, applyToReasoning = true, scanDepthOverride = 1)

    @Before fun open() {
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        runBlocking(Dispatchers.IO) {
            core.onProcessStart()
            for (id in listOf("a", "b")) core.saveCharacter(CharacterCard(id, "成员$id", firstMessage = "红色$id", createdAt = at, updatedAt = at))
        }
    }

    private fun drive(block: suspend CoroutineScope.() -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        val job = CoroutineScope(Dispatchers.Default).async { withTimeout(30_000) { block() } }
        while (!job.isCompleted) {
            shadowOf(app).nextStartedService?.let { intent ->
                if (intent.action == ForegroundTaskHost.ACTION_ENSURE_HOST) {
                    core.taskHost.promoted("regex-test")
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<ResultReceiver>(ForegroundTaskHost.EXTRA_READY_RECEIVER)
                        ?.send(ForegroundTaskHost.RESULT_READY, null)
                }
            }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5))
            Thread.sleep(2)
        }
        runBlocking { job.await() }
    }

    private suspend fun rules(chat: ChatSession, vararg rules: ContentRegexRule) {
        core.saveSessionContentRegexRules(chat.id, rules.toList(), core.sessionContentRegexRules(chat.id))
    }

    private suspend fun session(chat: ChatSession, block: suspend (LiveSession) -> Unit) {
        val session = LiveSession(core, chat.id)
        try {
            withContext(Dispatchers.Main) { session.load() }
            block(session)
        } finally { withContext(NonCancellable) { session.closeAndJoin() } }
    }

    @Test fun allVersionsGroupSpeakersAndSearchReceiveProjectedTextButEditingKeepsSource() = drive {
        val chat = core.createChat("a", "群聊", isGroup = true, memberIds = listOf("a", "b"),
            firstMessageCharacterId = "b", useOpeningMessage = true)
        val opening = core.pageMessages(chat.id, 1, 0).single()
        core.addCandidate(opening.id, MessageCandidate("next", ChatRole.assistant, "红花", reasoningContent = "红叶",
            characterId = "a", createdAt = at))
        core.appendMessage(chat.id, MessageCandidate("question", ChatRole.user, "红字", createdAt = at))
        rules(chat, visible)
        session(chat) { s ->
            val cards = s.cards.value
            val selected = cards.first()
            assertEquals("红字", cards.last().markdown)
            assertEquals(listOf("蓝色b", "蓝花"), selected.texts)
            assertEquals(listOf("红色b", "红花"), selected.rawTexts)
            assertSame(cards.last().texts, cards.last().rawTexts)
            assertEquals("红花", selected.rawMarkdown)
            assertEquals("蓝叶", selected.reasonings[1])
            assertEquals("红叶", selected.rawReasoning)
            assertEquals("a", selected.characterId)
            assertTrue(SessionSearch.matches(cards, "红花").isEmpty())
            val sourceHit = SessionSearch.search(cards, "红色b", original = true).single()
            assertTrue(sourceHit.original)
            assertEquals(0, sourceHit.version)
            assertEquals(opening.selected!!.id, sourceHit.candidateId)
            assertEquals("红色b", cards[sourceHit.card].rawTexts[sourceHit.version])
            val hit = SessionSearch.matches(cards, "蓝色b").single()
            assertEquals(0, hit.version)
            assertEquals(opening.selected!!.id, hit.candidateId)
            assertTrue(withContext(Dispatchers.Main) { s.swipe(hit.card, hit.version) })
            val old = s.cards.first { it.first().version == 0 }.first()
            assertEquals("红色b", old.rawMarkdown)
            assertEquals("b", old.characterId)
            withContext(Dispatchers.Main) { s.edit(0, old.rawMarkdown + "红") }
            assertEquals("蓝色b蓝", s.cards.value.first().markdown)
            assertEquals("红色b红", core.getMessageNode(opening.id).selected!!.content)
            rules(chat)
            withContext(Dispatchers.Main) { s.refreshRegex() }
            assertEquals(listOf("红色b红", "红花"), s.cards.value.first().texts)
            assertSame(s.cards.value.first().texts, s.cards.value.first().rawTexts)
            assertEquals("红叶", s.cards.value.first().reasonings[1])
        }
    }

    @Test fun detachedHistoryUsesTheSameDisplayRulesAndRefreshDoesNotCloseOlderPages() = drive {
        val chat = core.createChat("a", useOpeningMessage = false)
        repeat(LiveSession.PAGE + 2) { i ->
            core.appendMessage(chat.id, MessageCandidate("v$i", ChatRole.assistant, "红$i", createdAt = at))
        }
        rules(chat, visible)
        session(chat) { s ->
            assertTrue(s.hasOlder.value)
            withContext(Dispatchers.Main) { s.loadHistory() }
            assertEquals("蓝0", s.cards.value.first().markdown)
            assertEquals(LiveSession.PAGE + 2, SessionSearch.matches(s.cards.value, "蓝").size)
            rules(chat, visible.copy(replacement = "绿"))
            withContext(Dispatchers.Main) { s.refreshRegex() }
            assertFalse(s.hasOlder.value)
            assertEquals("绿0", s.cards.value.first().markdown)
            assertEquals(LiveSession.PAGE + 2, SessionSearch.matches(s.cards.value, "绿").size)
            assertEquals("红0", s.cards.value.first().rawMarkdown)
        }
    }

    @Test fun importedKotlinHistoryAppliesOnlyVisualRulesUntilEditedAndEmptyProjectionKeepsTheCard() = drive {
        val chat = core.createChat("a", useOpeningMessage = false)
        core.appendMessage(chat.id, MessageCandidate("imported", ChatRole.assistant, "红", createdAt = at,
            extraJson = """{"rikkaRegexProcessed":true,"content":"红"}"""))
        val persisted = visible.copy(id = "base", pattern = "红", replacement = "红红", engine = "kotlin", visualOnly = false)
        rules(chat, persisted, visible.copy(engine = "kotlin", order = 1))
        session(chat) { s ->
            assertEquals("蓝", s.cards.value.single().markdown)
            withContext(Dispatchers.Main) { s.edit(0, "红色") }
            assertEquals("蓝蓝色", s.cards.value.single().markdown)
            rules(chat, visible.copy(pattern = "红色", replacement = ""))
            withContext(Dispatchers.Main) { s.refreshRegex() }
            val card = s.cards.value.single()
            assertEquals("", card.markdown)
            assertEquals("红色", card.rawMarkdown)
            assertEquals("红色", core.getMessageNode(card.nodeId!!).selected!!.content)
        }
    }

    @Test fun pendingViewCannotReplaceTheOriginalDraftAndDoesNotFlashUnprocessedText() = drive {
        val chat = core.createChat("a", useOpeningMessage = false)
        rules(chat, visible.copy(roles = setOf(ChatRole.user)))
        session(chat) { s ->
            val gate = CompletableDeferred<Unit>()
            val returned = CompletableDeferred<Unit>()
            try {
                withContext(Dispatchers.Main) {
                    assertTrue(s.sendDraft("红字", emptyList(), null, { gate.await(); error("cancel preparation") }) {
                        returned.complete(Unit)
                    })
                    assertNotEquals("红字", s.cards.value.first().markdown)
                }
                val pending = s.cards.first { it.firstOrNull()?.markdown == "蓝字" }.first()
                assertEquals("红字", pending.rawMarkdown)
                assertEquals(listOf("红字"), pending.rawTexts)
                gate.complete(Unit)
                returned.await()
                s.cards.first { it.isEmpty() }
                assertEquals(0, core.messageCount(chat.id).toInt())
            } finally { gate.complete(Unit) }
        }
    }

    @Test fun streamingAndToolContinuationKeepDisplayRequestAndStoredTextSeparate() = drive {
        val fake = FakeLlmServer(port = 0, charsPerSecond = 850.0)
        fake.start()
        try {
            val config = JSONObject().put("protocol", "openai_compatible_chat").put("baseUrl", fake.baseUrl)
                .put("model", "fake-tool").put("replayReasoningContent", true)
            core.savePreset(ModelPreset("local", "本地夹具", config.toString(), at, at))
            core.setProviderCredential("local", FakeLlmServer.KEY)
            core.saveCharacterSettings("a", CharacterSettings(localTools = listOf("time_info")))
            val chat = core.createChat("a", useOpeningMessage = false)
            core.saveChat(chat.copy(overrides = chat.overrides.copy(presetId = "local")))
            val request = visible.copy(id = "request", order = 0, pattern = "用户这句话", replacement = "请求思考",
                visualOnly = false, scanAllHistory = true, skipOpeningMessage = false)
            val user = request.copy(id = "input", pattern = "查", replacement = "查查", roles = setOf(ChatRole.user))
            rules(chat, request, user,
                visible.copy(id = "answer", order = 1, pattern = "包子", replacement = "点心"),
                visible.copy(id = "thinking", order = 2, pattern = "请求思考", replacement = "显示思考"),
                visible.copy(id = "question", order = 3, pattern = "查查", replacement = "提问", roles = setOf(ChatRole.user)))
            session(chat) { s ->
                val samples = mutableListOf<StageCard>()
                val collector = launch(Dispatchers.Main) {
                    s.cards.collect { list -> list.lastOrNull()?.takeIf { it.live }?.let { samples += it } }
                }
                try {
                    assertTrue(withContext(Dispatchers.Main) { s.send("查 get_time_info") })
                    s.cards.first { cards -> cards.lastOrNull()?.let { !it.live && "点心" in it.markdown } == true }
                } finally { collector.cancelAndJoin() }
                assertTrue(samples.any { "显示思考" in it.reasonings.lastOrNull().orEmpty() })
                assertTrue(samples.none { "用户这句话" in it.reasonings.lastOrNull().orEmpty() || "包子" in it.markdown })
                assertTrue(samples.all { it.rawTexts[it.version] == it.rawMarkdown })
                val cards = s.cards.value
                assertEquals("提问 get_time_info", cards.first().markdown)
                assertEquals("查 get_time_info", cards.first().rawMarkdown)
                val answer = cards.last()
                assertTrue("包子" in answer.rawMarkdown && "点心" in answer.markdown)
                assertTrue("显示思考" in answer.reasonings.last())
                assertTrue("用户这句话" in answer.rawReasoning)
                assertTrue("显示思考" in answer.process.filterIsInstance<ProcessBlock.Thought>().single().text)
                assertEquals("get_time_info", answer.process.filterIsInstance<ProcessBlock.ToolUse>().single().name)
                assertEquals(2, fake.requests.size)
                val sent = fake.requests.last().messages
                val messages = (0 until sent.length()).map { sent.getJSONObject(it) }
                val question = messages.single { it.optString("role") == "user" }
                assertTrue("查查 get_time_info" in question.toString())
                assertFalse("查查查" in question.toString() || "提问" in question.toString())
                val toolHead = messages.single { it.has("tool_calls") }
                val thought = toolHead.getString("reasoning_content")
                assertTrue("请求思考" in thought)
                assertFalse("显示思考" in thought || "用户这句话" in thought)
                val saved = core.pageMessages(chat.id, 10, 0).mapNotNull { it.selected }
                assertEquals("查 get_time_info", saved.first().content)
                assertTrue("用户这句话" in saved.single { it.toolCallsJson != null }.reasoningContent.orEmpty())
                assertTrue("包子" in saved.last().content)
            }
        } finally { fake.stop() }
    }

    @Test fun aForkCopiesRawCandidatesAndCanRestoreItsRulesWithoutChangingTheSource() = drive {
        val chat = core.createChat("a", useOpeningMessage = false)
        val row = core.appendMessage(chat.id, MessageCandidate("candidate-one", ChatRole.assistant, "红一", createdAt = at))
        core.addCandidate(row.id, MessageCandidate("candidate-two", ChatRole.assistant, "红二", createdAt = at))
        rules(chat, visible)
        session(chat) { original ->
            val forkId = withContext(Dispatchers.Main) { original.fork(0) }
            val fork = core.getChat(forkId)
            val before = core.sessionContentRegexRules(fork.id)
            session(fork) { copy ->
                val inherited = copy.cards.value.single()
                assertEquals(listOf("蓝一", "蓝二"), inherited.texts)
                assertNotEquals(original.cards.value.single().candidateIds, inherited.candidateIds)
                rules(fork, visible.copy(replacement = "绿"))
                withContext(Dispatchers.Main) { copy.refreshRegex(); original.refreshRegex() }
                assertEquals("绿二", copy.cards.value.single().markdown)
                assertEquals("蓝二", original.cards.value.single().markdown)
                rules(fork, *before.toTypedArray())
                withContext(Dispatchers.Main) { copy.refreshRegex() }
                assertEquals("蓝二", copy.cards.value.single().markdown)
                for (id in listOf(chat.id, fork.id)) {
                    assertEquals(listOf("红一", "红二"), core.pageMessages(id, 2, 0).single().candidates.map { it.content })
                }
            }
        }
    }

    @Test fun liveRerollPreservesAllSourceVersionsAndSharesUnchangedLists() {
        val reply = StageCard("key", "id", 1, Suit.CHARACTER, "", 2, 1, live = true, thinking = true,
            texts = listOf("蓝一", ""), rawTexts = listOf("红一", ""))
        val reroll = StreamingCards(emptyList(), reply).withDelta("蓝二", "蓝叶", "红二", "红叶").single()
        assertEquals(listOf("蓝一", "蓝二"), reroll.texts)
        assertEquals(listOf("红一", "红二"), reroll.rawTexts)
        assertEquals("红二", reroll.rawMarkdown)
        assertEquals("红叶", reroll.rawReasoning)
        val plain = StageCard("key", "id", 1, Suit.CHARACTER, "", 2, 1, live = true, thinking = true,
            texts = listOf("红一", ""))
        val normal = StreamingCards(emptyList(), plain).withDelta("红二", "").single()
        assertSame(normal.texts, normal.rawTexts)
    }

    @Test fun tailReuseProjectsOnlyChangedCandidateSourcesAcrossSelectionAndAccountingUpdates() = runBlocking {
        var runs = 0
        val rules = object : ContentRegexProjector {
            override val active = true
            override val maxDepth = 1
            override val signature = "fixture-only"
            override fun eligible(candidate: MessageCandidate) = false
            override suspend fun project(candidate: MessageCandidate, opening: Boolean, distance: Int): MessageContentProjection =
                error("display must not scan the request")
            override suspend fun display(candidate: MessageCandidate): MessageContentProjection {
                runs++
                return MessageContentProjection(candidate.id, candidate.content, "读" + candidate.content)
            }
        }
        val first = MessageCandidate("a", ChatRole.assistant, "一", createdAt = at)
        val second = first.copy(id = "b", content = "二")
        val row = MessageNode("n", "chat", 0, listOf(first, second))
        val original = CardProjection.build(rules, listOf(row))
        assertEquals(2, runs)
        val updated = row.copy(candidates = listOf(first.copy(usageJson = "{}"), second), selectedIndex = 1)
        val switched = CardProjection.build(rules, listOf(updated), original)
        assertEquals(2, runs)
        assertEquals("读二", switched.text(second))
        val edited = second.copy(content = "三")
        val changed = CardProjection.build(rules, listOf(row.copy(candidates = listOf(first, edited))), switched)
        assertEquals(3, runs)
        assertEquals("读三", changed.text(edited))
        val imported = edited.copy(extraJson = """{"rikkaRegexProcessed":true}""")
        CardProjection.build(rules, listOf(row.copy(candidates = listOf(first, imported))), changed)
        assertEquals(4, runs)
        assertEquals("三", CardProjection.build(null, listOf(row), changed).text(edited))
    }
}
