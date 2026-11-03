package com.simpletavern.core.api

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.os.ResultReceiver
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import com.simpletavern.testing.fakes.FakeLlmServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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

/**
 * The whole backend behind the facade, driven by the in-app fake model (M0): send, stream, stop, regenerate,
 * switch versions, edit, delete, fork, truncate, retry, errors. The model is reached the way the app reaches
 * it: a preset with a stored key, chosen on the session.
 *
 * Robolectric runs no services, so [drive] plays CoreForegroundService's part (acknowledging the foreground
 * promotion every task waits for) and keeps the main looper turning while the scenario runs off it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class FakeModelConversationTest {
    private lateinit var core: SimpleTavernCore
    private val fake = FakeLlmServer(port = 0, charsPerSecond = 40_000.0)
    private val at = "2026-11-02T00:00:00Z"

    @Before fun open() {
        FakeAndroidKeyStore.install()
        // Each test gets a fresh Robolectric app; the process-wide singletons would still hold the last one's.
        resetSingleton(SimpleTavernCore::class.java)
        resetSingleton(AppDatabase::class.java)
        fake.start()
        val app = RuntimeEnvironment.getApplication()
        // Robolectric leaves it null; the sandbox runtime only needs a path (no sandbox is used here).
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        drive {
            core.onProcessStart()
            val config = JSONObject().put("protocol", "openai_compatible_chat").put("baseUrl", fake.baseUrl)
                .put("model", "fake-think").put("models", JSONArray(FakeLlmServer.Mode.entries.map { it.model }))
            core.savePreset(ModelPreset(PRESET, "假模型", config.toString(), at, at))
            core.setProviderCredential(PRESET, FakeLlmServer.KEY)
            core.saveCharacter(CharacterCard(HERO, "掌柜", firstMessage = OPENING, createdAt = at, updatedAt = at))
        }
    }

    @After fun close() {
        fake.stop()
    }

    private fun resetSingleton(type: Class<*>) {
        type.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
    }

    /** Runs [block] off the main thread while this thread serves foreground-host requests and turns the looper. */
    private fun drive(timeoutMs: Long = 30_000, block: suspend CoroutineScope.() -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        val job = CoroutineScope(Dispatchers.Default).async { withTimeout(timeoutMs) { block() } }
        while (!job.isCompleted) {
            shadowOf(app).nextStartedService?.let(::serve)
            shadowOf(Looper.getMainLooper()).idle()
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

    private suspend fun newChat(model: String = "fake-think"): ChatSession {
        val chat = core.createChat(HERO)
        useModel(chat.id, model)
        return core.getChat(chat.id)
    }

    private suspend fun useModel(chatId: String, model: String) {
        val params = JSONObject().put("model", model).toString()
        core.saveChat(core.getChat(chatId).let { it.copy(overrides = it.overrides.copy(presetId = PRESET, paramsJson = params)) })
    }

    private suspend fun messages(chatId: String): List<MessageNode> = core.pageMessages(chatId, 100, 0)
    private suspend fun texts(chatId: String) = messages(chatId).map { it.selected?.content.orEmpty() }
    /** What the stage shows: a failed or stopped reply is kept as an empty node, which it skips. */
    private suspend fun shown(chatId: String) = texts(chatId).filter { it.isNotBlank() }

    private suspend fun awaitTask(id: String): TaskSnapshot {
        while (true) {
            val t = core.getTask(id)
            if (t.status != TaskStatus.QUEUED && t.status != TaskStatus.RUNNING) return t
            delay(10)
        }
    }

    private suspend fun send(chatId: String, text: String?): TaskSnapshot {
        val done = awaitTask(core.startGeneration(chatId, text).id)
        assertEquals(done.errorMessage, TaskStatus.SUCCEEDED, done.status)
        return done
    }

    @Test fun sendStreamsThinkingThenSavesTheReply() = drive {
        val chat = newChat()
        assertEquals("the opening message is the first card", listOf(OPENING), texts(chat.id))
        val events = async { core.observeGeneration(chat.id).filterIsInstance<StreamEvent.Done>().first() }
        send(chat.id, "这么晚还开着？")
        assertTrue("the stream ends with a successful Done", events.await().ok)
        val nodes = messages(chat.id)
        assertEquals(3, nodes.size)
        assertEquals(ChatRole.user, nodes[1].selected?.role)
        assertEquals("这么晚还开着？", nodes[1].selected?.content)
        val reply = nodes[2].selected!!
        assertEquals(ChatRole.assistant, reply.role)
        assertTrue(reply.content, reply.content.startsWith("（第 1 次回复）"))
        assertTrue(reply.content.endsWith("收音机的声音调小了一点。*"))
        assertEquals(FakeLlmServer.REASONING, reply.reasoningContent)
        val request = fake.requests.single()
        assertEquals("fake-think", request.model)
        assertTrue("streamed", request.stream)
        val last = request.messages.getJSONObject(request.messages.length() - 1)
        assertEquals("user", last.getString("role"))
        assertEquals("这么晚还开着？", last.getString("content"))
    }

    @Test fun fastModelRepliesWithoutThinking() = drive {
        val chat = newChat("fake-fast")
        send(chat.id, "来两个包子")
        val reply = messages(chat.id).last().selected!!
        assertTrue(reply.content.startsWith("（第 1 次回复）"))
        assertTrue("no reasoning: ${reply.reasoningContent}", reply.reasoningContent.isNullOrEmpty())
    }

    @Test fun regenerateAddsAVersionToTheSameCardAndSwitchingBackWorks() = drive {
        val chat = newChat()
        send(chat.id, "这么晚还开着？")
        val target = messages(chat.id).last()
        val done = awaitTask(core.startRegeneration(chat.id, target.id).id)
        assertEquals(done.errorMessage, TaskStatus.SUCCEEDED, done.status)
        val nodes = messages(chat.id)
        assertEquals("no extra card after regenerating", 3, nodes.size)
        val node = nodes.last()
        assertEquals(target.id, node.id)
        assertEquals(2, node.candidates.size)
        assertEquals("the new version is selected", 1, node.selectedIndex)
        assertTrue(node.selected!!.content.startsWith("（第 2 次回复）"))
        core.selectCandidate(node.id, 0)
        assertTrue(core.getMessageNode(node.id).selected!!.content.startsWith("（第 1 次回复）"))
        val regenRequest = fake.requests.last()
        assertEquals("regeneration resends the same history, without the old reply", "这么晚还开着？",
            regenRequest.messages.getJSONObject(regenRequest.messages.length() - 1).getString("content"))
    }

    @Test fun retryAsksForAReplyWithoutANewPlayerMessage() = drive {
        val chat = newChat("fake-500")
        val failed = awaitTask(core.startGeneration(chat.id, "在吗？").id)
        assertEquals(TaskStatus.FAILED, failed.status)
        assertEquals("the player's message stays, no reply card", listOf(OPENING, "在吗？"), shown(chat.id))
        useModel(chat.id, "fake-think")
        send(chat.id, null)
        val t = shown(chat.id)
        assertEquals(3, t.size)
        assertEquals("在吗？", t[1])
        assertTrue(t[2].startsWith("（第 1 次回复）"))
        val history = fake.requests.last().messages
        val last = history.getJSONObject(history.length() - 1)
        assertEquals("the failed reply's empty node is not sent", "在吗？", last.getString("content"))
        assertTrue((0 until history.length()).none { history.getJSONObject(it).optString("content").isBlank() })
    }

    @Test fun httpErrorsFailTheTaskWithAReadableMessage() = drive {
        for ((model, words) in listOf("fake-500" to "fake upstream failure", "fake-401" to "Incorrect API key", "fake-429" to "Rate limit")) {
            val chat = newChat(model)
            val done = awaitTask(core.startGeneration(chat.id, "你好").id)
            assertEquals(model, TaskStatus.FAILED, done.status)
            assertTrue("$model: ${done.errorMessage}", done.errorMessage.orEmpty().contains(words) || done.errorMessage.orEmpty().contains(model.removePrefix("fake-")))
            assertEquals("$model leaves no reply card", listOf(OPENING, "你好"), shown(chat.id))
            val kept = messages(chat.id).last().selected!!
            assertEquals("the failed reply is kept as an empty assistant node", ChatRole.assistant, kept.role)
        }
    }

    @Test fun aStreamCutOffHalfwayFailsAndKeepsNoBrokenReply() = drive {
        val chat = newChat("fake-cut")
        val done = awaitTask(core.startGeneration(chat.id, "讲个故事").id)
        assertNotEquals("a reset connection is not a success", TaskStatus.SUCCEEDED, done.status)
        val last = messages(chat.id).last().selected!!
        // Either no reply card, or one that keeps what arrived; never the whole reply.
        if (last.role == ChatRole.assistant) assertTrue(last.content.length < FakeLlmServer.REPLY.length)
    }

    @Test fun aRerollCutOffHalfwayKeepsWhatArrivedAsANewVersion() = drive {
        val chat = newChat("fake-fast")
        send(chat.id, "讲个故事")
        val target = messages(chat.id).last()
        useModel(chat.id, "fake-cut")
        val done = awaitTask(core.startRegeneration(chat.id, target.id).id)
        assertEquals(TaskStatus.FAILED, done.status)
        val nodes = messages(chat.id)
        assertEquals("no extra card after a cut-off reroll", 3, nodes.size)
        val node = nodes.last()
        assertEquals(target.id, node.id)
        assertEquals(2, node.candidates.size)
        assertEquals(1, node.selectedIndex)
        assertTrue(node.selected!!.content.startsWith("（第 2 次回复）"))
        assertTrue(node.selected!!.content.length < FakeLlmServer.REPLY.length)
    }

    @Test fun aRerollThatFailsBeforeAWordAddsNoVersion() = drive {
        val chat = newChat("fake-fast")
        send(chat.id, "讲个故事")
        val target = messages(chat.id).last()
        useModel(chat.id, "fake-500")
        assertEquals(TaskStatus.FAILED, awaitTask(core.startRegeneration(chat.id, target.id).id).status)
        val node = core.getMessageNode(target.id)
        assertEquals(1, node.candidates.size)
        assertEquals(listOf(OPENING, "讲个故事") + node.selected!!.content, shown(chat.id))
    }

    @Test fun stopEndsAHangingRequest() = drive {
        val chat = newChat("fake-hang")
        val task = core.startGeneration(chat.id, "在吗？")
        while (fake.requests.isEmpty()) delay(10)
        delay(100)
        core.stopTask(task.id)
        val done = awaitTask(task.id)
        assertEquals(done.errorMessage, TaskStatus.STOPPED, done.status)
        // A later message still goes through.
        assertEquals("stopped before a word: no reply card", listOf(OPENING, "在吗？"), shown(chat.id))
        useModel(chat.id, "fake-fast")
        send(chat.id, "那我先走了")
        val last = shown(chat.id).last()
        assertTrue(last, last.startsWith("（第 1 次回复）"))
    }

    @Test fun editAndDeleteMessages() = drive {
        val chat = newChat("fake-fast")
        send(chat.id, "第一句")
        send(chat.id, "第二句")
        val nodes = messages(chat.id)
        assertEquals(5, nodes.size)
        core.editSelected(nodes[1].id, "改过的第一句")
        assertEquals("改过的第一句", core.getMessageNode(nodes[1].id).selected?.content)
        core.deleteMessageNode(nodes[4].id)
        assertEquals(listOf(OPENING, "改过的第一句"), texts(chat.id).take(2))
        assertEquals(4, messages(chat.id).size)
        // The edited text is what the model sees next.
        send(chat.id, null)
        val history = fake.requests.last().messages
        assertTrue((0 until history.length()).any { history.getJSONObject(it).optString("content") == "改过的第一句" })
    }

    @Test fun truncateAfterAMessageDropsEverythingAfterIt() = drive {
        val chat = newChat("fake-fast")
        send(chat.id, "第一句")
        send(chat.id, "第二句")
        val nodes = messages(chat.id)
        core.truncateMessagesAfter(nodes[2].id)
        assertEquals(nodes.take(3).map { it.id }, messages(chat.id).map { it.id })
    }

    @Test fun forkCopiesTheSessionUpToTheChosenMessage() = drive {
        val chat = newChat("fake-fast")
        send(chat.id, "第一句")
        send(chat.id, "第二句")
        val nodes = messages(chat.id)
        val fork = core.forkChat(chat.id, nodes[2].selected!!.id)
        assertNotEquals(chat.id, fork.id)
        assertEquals(texts(chat.id).take(3), texts(fork.id))
        assertEquals("the source is untouched", 5, messages(chat.id).size)
        useModel(fork.id, "fake-fast")
        send(fork.id, "分叉后的一句")
        assertEquals(5, messages(fork.id).size)
        assertEquals(5, messages(chat.id).size)
    }

    companion object {
        const val PRESET = "fake-llm"
        const val HERO = "hero"
        const val OPENING = "（开场白）店里还亮着灯。"
    }
}
