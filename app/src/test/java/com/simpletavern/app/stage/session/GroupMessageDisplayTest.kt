package com.simpletavern.app.stage.session

import android.app.Application
import com.simpletavern.app.CoreDatabaseTest
import android.os.Looper
import android.os.ResultReceiver
import com.simpletavern.app.stage.pages.CoreGlobalSearch
import com.simpletavern.app.stage.pages.Lineage
import com.simpletavern.app.stage.pages.SessionSearch
import com.simpletavern.app.ui.messageSignature
import com.simpletavern.core.api.ForegroundTaskHost
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import com.simpletavern.testing.fakes.FakeLlmServer
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class GroupMessageDisplayTest : CoreDatabaseTest() {
    private lateinit var core: SimpleTavernCore
    private var model: FakeLlmServer? = null
    private val at = "2026-11-02T00:00:00Z"
    private fun member(id: String, name: String) = CharacterCard(id, name, firstMessage = "来自$name 的问候",
        avatarRelativePath = "$id.png", createdAt = at, updatedAt = at)
    private val owner = member("a", "林岚")
    private val guest = member("b", "温屿")
    private val other = member("c", "夏弦")

    @Before fun setup() {
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        runBlocking(Dispatchers.IO) {
            core.onProcessStart()
            for (member in listOf(owner, guest, other)) core.saveCharacter(member)
        }
    }

    @After fun finish() {
        // The generation's terminal status precedes the two memory follow-up jobs. Do not let
        // either of those jobs query a Room connection that Robolectric has already disposed.
        try {
            if (::core.isInitialized) runBlocking(Dispatchers.IO) {
                withTimeout(10_000) { core.scope.coroutineContext.job.cancelAndJoin() }
            }
        } finally { model?.stop() }
    }

    private suspend fun group(opening: Boolean = false) = core.createChat(
        owner.id, "夜班", isGroup = true, memberIds = listOf(owner.id, guest.id, other.id),
        firstMessageCharacterId = guest.id.takeIf { opening }, useOpeningMessage = opening,
    )

    private fun drive(block: suspend CoroutineScope.() -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        val job = CoroutineScope(Dispatchers.Default).async { withTimeout(30_000) { block() } }
        while (!job.isCompleted) {
            shadowOf(app).nextStartedService?.let { intent ->
                if (intent.action == ForegroundTaskHost.ACTION_ENSURE_HOST) {
                    core.taskHost.promoted("test-host")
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

    @Test fun removedMemberKeepsOpeningNameAndAvatarAcrossSearchAndCandidateChanges() = drive {
        val chat = group(opening = true)
        val opening = core.pageMessages(chat.id, 1, 0).single()
        assertEquals(guest.name, opening.selected?.senderName)
        assertEquals(guest.avatarRelativePath, opening.selected?.senderAvatar)
        core.addCandidate(opening.id, MessageCandidate("new", ChatRole.assistant, "换一班", characterId = other.id, createdAt = at))
        core.saveChat(chat.copy(memberIds = listOf(owner.id, other.id)))
        val actors = listOf(owner, other).associateBy { it.id }
        val session = LiveSession(core, chat.id)
        try {
            withContext(Dispatchers.Main) { session.load() }
            val card = session.cards.value.single()
            assertEquals(other.id, card.characterId)
            assertEquals(other.name, card.messageSignature(card.version, actors, owner).name)
            val hit = SessionSearch.matches(listOf(card), "问候").single()
            assertEquals(0, hit.version)
            val old = card.messageSignature(hit.version, actors, owner)
            assertEquals("温屿 · 已退出", old.label)
            assertEquals("b.png", old.avatar)
            assertEquals("new", core.getMessageNode(opening.id).selected?.id)
            assertTrue(withContext(Dispatchers.Main) { session.swipe(0, 0) })
            val restored = session.cards.first { it.singleOrNull()?.version == 0 }.single()
            assertEquals(guest.id, restored.characterId)
            assertEquals(old.label, restored.messageSignature(0, actors, owner).label)
            val missing = StageCard("missing", "missing", 2, Suit.CHARACTER, "?", 1, 0, false, false,
                speakers = listOf(CardSpeaker(Suit.CHARACTER, "lost", null, null, true)))
            val fallback = missing.messageSignature(0, actors, owner)
            assertNotEquals(owner.name, fallback.name)
            assertNull(fallback.avatar)
        } finally { session.closeAndJoin() }
    }

    @Test fun globalHitAndBothLineageDirectionsOpenTheGroupWithoutChangingSelection() = runBlocking(Dispatchers.IO) {
        val chat = group()
        val msg = core.appendMessage(chat.id, MessageCandidate("first", ChatRole.assistant, "特定的路灯",
            characterId = guest.id, senderName = "旧署名", createdAt = at))
        val fork = core.forkChat(chat.id, msg.id)
        core.addCandidate(msg.id, MessageCandidate("latest", ChatRole.assistant, "另一个版本", characterId = owner.id, createdAt = at))
        val search = CoreGlobalSearch(core)
        val row = search.fetch("路灯", 0, 10).single { it.chatId == chat.id }
        assertTrue(row.canOpen)
        assertTrue(row.title.contains("旧署名"))
        assertEquals("first", search.resolve(row, "路灯")?.candidateId)
        val source = Lineage.read(core, fork.id)
        assertEquals(chat.id to msg.id, source.destination(core, chat))
        assertEquals(fork.id to null, Lineage.read(core, chat.id, msg.id).destination(core, fork))
        assertEquals("latest", core.getMessageNode(msg.id).selected?.id)
        core.deleteMessageNode(msg.id)
        assertNull(search.resolve(row, "路灯"))
    }

    @Test fun aWholeGroupBranchDoesNotAssignUnknownAuthorsToItsOwner() = runBlocking(Dispatchers.IO) {
        val chat = group()
        core.appendMessage(chat.id, MessageCandidate("unbound", ChatRole.assistant, "导入时未识别成员",
            senderName = "原来的名字", senderAvatar = "historical.png", createdAt = at))
        val copy = core.branchChat(chat.id)
        val original = core.pageMessages(copy.id, 1, 0).single().selected!!
        assertNull(original.characterId)
        assertEquals("原来的名字", original.senderName)
        assertEquals("historical.png", original.senderAvatar)
    }

    @Test fun twoSpeakersInOneGenerationNeverShareTextOrAttribution() = drive {
        val server = FakeLlmServer(port = 0, charsPerSecond = 700.0)
        model = server
        server.start()
        val chat = group()
        val session = LiveSession(core, chat.id)
        try {
            val config = JSONObject().put("protocol", "openai_compatible_chat").put("baseUrl", server.baseUrl)
                .put("model", "fake-think").put("models", JSONArray(FakeLlmServer.Mode.entries.map { it.model }))
            core.savePreset(ModelPreset("fake", "测试模型", config.toString(), at, at))
            core.setProviderCredential("fake", FakeLlmServer.KEY)
            core.saveChat(chat.copy(groupDelayMs = 0, overrides = chat.overrides.copy(presetId = "fake",
                paramsJson = JSONObject().put("model", "fake-think").toString())))
            core.appendMessage(chat.id, MessageCandidate("q", ChatRole.user, "请依次发言。", createdAt = at))
            withContext(Dispatchers.Main) { session.load() }
            val seen = mutableListOf<StageCard>()
            val observer = launch(Dispatchers.Main) {
                session.cards.collect { cards -> cards.lastOrNull()?.takeIf { it.live && it.markdown.isNotEmpty() }?.let(seen::add) }
            }
            val order = listOf(guest.id, other.id)
            val options = GroupGenerationOptions(memberIds = order, respectProbability = false)
            assertTrue(withContext(Dispatchers.Main) { session.startGroupTurn(options, interject = false) })
            val progress = core.observeGroupRounds().first { it[chat.id]?.currentTurnIndex == 0 }.getValue(chat.id)
            core.pauseGroupGeneration(progress.taskId)
            core.observeGroupRounds().first { it[chat.id]?.paused == true }
            val reopened = LiveSession(core, chat.id)
            try {
                withContext(Dispatchers.Main) { reopened.load() }
                reopened.generating.first { it }
                delay(100)
                for (view in listOf(session, reopened)) {
                    assertTrue(view.generating.value)
                    assertEquals(guest.id, view.cards.value.last().characterId)
                    assertFalse(view.cards.value.any { it.live })
                }
            } finally { reopened.closeAndJoin() }
            core.resumeGroupGeneration(progress.taskId)
            session.generating.first { !it }
            delay(150)
            observer.cancelAndJoin()
            val answers = session.cards.value.filter { it.suit == Suit.CHARACTER }
            assertEquals(order, answers.map { it.characterId })
            assertEquals(listOf(guest.name, other.name), answers.map { it.senderName })
            assertEquals(listOf("b.png", "c.png"), answers.map { it.senderAvatar })
            assertEquals(order, seen.map { it.characterId }.distinct())
            for (card in seen) {
                val saved = answers.single { it.characterId == card.characterId }
                assertTrue("stream attributed to ${card.characterId}", saved.markdown.startsWith(card.markdown))
                assertTrue(saved.reasonings.single().startsWith(card.reasonings.single()))
            }
        } finally {
            session.closeAndJoin()
        }
    }
}
