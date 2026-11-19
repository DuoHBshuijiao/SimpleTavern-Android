package com.simpletavern.core.api

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.os.ResultReceiver
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.data.db.AssistantEntity
import com.simpletavern.core.data.db.IdMapEntity
import com.simpletavern.core.data.db.SandboxEntity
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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
            if (t.status.isTerminal) return t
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

    @Test fun reasoningGoesBackOnlyWhenThePresetSaysSo() = drive {
        val chat = newChat("fake-think")
        send(chat.id, "第一句")
        send(chat.id, "第二句")
        fun replayed() = fake.requests.last().messages.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
            .filter { it.optString("role") == "assistant" && it.has("reasoning_content") }
        assertTrue("off by default", replayed().isEmpty())
        val p = core.getPreset(PRESET)
        core.savePreset(p.copy(configJson = JSONObject(p.configJson).put("replayReasoningContent", true).toString()))
        send(chat.id, "第三句")
        val sent = replayed()
        assertEquals("both earlier replies carry their reasoning", 2, sent.size)
        assertEquals(FakeLlmServer.REASONING, sent.last().getString("reasoning_content"))
    }

    @Test fun searchingEverySessionFindsEachHitWithItsSession() = drive {
        val a = newChat("fake-fast")
        send(a.id, "老陈在巷口")
        val b = newChat("fake-fast")
        send(b.id, "巷口下雨了")
        val hits = core.searchAllMessages("巷口")
        assertEquals(setOf(a.id, b.id), hits.map { it.chatId }.toSet())
        assertEquals("newest first", "巷口下雨了", hits.first().candidate.content)
        assertEquals(hits.first().nodeId, core.getMessageNodeForCandidate(hits.first().candidate.id).id)
        assertTrue(core.searchAllMessages("100%").isEmpty())
    }

    @Test fun anEarlierFileIsReferencedFromAnotherSession() = drive {
        val a = newChat("fake-fast")
        val ref = core.importChatAttachment(a.id, "设定：巷口第三家".toByteArray(), "设定.txt", "text/plain")
        core.startGeneration(a.id, "看看", attachmentIds = listOf(ref.id)).let { awaitTask(it.id) }
        assertEquals(listOf(ref.id), core.listRecentChatAttachments().map { it.id })
        val b = newChat("fake-fast")
        val again = core.reuseChatAttachment(b.id, ref.id)
        assertEquals("the same file, not a copy", ref.id, again.id)
        core.startGeneration(b.id, "再看看", attachmentIds = listOf(again.id)).let { awaitTask(it.id) }
        assertEquals(listOf(ref.id), messages(b.id).flatMap { it.selected!!.attachments }.map { it.id })
        core.deleteChat(a.id)
        assertEquals("the file outlives the session it was first sent in", "设定：巷口第三家", core.getChatAttachmentContent(again.id).text)
        assertEquals("the same file is listed once", 1, core.listRecentChatAttachments().size)
    }

    private suspend fun makeOld(id: String) {
        val attachments = AppDatabase.get(RuntimeEnvironment.getApplication()).attachments()
        attachments.upsert(attachments.get(id)!!.copy(createdAt = "2020-01-01T00:00:00Z"))
    }

    @Test fun onlyAttachmentsNothingUsesAreCleaned() = drive {
        val a = newChat("fake-fast")
        val b = newChat("fake-fast")
        val left = core.importChatAttachment(a.id, "删掉的会话留下的".toByteArray(), "留下的.txt", "text/plain")
        val shared = core.importChatAttachment(a.id, "另一局还在用".toByteArray(), "共用的.txt", "text/plain")
        val fresh = core.importChatAttachment(b.id, "刚选的，还没发".toByteArray(), "刚选的.txt", "text/plain")
        val inTool = core.importChatAttachment(b.id, "工具结果提到的".toByteArray(), "工具.txt", "text/plain")
        val avatar = core.importChatAttachment(b.id, "头像".toByteArray(), "头像.png", "text/plain")
        val loose = core.importChatAttachment(b.id, "导出的".toByteArray(), "导出.txt", "text/plain")
        core.startGeneration(a.id, "看看", attachmentIds = listOf(left.id, shared.id)).let { awaitTask(it.id) }
        core.startGeneration(b.id, "再看看", attachmentIds = listOf(core.reuseChatAttachment(b.id, shared.id).id)).let { awaitTask(it.id) }
        core.appendMessage(b.id, MessageCandidate("t1", ChatRole.tool, "结果", toolRecordJson = """{"saved":"${inTool.id}"}""", createdAt = at))
        val db = AppDatabase.get(RuntimeEnvironment.getApplication())
        // Two files outside any session: one an avatar a character shows, one nothing refers to.
        db.attachments().upsert(db.attachments().get(avatar.id)!!.copy(chatId = null))
        db.attachments().upsert(db.attachments().get(loose.id)!!.copy(chatId = null))
        core.saveCharacter(core.getCharacter(HERO).copy(avatarRelativePath = avatar.relativePath))
        core.deleteChat(a.id)
        listOf(left, shared, inTool, avatar, loose).forEach { makeOld(it.id) }

        val found = core.findUnusedAttachments(everything = false)
        assertEquals("only what the deleted session left", 1, found.files)
        assertEquals(left.size, found.bytes)
        assertTrue("finding removes nothing", core.paths.attachmentFile(left.relativePath).isFile)
        assertEquals(1, core.cleanUnusedAttachments(everything = false).files)
        assertFalse(core.paths.attachmentFile(left.relativePath).exists())
        assertNull(db.attachments().get(left.id))
        for (kept in listOf(shared, fresh, inTool, avatar, loose)) assertTrue(kept.filename, core.paths.attachmentFile(kept.relativePath).isFile)
        assertEquals("the shared one still reads", "另一局还在用", core.getChatAttachmentContent(shared.id).text)

        assertEquals("then the one outside any session", 1, core.cleanUnusedAttachments(everything = true).files)
        assertFalse(core.paths.attachmentFile(loose.relativePath).exists())
        assertTrue("the avatar stays", core.paths.attachmentFile(avatar.relativePath).isFile)
        assertEquals(0, core.findUnusedAttachments(everything = true).files)
    }

    @Test fun aContextStartLeavesEarlierMessagesOutOfTheRequest() = drive {
        val chat = newChat("fake-fast")
        send(chat.id, "第一句")
        send(chat.id, "第二句")
        val nodes = messages(chat.id)
        val second = nodes.first { it.selected!!.content == "第二句" }
        fun sent() = fake.requests.last().body.getJSONArray("messages").toString()
        suspend fun anchor(id: String?, keep: Int?) = core.getChat(chat.id).let {
            core.saveChat(it.copy(overrides = it.overrides.copy(contextStartMessageId = id, contextStartKeepBeforeMessages = keep)))
        }
        anchor(second.id, null)
        send(chat.id, "第三句")
        assertFalse("before the start", sent().contains("第一句"))
        assertTrue(sent().contains("第二句"))
        anchor(second.id, 2)
        send(chat.id, "第四句")
        assertTrue("kept before the start", sent().contains("第一句"))
        anchor(null, null)
        send(chat.id, "第五句")
        assertTrue(sent().contains("第一句"))
    }

    @Test fun aSessionPromptAddsToOrReplacesTheCharacters() = drive {
        core.saveCharacter(core.getCharacter(HERO).copy(systemPrompt = "角色自己的设定"))
        val chat = newChat("fake-fast")
        fun system() = fake.requests.last().body.getJSONArray("messages").getJSONObject(0).getString("content")
        suspend fun prompt(mode: String, on: Boolean = true) = core.getChat(chat.id).let {
            core.saveChat(it.copy(overrides = it.overrides.copy(prompt = "这一局用第一人称", sessionSystemPromptMode = mode, sessionSystemPromptEnabled = on)))
        }
        prompt("append")
        send(chat.id, "第一句")
        assertTrue(system().contains("这一局用第一人称"))
        assertTrue(system().contains("角色自己的设定"))
        prompt("override")
        send(chat.id, "第二句")
        assertTrue(system().contains("这一局用第一人称"))
        assertFalse(system().contains("角色自己的设定"))
        prompt("override", on = false)
        send(chat.id, "第三句")
        assertFalse(system().contains("这一局用第一人称"))
        assertTrue(system().contains("角色自己的设定"))
    }

    @Test fun usageIsCountedForTheSessionAndTheRange() = drive {
        val a = newChat("fake-fast")
        val b = newChat("fake-fast")
        send(a.id, "第一句")
        send(a.id, "第二句")
        send(b.id, "第一句")
        assertEquals(2, core.usageSummary(UsageFilter(chatId = a.id)).eventCount)
        assertEquals(3, core.usageSummary(UsageFilter()).eventCount)
        assertEquals("300", core.usageSummary(UsageFilter(chatId = b.id)).reportedOutputTokens)
        assertEquals(0, core.usageSummary(UsageFilter(since = "2999-01-01T00:00:00Z")).eventCount)
    }

    @Test fun editingAndSendingReplacesTheTextAndDropsWhatCameAfter() = drive {
        val chat = newChat("fake-fast")
        send(chat.id, "第一句")
        send(chat.id, "第二句")
        val first = messages(chat.id).first { it.selected!!.content == "第一句" }
        core.editSelectedAndTruncate(first.id, "改过的第一句")
        awaitTask(core.startGeneration(chat.id, null).id)
        val texts = messages(chat.id).map { it.selected!!.content }
        assertTrue(texts.contains("改过的第一句"))
        assertFalse(texts.contains("第二句"))
        assertTrue(fake.requests.last().body.getJSONArray("messages").toString().contains("改过的第一句"))
    }

    @Test fun aNewSessionTakesOnTheCharactersLastModel() = drive {
        val first = newChat("fake-think")
        val params = JSONObject().put("model", "fake-fast").put("context_size", 256_000).toString()
        core.saveChat(core.getChat(first.id).let { it.copy(overrides = it.overrides.copy(paramsJson = params)) })
        val next = core.createChat(HERO)
        assertEquals(PRESET, next.overrides.presetId)
        assertEquals(params, next.overrides.paramsJson)
        core.saveCharacter(CharacterCard("other", "别人", firstMessage = OPENING, createdAt = at, updatedAt = at))
        assertNull("another character has no last session", core.createChat("other").overrides.presetId)
    }

    @Test fun theSessionsContextSizeDropsTheOldestMessages() = drive {
        val chat = newChat("fake-fast")
        send(chat.id, "最早的一句")
        send(chat.id, "第二句")
        assertTrue(fake.requests.last().body.getJSONArray("messages").toString().contains("最早的一句"))
        val params = JSONObject().put("model", "fake-fast").put("context_size", 400).toString()
        core.saveChat(core.getChat(chat.id).let { it.copy(overrides = it.overrides.copy(paramsJson = params)) })
        send(chat.id, "第三句")
        val sent = fake.requests.last().body.getJSONArray("messages").toString()
        assertFalse("too long for 400 tokens", sent.contains("最早的一句"))
        assertTrue(sent.contains("第三句"))
    }

    @Test fun quickMessagesAreKept() = drive {
        assertTrue(core.listQuickMessages().isEmpty())
        val q = QuickMessage("q1", "新角色小林", "小林，二十岁。", at, at)
        core.saveQuickMessage(q)
        assertEquals(listOf(q), core.listQuickMessages())
        core.saveQuickMessage(q.copy(content = "小林，二十一岁。"))
        assertEquals("小林，二十一岁。", core.listQuickMessages().single().content)
        try { core.saveQuickMessage(q.copy(name = " ")); fail("a name is needed") } catch (_: StError.Validation) {}
        core.deleteQuickMessage("q1")
        assertTrue(core.listQuickMessages().isEmpty())
    }

    @Test fun aPresetsExtraHeadersGoWithTheRequest() = drive {
        val preset = core.getPreset(PRESET)!!
        val config = JSONObject(preset.configJson).put("headers", JSONObject().put("X-Title", "SimpleTavern"))
        core.savePreset(preset.copy(configJson = config.toString()))
        com.simpletavern.core.llm.HttpLog.clear()
        send(newChat("fake-fast").id, "第一句")
        assertEquals("SimpleTavern", core.httpLog().first().requestHeaders.entries.first { it.key.equals("X-Title", ignoreCase = true) }.value)
    }

    @Test fun aMessageCanBeAddedWithoutAReply() = drive {
        val chat = newChat("fake-fast")
        val before = fake.requests.size
        core.appendMessage(chat.id, MessageCandidate("m1", ChatRole.user, "新来的小林，二十岁。", createdAt = at))
        assertEquals("no request", before, fake.requests.size)
        assertEquals("新来的小林，二十岁。", messages(chat.id).last().selected!!.content)
        send(chat.id, "继续")
        assertTrue(fake.requests.last().body.getJSONArray("messages").toString().contains("新来的小林"))
    }

    @Test fun aWorldBookEntryEditedInPlaceIsWhatGetsSent() = drive {
        val book = WorldBook("b1", "设定", listOf(WorldBookEntry("e1", "巷子", "巷口", "巷口第三家是包子铺", constantActive = true)), createdAt = at, updatedAt = at)
        core.saveWorldBook(book)
        core.saveCharacter(core.getCharacter(HERO).copy(attachedWorldBookIds = listOf("b1")))
        val chat = newChat("fake-fast")
        send(chat.id, "第一句")
        assertTrue(fake.requests.last().body.getJSONArray("messages").toString().contains("巷口第三家是包子铺"))
        core.saveWorldBook(book.copy(entries = listOf(book.entries.single().copy(content = "巷口第三家改成了面馆"))))
        send(chat.id, "第二句")
        val sent = fake.requests.last().body.getJSONArray("messages").toString()
        assertTrue(sent.contains("巷口第三家改成了面馆"))
        assertFalse(sent.contains("包子铺"))
    }

    @Test fun cleaningASessionDropsReasoningAndToolExchanges() = drive {
        val chat = newChat("fake-think")
        send(chat.id, "第一句")
        val at = "2026-11-03T00:00:00Z"
        val call = """[{"id":"c1","type":"function","function":{"name":"read","arguments":"{}"}}]"""
        core.appendMessage(chat.id, MessageCandidate("t1", ChatRole.assistant, "", toolCallsJson = call, createdAt = at))
        core.appendMessage(chat.id, MessageCandidate("t2", ChatRole.tool, "工具结果", toolCallId = "c1", createdAt = at))
        core.appendMessage(chat.id, MessageCandidate("t3", ChatRole.assistant, "读完了", reasoningContent = "想了想", createdAt = at))
        val before = messages(chat.id).size
        val onlyReasoning = core.cleanChat(chat.id, reasoning = true, tools = false)
        assertEquals(2, onlyReasoning.versionsCleared)
        assertTrue(messages(chat.id).all { n -> n.candidates.all { it.reasoningContent == null } })
        assertEquals(before, messages(chat.id).size)
        val withTools = core.cleanChat(chat.id, reasoning = false, tools = true)
        assertEquals("the tool result and the empty call go", 2, withTools.messagesRemoved)
        val left = messages(chat.id)
        assertTrue(left.none { n -> n.candidates.any { it.role == ChatRole.tool || it.toolCallsJson != null } })
        assertEquals("读完了", left.last().selected!!.content)
        // The cleaned session still plays.
        useModel(chat.id, "fake-fast")
        send(chat.id, "继续")
    }

    @Test fun theHttpLogKeepsEachRequestWithItsTaskAndNoKey() = drive {
        com.simpletavern.core.llm.HttpLog.clear()
        val chat = newChat("fake-fast")
        val done = send(chat.id, "第一句")
        val e = core.httpLog().first()
        assertEquals(done.id, e.taskId)
        assertEquals(200, e.status)
        assertTrue(e.requestBody.contains("第一句"))
        assertTrue("the stream's events are kept", e.response.contains("chat.completion.chunk"))
        val whole = JSONObject(com.simpletavern.core.llm.StreamedResponse.assemble(e.response)!!)
        assertEquals("chat.completion", whole.getString("object"))
        assertEquals("the stream reads as one reply", FakeLlmServer.REPLY, whole.getJSONArray("choices").getJSONObject(0)
            .getJSONObject("message").getString("content").substringAfter("）"))
        assertTrue("no key anywhere", listOf(e.url, e.requestBody, e.response, e.requestHeaders.toString()).none { FakeLlmServer.KEY in it })
        assertNotNull(e.durationMs)
        useModel(chat.id, "fake-500")
        awaitTask(core.startGeneration(chat.id, "第二句").id)
        val failed = core.httpLog().first()
        assertEquals(500, failed.status)
        assertTrue("the error's body is kept", failed.response.contains("fake upstream failure"))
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

    private fun systemText() = fake.requests.last().messages.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
        .filter { it.optString("role") == "system" }.joinToString("\n") { it.optString("content") }

    @Test fun aScenarioIsSharedByTheSessionsThatMountIt() = drive {
        val a = newChat("fake-fast")
        val story = core.createScenario(HERO, "巷口线")
        core.mountScenario(a.id, story.id)
        core.editMemory(a.id, "老陈欠阿青一笼包子。", core.getMemory(a.id)?.version)
        assertEquals("老陈欠阿青一笼包子。", core.getScenario(story.id).content)
        val b = newChat("fake-fast")
        assertEquals("a new session takes the last played session's scenario", story.id, core.getChat(b.id).overrides.scenarioId)
        send(b.id, "还记得吗")
        assertTrue(systemText().contains("老陈欠阿青一笼包子。"))
        core.mountScenario(b.id, null)
        send(b.id, "再说一次")
        assertFalse("no scenario, no memory", systemText().contains("老陈欠阿青"))
        core.saveScenario(story.id, "巷口线（改）", "改过的记忆", core.getScenario(story.id).version)
        assertEquals("改过的记忆", core.getMemory(a.id)!!.content)
        core.deleteScenario(story.id)
        assertNull(core.getChat(a.id).overrides.scenarioId)
        assertTrue(core.listScenarios(HERO).isEmpty())
    }

    @Test fun memoryWrittenWithNoScenarioStartsOneNamedAfterTheSession() = drive {
        val chat = newChat("fake-fast").copy(title = "雨夜").also { core.saveChat(it) }
        core.editMemory(chat.id, "下雨了。", null)
        val story = core.getScenario(core.getChat(chat.id).overrides.scenarioId!!)
        assertEquals("雨夜", story.name)
        assertEquals("下雨了。", story.content)
    }

    @Test fun memoriesFromBeforeScenariosSettleOneScenarioPerSession() = drive {
        val kept = newChat("fake-fast").copy(title = "有记忆的局").also { core.saveChat(it) }
        val bare = newChat("fake-fast")
        AppDatabase.get(RuntimeEnvironment.getApplication()).memory().upsertMemory(
            com.simpletavern.core.data.db.LongTermMemoryEntity(kept.id, "旧的记忆", 3, null, at, "user"))
        assertEquals(1, core.memoryStore.settleLegacyMemories())
        val story = core.listScenarios(HERO).single()
        assertEquals("有记忆的局", story.name)
        assertEquals("旧的记忆", story.content)
        assertEquals(story.id, core.getChat(kept.id).overrides.scenarioId)
        assertEquals("旧的记忆", core.getMemory(kept.id)!!.content)
        assertNull("a session with no memory gets no scenario", core.getChat(bare.id).overrides.scenarioId)
        assertEquals("settling again moves nothing", 0, core.memoryStore.settleLegacyMemories())
    }

    @Test fun promptInjectionsGoWhereTheySayForTheCharactersThatChoseThem() = drive {
        val chat = newChat("fake-fast")
        send(chat.id, "第一句")
        core.savePromptInjection(PromptInjection("top", "开头", position = "before_system_prompt", content = "【最先】", createdAt = at, updatedAt = at))
        core.savePromptInjection(PromptInjection("deep", "深处", position = "at_depth", injectDepth = 1, role = ChatRole.user, content = "【第一层】", createdAt = at, updatedAt = at))
        core.savePromptInjection(PromptInjection("off", "关着", enabled = false, content = "【关着的】", createdAt = at, updatedAt = at))
        send(chat.id, "第二句")
        assertFalse("not chosen by the character", systemText().contains("【最先】"))
        core.saveCharacterSettings(HERO, CharacterSettings(promptInjectionIds = listOf("top", "deep", "off")))
        send(chat.id, "第三句")
        val sent = fake.requests.last().messages.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
        assertTrue(sent.first().optString("content").startsWith("【最先】"))
        assertEquals("【第一层】", sent[sent.size - 2].optString("content"))
        assertEquals("第三句", sent.last().optString("content"))
        assertTrue(sent.none { it.optString("content").contains("【关着的】") })
    }

    @Test fun aCharacterWithAskUserAsksAndGoesOnWithTheAnswer() = drive {
        core.saveCharacterSettings(HERO, CharacterSettings(localTools = listOf("ask_user", "time_info")))
        val chat = newChat("fake-tool")
        val task = core.startGeneration(chat.id, "随便问我点什么")
        var question = core.pendingApprovals(chat.id)
        while (question.isEmpty()) { delay(10); question = core.pendingApprovals(chat.id) }
        assertEquals("ask_user", question.single().toolName)
        val asked = core.getUserQuestion(question.single().id)
        assertEquals(listOf("q1", "q2"), asked.questions.map { it.id })
        core.submitUserAnswers(asked.request.id, mapOf("q1" to UserQuestionAnswer(listOf("面条")), "q2" to UserQuestionAnswer(text = "多放葱")))
        assertEquals(TaskStatus.SUCCEEDED, awaitTask(task.id).status)
        val reply = shown(chat.id).last()
        assertTrue(reply, reply.contains("工具返回") && reply.contains("面条") && reply.contains("多放葱"))
        val tools = fake.requests.first().body.getJSONArray("tools").let { a -> (0 until a.length()).map { a.getJSONObject(it).getJSONObject("function").getString("name") } }
        assertEquals(setOf("ask_user", "get_time_info"), tools.toSet())
    }

    /** A workspace needs the PRoot runtime, which only an arm64 device has; here, only what is offered. */
    @Test fun workspaceToolsAreOfferedOnlyWithAWorkspace() = drive {
        core.saveCharacterSettings(HERO, CharacterSettings(workspaceTools = true))
        val chat = newChat("fake-tool")
        send(chat.id, "随便聊聊")
        assertFalse("no workspace mounted, no tools", fake.requests.last().body.has("tools"))
        fun names(destructive: Boolean) = CharacterTools.workspaceDefinitions(destructive).map { it.getValue("function").jsonObject.getValue("name").jsonPrimitive.content }
        assertEquals(listOf("shell", "read_file", "list_dir", "create_file", "edit_file"), names(false))
        assertEquals(names(false) + listOf("delete_file", "rename_file"), names(true))
        assertTrue("each is one ToolRuntime runs itself", names(true).all { it in com.simpletavern.core.tools.ToolRuntime.SUPPORTED })
    }

    private fun toolNames(body: JSONObject): List<String> {
        val tools = body.optJSONArray("tools") ?: return emptyList()
        return (0 until tools.length()).map { tools.getJSONObject(it).getJSONObject("function").getString("name") }
    }

    /** A character as RikkaHub's import leaves it, with [localTools] brought along in its assistant configuration. */
    private suspend fun importedCharacter(localTools: String = ""): String {
        val ns = "rikka_hub:backup"
        val db = AppDatabase.get(RuntimeEnvironment.getApplication())
        db.config().upsertAssistant(AssistantEntity("imported-config", """{"id":"a1","chatDefaults":{},"localTools":[$localTools]}""", at, ns))
        db.imports().upsertIdMap(IdMapEntity("${ns.length}:$ns:assistant", "0::a1", "imported-config", "assistant"))
        core.saveCharacter(CharacterCard("imported", "导入的角色", createdAt = at, updatedAt = at, sourceNamespace = ns, sourceId = "a1"))
        return "imported"
    }

    @Test fun aMountedWorkspaceIsOfferedInTheRequest() = drive {
        core.saveCharacterSettings(HERO, CharacterSettings(workspaceTools = true))
        val chat = newChat("fake-fast")
        core.saveChat(core.getChat(chat.id).copy(sandboxId = "w1"))
        send(chat.id, "随便聊聊")
        assertEquals(listOf("shell", "read_file", "list_dir", "create_file", "edit_file"), toolNames(fake.requests.last().body))
    }

    @Test fun mountingAWorkspaceTurnsOnTheCharactersSwitch() = drive {
        val app = RuntimeEnvironment.getApplication()
        com.simpletavern.core.data.StoragePaths(app).sandboxRoot("w1").mkdirs()
        AppDatabase.get(app).sandboxes().upsert(SandboxEntity("w1", "工作区", "sandboxes/w1", at, at, null))
        assertFalse(core.getCharacterSettings(HERO).workspaceTools)
        val chat = newChat("fake-fast")
        core.setChatWorkspace(chat.id, "w1")
        assertTrue(core.getCharacterSettings(HERO).workspaceTools)
        send(chat.id, "随便聊聊")
        assertEquals(listOf("shell", "read_file", "list_dir", "create_file", "edit_file"), toolNames(fake.requests.last().body))
        core.setChatWorkspace(chat.id, null)
        assertTrue("unmounting leaves the switch", core.getCharacterSettings(HERO).workspaceTools)
        send(chat.id, "再聊聊")
        assertTrue("no workspace, no tools", toolNames(fake.requests.last().body).isEmpty())
    }

    @Test fun anImportedCharacterAlsoUsesTheToolsOnItsCard() = drive {
        val id = importedCharacter()
        core.saveCharacterSettings(id, CharacterSettings(workspaceTools = true))
        val chat = core.createChat(id)
        useModel(chat.id, "fake-fast")
        core.saveChat(core.getChat(chat.id).copy(sandboxId = "w1"))
        send(chat.id, "随便聊聊")
        assertEquals(listOf("shell", "read_file", "list_dir", "create_file", "edit_file"), toolNames(fake.requests.last().body))
    }

    @Test fun theToolsOnACardAddToTheOnesImportedWithIt() = drive {
        val id = importedCharacter("""{"type":"time_info"}""")
        core.saveCharacterSettings(id, CharacterSettings(localTools = listOf("time_info", "javascript_engine"), workspaceTools = true))
        val chat = core.createChat(id)
        useModel(chat.id, "fake-fast")
        core.saveChat(core.getChat(chat.id).copy(sandboxId = "w1"))
        send(chat.id, "随便聊聊")
        assertEquals(listOf("get_time_info", "eval_javascript", "shell", "read_file", "list_dir", "create_file", "edit_file"),
            toolNames(fake.requests.last().body))
    }

    companion object {
        const val PRESET = "fake-llm"
        const val HERO = "hero"
        const val OPENING = "（开场白）店里还亮着灯。"
    }
}
