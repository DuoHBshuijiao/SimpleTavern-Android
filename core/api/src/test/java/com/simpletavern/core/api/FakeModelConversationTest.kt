package com.simpletavern.core.api

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.os.ResultReceiver
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.data.NativeDatabaseRestorePlan
import com.simpletavern.core.data.db.AssistantEntity
import com.simpletavern.core.data.db.IdMapEntity
import com.simpletavern.core.data.db.SandboxEntity
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import com.simpletavern.testing.fakes.FakeLlmServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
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
        try {
            if (::core.isInitialized) runBlocking(Dispatchers.IO) {
                try {
                    withTimeout(10_000) { core.scope.coroutineContext.job.cancelAndJoin() }
                } finally {
                    AppDatabase.get(RuntimeEnvironment.getApplication()).close()
                }
            }
        } finally {
            fake.stop()
        }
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
        assertTrue(reply.reasoningDurationSec!! >= 0.0)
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

    @Test fun draftReopensWithSelectionFilesAndAlternativesAndRejectsStaleEditors() = drive {
        val chat = newChat()
        val session = core.openChatDraft(chat.id)
        val ref = core.importChatAttachment(chat.id, "保留".toByteArray(), "附件.txt", "text/plain")
        val body = ComposerValue("故乡🌿".repeat(12500), 720, 12, listOf(ref))
        val value = ChatDraft(body, alternatives = listOf(ComposerValue("上一句")), expanded = ComposerValue("改到这里", 2))
        core.saveChatDraft(session, 3, value)
        core.saveChatDraft(session, 2, ChatDraft())
        assertEquals(listOf(chat.id), core.observeDraftChatIds().first())
        val reopened = core.openChatDraft(chat.id)
        assertEquals(value, reopened.initial)
        assertTrue(runCatching { core.saveChatDraft(session, 4, ChatDraft()) }.exceptionOrNull() is StError.Conflict)
        makeOld(ref.id)
        assertEquals(0, core.cleanUnusedAttachments(true).files)
        assertEquals("保留", core.getChatAttachmentContent(ref.id).text)
        core.deleteChat(chat.id)
        assertTrue(core.observeDraftChatIds().first().isEmpty())
        assertTrue(runCatching { core.saveChatDraft(reopened, 5, value) }.exceptionOrNull() is StError.Conflict)
        assertEquals(1, core.cleanUnusedAttachments(true).files)
    }

    @Test fun draftCommittedWithMessageDoesNotReappearOrEraseNextInput() = drive {
        val chat = newChat("fake-fast")
        val session = core.openChatDraft(chat.id)
        val body = ComposerValue("  发送的那句  ", 3)
        val delivery = DraftDelivery("outgoing", body)
        val next = ComposerValue("下一句", 1)
        core.saveChatDraft(session, 1, ChatDraft(current = next, pending = delivery))
        val done = awaitTask(core.startGeneration(chat.id, body.text.trim(), draftToken = delivery.token).id)
        assertEquals(TaskStatus.SUCCEEDED, done.status)
        assertEquals(1, texts(chat.id).count { it == body.text.trim() })
        assertEquals(true, core.chatDraftDelivered(session, delivery.token))
        assertNull(core.chatDraftDelivered(session, "unrelated"))
        val stillTyping = next.copy(text = "下一句，接着写")
        core.saveChatDraft(session, 2, ChatDraft(current = stillTyping, pending = delivery))
        assertEquals(ChatDraft(current = stillTyping), core.openChatDraft(chat.id).initial)
    }

    @Test fun draftCancelledBeforeAppendReturnsToEditorAndMismatchedSendCannotCommit() = drive {
        val chat = newChat("fake-fast")
        val body = ComposerValue("发送中", 2)
        val pending = DraftDelivery("interrupted", body)
        core.saveChatDraft(core.openChatDraft(chat.id), 1, ChatDraft(pending = pending))
        val next = core.openChatDraft(chat.id)
        assertEquals(ChatDraft(current = body), next.initial)
        assertNull(core.chatDraftDelivered(next, pending.token))
        val current = ComposerValue("新输入")
        core.saveChatDraft(next, 1, ChatDraft(current = current, pending = pending))
        val before = texts(chat.id)
        val done = awaitTask(core.startGeneration(chat.id, "不匹配", draftToken = pending.token).id)
        assertEquals(TaskStatus.FAILED, done.status)
        assertEquals(before, texts(chat.id))
        assertEquals(false, core.chatDraftDelivered(next, pending.token))
        assertEquals(ChatDraft(current, alternatives = listOf(body)), core.openChatDraft(chat.id).initial)
    }

    @Test fun draftWithOnlyAnAttachmentIsConsumedExactlyOnce() = drive {
        val chat = newChat("fake-fast")
        val ref = core.importChatAttachment(chat.id, "只有附件".toByteArray(), "附件.txt", "text/plain")
        val delivery = DraftDelivery("file", ComposerValue(files = listOf(ref)))
        core.saveChatDraft(core.openChatDraft(chat.id), 1, ChatDraft(pending = delivery))
        val done = awaitTask(core.startGeneration(chat.id, "", attachmentIds = listOf(ref.id), draftToken = delivery.token).id)
        assertEquals(TaskStatus.SUCCEEDED, done.status)
        assertEquals(listOf(ref.id), messages(chat.id).flatMap { it.selected?.attachments.orEmpty() }.map { it.id })
        assertTrue(core.observeDraftChatIds().first().isEmpty())
        assertEquals(ChatDraft(), core.openChatDraft(chat.id).initial)
    }

    @Test fun attachmentCleanerSkipsDirectoriesAndAnythingOutsideManagedStorage() = drive {
        val a = newChat()
        val bad = core.importChatAttachment(a.id, "保留".toByteArray(), "信件.txt", "text/plain")
        val dao = AppDatabase.get(RuntimeEnvironment.getApplication()).attachments()
        makeOld(bad.id)
        val original = dao.get(bad.id)!!
        val outside = core.paths.attachments.parentFile!!.resolve("retained-test.txt")
        outside.writeText("outside")
        try {
            dao.upsert(original.copy(relativePath = "../retained-test.txt"))
            assertEquals(0, core.cleanUnusedAttachments(true).files)
            assertTrue(outside.isFile)
            dao.upsert(original.copy(relativePath = "folder"))
            val dir = core.paths.attachments.resolve("folder")
            dir.mkdirs()
            assertEquals(0, core.cleanUnusedAttachments(true).files)
            assertTrue(dir.isDirectory)
            assertNotNull(dao.get(bad.id))
        } finally {
            outside.delete()
            dao.upsert(original)
        }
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

    @Test fun worldBookPreviewCorrespondsToTheNextRequestIncludingOrderScopeAndDepth() = drive {
        fun book(id: String, entries: List<WorldBookEntry>) = WorldBook(id, "书 $id", entries, createdAt = at, updatedAt = at)
        val local = core.commitWorldBook(null, book("b", listOf(
            WorldBookEntry("1", "灯塔", "/radio/iu", "信号来自北岸", orderIndex = 100),
            WorldBookEntry("2", "潮汐", "^夜班记录$", "当晚退潮", orderIndex = 2),
            WorldBookEntry("3", "船票", "旧码头", "票价七元", orderIndex = 50),
            WorldBookEntry("4", "停用", ".*", "不会发送", enabled = false),
            WorldBookEntry("5", "常驻", ".*", "固定台号"),
        )))
        val exclude = core.commitWorldBook(null, book("g", listOf(
            WorldBookEntry("6", "全局", "", "排除后不可见", constantActive = true))).copy(globalActive = true))
        val chat = newChat("fake-fast")
        val snapshot = core.readSessionBooks(chat.id)
        val bindings = listOf(WorldBookAttachment(local.id, scanDepth = 2, insertDepth = 1))
        core.saveSessionBooks(snapshot, snapshot.initial.copy(mode = "session", attachments = bindings,
            exclusions = listOf(exclude.id)))
        core.saveWorldBookScanDepth(core.worldBookScanDepth(), 1)
        val previous = listOf("旧码头", "夜班记录")
        for (line in previous) core.appendManualMessage(chat.id, ChatRole.user, line, null)
        val input = "把 RADIO 搬到窗口。"
        val expected = com.simpletavern.core.memory.WorldBookMatcher.preview(core.activeWorldBooks(chat.id),
            (previous + input).map { ContextMessage(ChatRole.user, it) }, bindings, core.worldBookScanDepth())
        val selected = expected.filter { it.injectable }.map { it.entry }
        assertEquals(listOf("1", "2", "5"), selected.map { it.id })
        assertTrue(fake.requests.isEmpty())
        send(chat.id, input)
        val sent = fake.requests.single().body.getJSONArray("messages")
        val text = sent.toString()
        val positions = selected.map { text.indexOf(it.content) }
        assertTrue(positions.all { it >= 0 })
        assertEquals(positions.sorted(), positions)
        // Same input as desktop match_worldbook_entries + build_worldbook_injections.
        // Entry titles are local labels. No titles or extra separators should reach the provider.
        val inserted = sent.getJSONObject(sent.length() - 2)
        assertEquals("system", inserted.getString("role"))
        assertEquals("信号来自北岸\n\n当晚退潮\n\n固定台号", inserted.getString("content"))
        assertEquals(input, sent.getJSONObject(sent.length() - 1).getString("content"))
        for (unexpected in listOf("票价七元", "不会发送", "排除后不可见")) assertFalse(text.contains(unexpected))
        val inherited = newChat("fake-fast")
        send(inherited.id, "继续")
        assertTrue(fake.requests.last().body.getJSONArray("messages").toString().contains("排除后不可见"))
    }

    @Test fun worldBookDefaultDepthIsUsedByGenerationAndZeroActivatesEmptyRules() = drive {
        core.commitWorldBook(null, WorldBook("global-depth", "夜间设定", listOf(
            WorldBookEntry("zero", "路线", "", "电台在西侧"), WorldBookEntry("match", "灯塔", "旧码头", "信标在东侧"),
        ), globalActive = true, createdAt = at, updatedAt = at))
        core.saveWorldBookScanDepth(2, 1)
        val chat = newChat("fake-fast")
        core.appendManualMessage(chat.id, ChatRole.user, "旧码头", null)
        send(chat.id, "继续")
        val before = fake.requests.last().body.getJSONArray("messages").toString()
        assertFalse(before.contains("电台在西侧"))
        assertFalse(before.contains("信标在东侧"))
        core.saveWorldBookScanDepth(1, 0)
        send(chat.id, "下一站")
        val after = fake.requests.last().body.getJSONArray("messages").toString()
        assertTrue(after.contains("电台在西侧"))
        assertTrue(after.contains("信标在东侧"))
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

    private suspend fun oldHistory(model: String = "fake-fast"): ChatSession {
        val chat = newChat(model)
        var parent = messages(chat.id).last().id
        repeat(5) { index ->
            parent = core.appendMessage(chat.id, MessageCandidate("${chat.id}-msg-$index",
                if (index % 2 == 0) ChatRole.user else ChatRole.assistant, "第 $index 封信", createdAt = at), parent).id
        }
        return core.getChat(chat.id)
    }

    private suspend fun compressedDraft(id: String, keep: Int): HistoryCompressionDraft {
        val plan = core.previewHistoryCompression(id, keep)
        val job = core.startHistoryCompression(plan)
        val done = awaitTask(job.id)
        assertEquals(done.errorMessage, TaskStatus.SUCCEEDED, done.status)
        return core.latestHistoryCompression(id)!!.also { draft ->
            assertEquals(plan, draft.plan)
            assertEquals(job.id, draft.job.id)
            assertNull(draft.appliedChatId)
            assertFalse(draft.job.resultText.isNullOrBlank())
            assertNull(draft.job.coveredThroughMessageId)
        }
    }

    @Test fun compressionUsesOnlyCompletedSelectedBodiesAndCarriesTheDraftAcrossPages() = drive(60_000) {
        val id = newChat("fake-fast").id
        core.editMemory(id, "不要外发这份记忆", null)
        val initial = core.getMemory(id)
        val first = core.appendMessage(id, MessageCandidate("first-picked", ChatRole.assistant, "首轮对话",
            reasoningContent = "不要外发这份思考", createdAt = at))
        core.addCandidate(first.id, MessageCandidate("first-alt", ChatRole.assistant, "不要外发其他版本", createdAt = at), false)
        core.appendMessage(id, MessageCandidate("failed", ChatRole.assistant, "不要外发失败回复",
            generationMetadataJson = """{"requestId":"req","status":"failed"}""", createdAt = at))
        for (index in 1..500) core.appendMessage(id, MessageCandidate("row-$index", ChatRole.user, "来信编号 $index。", createdAt = at))
        core.appendMessage(id, MessageCandidate("last", ChatRole.user, "不要外发最近消息", createdAt = at))
        val draft = compressedDraft(id, 1)
        assertEquals(503, draft.plan.replaced)
        assertEquals(502, draft.plan.includedTexts)
        assertEquals(2, draft.plan.requests)
        val prompts = fake.requests.map { it.messages.toString() }
        assertEquals(2, prompts.size)
        assertTrue(prompts.first().contains("首轮对话") && prompts.first().contains("来信编号 498。"))
        assertFalse(prompts.first().contains("来信编号 499。"))
        assertTrue(prompts.last().contains("来信编号 499。") && prompts.last().contains("来信编号 500。"))
        assertTrue(prompts.last().contains("第 1 次回复"))
        assertFalse(prompts.any { it.contains("不要外发") })
        assertEquals(initial, core.getMemory(id))
        assertEquals(504L, core.messageCount(id))
        core.applyHistoryCompression(draft, "保留最后的记录", false)
        assertEquals(listOf("【历史摘要】\n保留最后的记录", "不要外发最近消息"), texts(id))
    }

    @Test fun compressionRejectsSupersededPreviewAndConcurrentEditsToSharedMemory() = drive {
        val id = oldHistory().id
        core.editMemory(id, "两份会话的初始记忆", null)
        val shared = newChat().id
        assertEquals("两份会话的初始记忆", core.getMemory(shared)?.content)
        val before = messages(id)
        val old = compressedDraft(id, 2)
        val latest = compressedDraft(id, 3)
        assertTrue(runCatching { core.applyHistoryCompression(old, "旧预览", false) }.exceptionOrNull() is StError.Conflict)
        assertEquals(latest, core.latestHistoryCompression(id))
        fake.charsPerSecond = 20.0
        val job = core.startHistoryCompression(core.previewHistoryCompression(id, 2))
        while (fake.requests.size < 3) delay(5)
        core.editMemory(shared, "另一会话刚写入", core.getMemory(shared)?.version)
        assertEquals(TaskStatus.FAILED, awaitTask(job.id).status)
        assertEquals("另一会话刚写入", core.getMemory(id)?.content)
        assertTrue(runCatching { core.applyHistoryCompression(latest, "先前预览") }.exceptionOrNull() is StError.Conflict)
        assertEquals(before, messages(id))
        assertEquals(2, core.listChats().size)
    }

    @Test fun compressionBranchWithNoTailKeepsItsOriginAndDropsOnlyObsoleteCoverage() = drive {
        val id = oldHistory().id
        core.editMemory(id, "记忆仍在", null)
        val original = messages(id)
        val last = original.last().selected!!.id
        core.setContextBoundary(id, original.last().id)
        val source = core.getChat(id)
        core.saveChat(source.copy(overrides = source.overrides.copy(
            contextStartKeepBeforeMessages = 3, lastAutoMemorySummaryAfterMessageId = last,
            lastStateMaintenanceAfterMessageId = last)))
        val draft = compressedDraft(id, 0)
        val child = core.applyHistoryCompression(draft, "只剩摘要")
        assertEquals(last, child.forkedFromMessageId)
        assertEquals(original.size, child.forkedFromMessageIndex)
        assertNull(child.overrides.contextStartMessageId)
        assertNull(child.overrides.contextStartKeepBeforeMessages)
        assertNull(child.overrides.lastAutoMemorySummaryAfterMessageId)
        assertNull(child.overrides.lastStateMaintenanceAfterMessageId)
        assertNull(core.getMemory(child.id)?.anchorMessageId)
        assertEquals("记忆仍在", core.getMemory(child.id)?.content)
        assertEquals("【历史摘要】\n只剩摘要", messages(child.id).single().selected!!.content)
        assertEquals(original, messages(id))
        assertEquals(3, core.getChat(id).overrides.contextStartKeepBeforeMessages)
    }

    @Test fun compressionBranchIsAnIndependentSnapshotAndKeepsAllRecentVersions() = drive {
        val a = oldHistory()
        val id = a.id
        core.editMemory(id, "彼此不知道对方的名字", null)
        val shared = newChat()
        val oldStory = core.getScenario(core.getChat(id).overrides.scenarioId!!)
        val latest = messages(id).last()
        val file = core.importChatAttachment(id, "凭据".toByteArray(), "凭据.txt", "text/plain")
        core.addCandidate(latest.id, MessageCandidate("alt-kept", ChatRole.user, "留在分支的另一版",
            attachments = listOf(file), createdAt = at), select = false)
        val before = messages(id)
        val draft = compressedDraft(id, 2)
        assertEquals(4, draft.plan.replaced)
        assertEquals(2, draft.plan.kept)
        assertEquals(before, messages(id))
        assertEquals(oldStory, core.getScenario(oldStory.id))
        assertEquals(2, core.listChats().size)
        val branch = core.applyHistoryCompression(draft, "他们交换了几封信。", title = "只留最近两条")
        val after = messages(branch.id)
        assertEquals("只留最近两条", branch.title)
        assertEquals(id, branch.forkedFromChatId)
        assertEquals(3, after.size)
        assertEquals("【历史摘要】\n他们交换了几封信。", after.first().selected?.content)
        assertEquals(after.first().id, after[1].parentNodeId)
        assertEquals(after[1].id, after.last().parentNodeId)
        assertEquals(before.takeLast(2).map { it.candidates.map { c -> c.content } },
            after.takeLast(2).map { it.candidates.map { c -> c.content } })
        assertEquals(file.id, after.last().candidates.last().attachments.single().id)
        assertEquals(before, messages(id))
        assertNotEquals(oldStory.id, branch.overrides.scenarioId)
        assertEquals(oldStory.content, core.getMemory(branch.id)?.content)
        core.editMemory(branch.id, "另一条线", core.getMemory(branch.id)?.version)
        assertEquals(oldStory, core.getScenario(oldStory.id))
        assertEquals(oldStory.content, core.getMemory(shared.id)?.content)
        assertEquals(branch.id, core.latestHistoryCompression(id)?.appliedChatId)
        assertTrue(runCatching { core.applyHistoryCompression(draft, "再次压缩") }.exceptionOrNull() is StError.Conflict)
        assertEquals(3, core.listChats().size)
    }

    @Test fun compressionInPlaceReplacesOnlyReviewedPrefixAndKeepsStoryAndComposer() = drive {
        val id = oldHistory().id
        val summary = awaitTask(core.startMemorySummary(id).id)
        assertEquals(TaskStatus.SUCCEEDED, summary.status)
        val story = core.getScenario(core.getChat(id).overrides.scenarioId!!)
        val another = newChat()
        val old = messages(id)
        val chat = core.getChat(id)
        core.saveChat(chat.copy(overrides = chat.overrides.copy(contextStartMessageId = old[1].id,
            contextStartKeepBeforeMessages = 1)))
        val input = ChatDraft(ComposerValue("下一封信"))
        core.saveChatDraft(core.openChatDraft(id), 1, input)
        val draft = compressedDraft(id, 0)
        assertEquals(old, messages(id))
        assertTrue(runCatching { core.applyHistoryCompression(draft, "  ", false) }.isFailure)
        assertEquals(old, messages(id))
        val applied = core.applyHistoryCompression(draft, "重新开始", false)
        assertEquals(id, applied.id)
        assertEquals(listOf("【历史摘要】\n重新开始"), texts(id))
        assertNull(applied.overrides.contextStartMessageId)
        assertNull(applied.overrides.lastAutoMemorySummaryAfterMessageId)
        assertNull(core.getMemory(id)?.anchorMessageId)
        assertEquals(story, core.getScenario(story.id))
        assertEquals(story.content, core.getMemory(another.id)?.content)
        assertEquals(input, core.openChatDraft(id).initial)
        assertEquals(TaskStatus.SUCCEEDED, send(id, "后续").status)
        assertEquals(3, messages(id).size)
    }

    @Test fun compressionStalePlanOrChangedAlternateNeverDeletesAndNeverCreatesABranch() = drive {
        val id = oldHistory().id
        val initial = core.previewHistoryCompression(id, 3)
        core.addCandidate(messages(id).first().id, MessageCandidate("alt", ChatRole.assistant, "另一开场", createdAt = at), false)
        assertTrue(runCatching { core.startHistoryCompression(initial) }.exceptionOrNull() is StError.Conflict)
        val draft = compressedDraft(id, 3)
        assertEquals(1, draft.plan.alternativeCount)
        core.addCandidate(messages(id).first().id, MessageCandidate("other", ChatRole.assistant, "保留", createdAt = at), false)
        val changed = messages(id)
        for (branch in listOf(false, true)) {
            assertTrue(runCatching { core.applyHistoryCompression(draft, "过期", branch) }.exceptionOrNull() is StError.Conflict)
            assertEquals(changed, messages(id))
            assertEquals(1, core.listChats().size)
        }
        assertNull(core.getMemory(id))
    }

    @Test fun compressionFailureAndStopLeaveOriginalRowsAndMemoryIntact() = drive {
        val id = oldHistory("fake-cut").id
        core.editMemory(id, "不可被改写", null)
        val before = messages(id)
        val memory = core.getMemory(id)
        val failure = awaitTask(core.startHistoryCompression(core.previewHistoryCompression(id, 1)).id)
        assertEquals(TaskStatus.FAILED, failure.status)
        val rejected = core.latestHistoryCompression(id)!!
        assertTrue(runCatching { core.applyHistoryCompression(rejected, "半段", false) }.isFailure)
        useModel(id, "fake-fast")
        fake.charsPerSecond = 1.0
        val job = core.startHistoryCompression(core.previewHistoryCompression(id, 1))
        core.stopTask(job.id)
        assertEquals(TaskStatus.STOPPED, awaitTask(job.id).status)
        assertEquals(before, messages(id))
        assertEquals(memory, core.getMemory(id))
        assertEquals(1, core.listChats().size)
    }

    private suspend fun extractLetters(id: String, numbers: String) {
        core.saveSessionContentRegexRules(id, listOf(
            ContentRegexRule("letters", pattern = "第 [$numbers] 封信", action = "extract"),
        ), emptyList())
    }

    @Test fun compressionProtectsPendingExtractionsEvenWhenScannedAfterPreview() = drive {
        val id = oldHistory().id
        extractLetters(id, "04")
        val before = messages(id)
        val draft = compressedDraft(id, 2)
        core.scanContentRegex(id)
        val pending = core.pendingContentRegex(id)
        assertEquals(listOf("第 0 封信", "第 4 封信"), pending.map { it.sourceText })
        val failure = runCatching { core.applyHistoryCompression(draft, "已写信", false) }.exceptionOrNull()
        assertTrue(failure is StError.Conflict)
        assertEquals(before, messages(id))
        assertEquals(pending, core.pendingContentRegex(id))
        assertNull(core.latestHistoryCompression(id)?.appliedChatId)

        val branch = core.applyHistoryCompression(draft, "第 0 封信")
        val retained = messages(branch.id).last()
        val copy = core.pendingContentRegex(branch.id).single()
        assertEquals(retained.id, copy.nodeId)
        assertEquals(retained.selected!!.id, copy.messageId)
        assertEquals(retained.orderIndex, copy.orderIndex)
        assertEquals("第 4 封信", copy.sourceText)
        core.scanContentRegex(branch.id)
        assertEquals(listOf(copy), core.pendingContentRegex(branch.id))
        assertEquals(pending, core.pendingContentRegex(id))
    }

    @Test fun compressionInPlaceDoesNotBlockRetainedOrObsoleteQueueItems() = drive {
        val id = oldHistory().id
        extractLetters(id, "04")
        core.scanContentRegex(id)
        val pending = core.pendingContentRegex(id)
        assertEquals(2, pending.size)
        core.addCandidate(pending.first().nodeId, MessageCandidate("changed", ChatRole.user, "换了一封", createdAt = at))
        val draft = compressedDraft(id, 2)
        core.applyHistoryCompression(draft, "第 0 封信", false)
        core.scanContentRegex(id)
        assertEquals(listOf(pending.last()), core.pendingContentRegex(id))
        assertNull(core.memoryStore.getRegexRecord(pending.first().messageId))
    }

    @Test fun compressionBranchDoesNotRequeueConsumedVersionsOrCheckpointText() = drive {
        val id = oldHistory().id
        core.deleteMessageNode(messages(id)[1].id) // Introduce a gap. Branch order indices are recomputed.
        extractLetters(id, "34")
        core.scanContentRegex(id)
        val consumed = core.pendingContentRegex(id).map {
            it.copy(queueStatus = "consumed", consumedByTaskId = "prior-task", revision = it.revision + 1)
        }
        assertEquals(2, consumed.size)
        consumed.forEach { core.memoryStore.saveRegex(it) }
        core.addCandidate(consumed.last().nodeId, MessageCandidate("alt-tail", ChatRole.user, "另一版本", createdAt = at))
        val branch = core.applyHistoryCompression(compressedDraft(id, 2), "第 3 封信")
        val tail = messages(branch.id).takeLast(2)
        core.selectCandidate(tail.last().id, 0)
        core.scanContentRegex(branch.id)
        assertTrue(core.pendingContentRegex(branch.id).isEmpty())
        tail.forEachIndexed { i, node ->
            val record = requireNotNull(core.getContentRegexRecord(branch.id, node.candidates.first().id))
            assertEquals("consumed", record.queueStatus)
            assertNull(record.consumedByTaskId)
            assertEquals(node.orderIndex, record.orderIndex)
            assertEquals(node.id, record.nodeId)
            assertEquals(consumed[i], core.memoryStore.getRegexRecord(consumed[i].messageId))
        }
    }

    @Test fun compressionKeepsToolGroupsTogetherAndRejectsInvalidBoundaries() = drive {
        val id = oldHistory().id
        core.appendMessage(id, MessageCandidate("call", ChatRole.assistant, "", toolCallsJson = """[{"id":"t"}]""", createdAt = at))
        core.appendMessage(id, MessageCandidate("tool", ChatRole.tool, "记录", toolCallId = "t", createdAt = at))
        core.appendMessage(id, MessageCandidate("final", ChatRole.assistant, "答复", createdAt = at))
        for (keep in listOf(1, 2, 3)) {
            val plan = core.previewHistoryCompression(id, keep)
            assertEquals(3, plan.kept)
            assertEquals(6, plan.replaced)
        }
        for (keep in listOf(-1, 8, 9, 10)) assertTrue(runCatching { core.previewHistoryCompression(id, keep) }.isFailure)
        val old = messages(id)
        val draft = compressedDraft(id, 1)
        val applied = core.applyHistoryCompression(draft, "保留完整工具轮次", false)
        val result = messages(applied.id)
        assertEquals(old.takeLast(3), result.takeLast(3))
        assertEquals(4, result.size)
    }

    @Test fun autoSummaryWaitsForConsentAndProtectsTheMountedStory() = drive {
        val chat = newChat("fake-fast")
        val story = core.createAndMountScenario(chat.id, "北窗").overrides.scenarioId!!
        core.setAutoMemorySummary(chat.id, 1, silent = false)
        send(chat.id, "写信")
        while (core.pendingMemorySummary(chat.id) == null) delay(15)
        val job = core.readScenarioState(chat.id).job!!
        assertEquals(TaskStatus.AWAITING_APPROVAL, job.status)
        assertEquals(1, fake.requests.size)
        assertTrue(runCatching { core.mountScenario(chat.id, null) }.exceptionOrNull() is StError.Conflict)
        assertTrue(runCatching { core.createAndMountScenario(chat.id, "不应残留") }.exceptionOrNull() is StError.Conflict)
        assertEquals(listOf(story), core.listScenarios(HERO).map { it.id })
        assertTrue(runCatching { core.deleteScenario(story) }.exceptionOrNull() is StError.Conflict)
        assertTrue(runCatching { core.setAutoMemorySummary(chat.id, null, false) }.exceptionOrNull() is StError.Conflict)
        core.dismissMemorySummary(job.id)
        assertEquals(2, core.getChat(chat.id).overrides.autoMemorySummaryNextAskTier)
        val disabled = core.setAutoMemorySummary(chat.id, null, silent = true)
        assertFalse(disabled.overrides.autoMemorySummarySilent)
        assertEquals(1, disabled.overrides.autoMemorySummaryNextAskTier)
        assertNull(disabled.overrides.autoMemorySummaryEveryN)
        assertTrue(core.getScenario(story).content.isEmpty())
        assertEquals(1, fake.requests.size)
    }

    @Test fun firstSummaryAttachesItsStoryAndOnlyThatStoryOwnsTheCoverage() = drive {
        val chat = newChat("fake-fast")
        send(chat.id, "那天我们相约在松树下。")
        val done = awaitTask(core.startMemorySummary(chat.id).id)
        assertEquals(done.errorMessage, TaskStatus.SUCCEEDED, done.status)
        val story = core.listScenarios(HERO).single()
        assertEquals(story.id, core.getChat(chat.id).overrides.scenarioId)
        val saved = core.getMemory(chat.id)!!
        assertTrue(saved.content.isNotBlank())
        assertEquals(story.content, saved.content)
        assertNotNull(saved.anchorMessageId)
        core.mountScenario(chat.id, story.id)
        assertEquals(saved.anchorMessageId, core.getMemory(chat.id)?.anchorMessageId)
        val other = core.createScenario(HERO, "平行线", "另一段往事")
        core.mountScenario(chat.id, other.id)
        assertNull(core.getChat(chat.id).overrides.lastAutoMemorySummaryAfterMessageId)
        assertNull(core.getMemory(chat.id)?.anchorMessageId)
        assertEquals("另一段往事", core.getMemory(chat.id)?.content)
        assertEquals(story.content, core.getScenario(story.id).content)
    }

    @Test fun forkHasNoFutureKnowledgeAndWholeBranchHasIndependentMemory() = drive {
        val chat = newChat("fake-fast")
        send(chat.id, "去看雪。")
        core.editMemory(chat.id, "雪地相遇", null)
        val fork = core.forkChat(chat.id, messages(chat.id)[1].selected!!.id)
        assertNull(core.getChat(fork.id).overrides.scenarioId)
        assertNull(core.getMemory(fork.id))
        val branch = core.branchChat(chat.id)
        assertEquals("雪地相遇", core.getMemory(branch.id)?.content)
        assertNotEquals(core.getChat(chat.id).overrides.scenarioId, branch.overrides.scenarioId)
        core.editMemory(branch.id, "只属于分支", null)
        assertEquals("雪地相遇", core.getMemory(chat.id)?.content)
    }

    @Test fun storyChangesAreAtomicAndAnOldEditorCannotOverwriteAnotherStory() = drive {
        val a = newChat("fake-fast")
        val one = core.createAndMountScenario(a.id, "去年").overrides.scenarioId!!
        core.editScenarioMemory(a.id, "旧街", 0, one)
        val before = core.readScenarioState(a.id)
        val two = core.createAndMountScenario(a.id, "今年").overrides.scenarioId!!
        core.editScenarioMemory(a.id, "新街", 0, two)
        val version = before.memory!!.version
        assertEquals(version, core.getMemory(a.id)?.version)
        assertTrue(runCatching { core.editScenarioMemory(a.id, "串线", version, one) }.exceptionOrNull() is StError.Conflict)
        assertTrue(runCatching { core.saveChat(before.chat) }.exceptionOrNull() is StError.Conflict)
        assertEquals("新街", core.getScenario(two).content)
        assertEquals("旧街", core.getScenario(one).content)
        core.saveCharacter(CharacterCard("other", "别人", createdAt = at, updatedAt = at))
        val foreign = core.createScenario("other", "别处", "无关")
        assertTrue(runCatching { core.mountScenario(a.id, foreign.id) }.exceptionOrNull() is StError.Validation)
        assertEquals(two, core.readScenarioState(a.id).scenario?.id)
        core.deleteChat(a.id)
        assertEquals(2, core.listScenarios(HERO).size)
        core.deleteCharacter(HERO, core.getCharacter(HERO).updatedAt)
        assertTrue(core.listScenarios(HERO).isEmpty())
        assertEquals(foreign, core.getScenario(foreign.id))
    }

    // Default Robolectric libcore stubs on Windows silently skip Os.rename.
    @org.robolectric.annotation.Implements(android.system.Os::class)
    class PublishFiles {
        companion object {
            @JvmStatic @org.robolectric.annotation.Implementation
            fun rename(oldPath: String, newPath: String) {
                java.nio.file.Files.move(java.io.File(oldPath).toPath(), java.io.File(newPath).toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    @Config(shadows = [PublishFiles::class])
    @Test fun storyFollowsMemorySelectionInPartialBackups() = drive {
        val chat = newChat("fake-fast")
        core.editMemory(chat.id, "只收进记忆备份的情节", null)
        val file = core.paths.backups.resolve("partial.zip")
        val db = AppDatabase.get(RuntimeEnvironment.getApplication())
        db.imports().upsertBlob(com.simpletavern.core.data.db.SourceBlobEntity(
            "other", "example", "data", "{}", at))
        suspend fun sources(options: BackupOptions): String {
            core.exportBackup(file, options, overwrite = true)
            core.preflightNativeBackup(file)
            return java.util.zip.ZipFile(file).use { zip ->
                zip.getInputStream(zip.getEntry("database/source_blobs.jsonl")).bufferedReader().use { it.readText() }
            }
        }
        try {
            val history = sources(BackupOptions(includeMemory = false))
            assertTrue(history.contains("example"))
            assertFalse(history.contains("只收进记忆备份的情节"))
            val memory = sources(BackupOptions(includeDatabase = false, includeConfig = false,
                includeAttachments = false, includeSandboxUserFiles = false))
            assertTrue(memory.contains("只收进记忆备份的情节"))
            assertFalse(memory.contains("example"))
        } finally {
            file.delete()
        }
    }

    @Config(shadows = [PublishFiles::class])
    @Test fun worldBookBackupRestoresImportedRulesBindingsModelLimitsAndIndependentStory() = drive {
        val app = RuntimeEnvironment.getApplication()
        val source = app.cacheDir.resolve("book-test.json")
        val file = core.paths.backups.resolve("worldbook-restore.zip")
        try {
            source.writeText("""{"name":"航海记录","entries":{"3":{"comment":"航标","key":["灯塔"],"content":"白色的灯光。","position":4,"depth":2},"5":{"comment":"旧港","constant":true,"content":"港口常有风。"}}}""")
            val imported = core.importWorldBook(source).worldBook
            assertFalse(imported.globalActive)
            val revised = core.commitWorldBook(imported, imported.copy(name = "夜班记录", entries = imported.entries.reversed()))
            val global = core.commitWorldBook(null, WorldBook("wide", "全局", globalActive = true, createdAt = at, updatedAt = at))
            core.saveWorldBookScanDepth(core.worldBookScanDepth(), 9)
            core.saveCharacter(core.getCharacter(HERO).copy(attachedWorldBookIds = listOf(revised.id)))
            val chat = newChat("fake-fast")
            val scenario = core.createAndMountScenario(chat.id, "海边").overrides.scenarioId!!
            core.editScenarioMemory(chat.id, "潮水涨到第三级台阶。", 0, scenario)
            val snapshot = core.readSessionBooks(chat.id)
            val order = snapshot.initial.copy(mode = "session", attachments = listOf(WorldBookAttachment(revised.id, 7, 3)),
                exclusions = listOf(global.id))
            val changed = core.saveSessionBooks(snapshot, order).chat
            val saved = core.saveSessionContext(changed, "写一封信", true, "append", 4096, null, null,
                SessionGenerationSettings(0.35, 0.87, 500, 19))
            core.exportBackup(file, BackupOptions(), overwrite = true)
            core.deleteWorldBook(core.previewWorldBookDeletion(revised))
            core.saveWorldBookScanDepth(9, 1)
            core.deleteScenario(scenario)
            core.saveChat(core.getChat(chat.id).let { it.copy(overrides = it.overrides.copy(paramsJson = null)) })
            val manifest = core.preflightNativeBackup(file).manifest
            val db = AppDatabase.get(app)
            NativeDatabaseRestorePlan.prepare(db, file, manifest, app.cacheDir.resolve("books-rows.db")).use {
                it.commit("6".repeat(32), NativeRestoreMode.REPLACE_INCLUDED) { rows -> assertTrue(rows > 0) }
            }
            assertEquals(revised, core.getWorldBook(revised.id))
            assertEquals(9, core.worldBookScanDepth())
            assertEquals(listOf(revised.id), core.getCharacter(HERO).attachedWorldBookIds)
            assertEquals(order, core.readSessionBooks(chat.id).initial)
            assertEquals(saved.overrides, core.getChat(chat.id).overrides)
            assertEquals(listOf(revised), core.activeWorldBooks(chat.id))
            assertEquals("潮水涨到第三级台阶。", core.getMemory(chat.id)?.content)
            assertTrue(fake.requests.isEmpty())
        } finally {
            source.delete()
            file.delete()
        }
    }

    @Config(shadows = [PublishFiles::class])
    @Test fun storyBackupRoundTrip() = drive {
        val a = newChat("fake-fast")
        val story = core.createAndMountScenario(a.id, "故乡").overrides.scenarioId!!
        core.editScenarioMemory(a.id, "推开家门。", 0, story)
        val b = newChat("fake-fast")
        val snapshot = core.readScenarioState(b.id)
        assertEquals(2, snapshot.sharing)
        val draftSession = core.openChatDraft(a.id)
        val local = ChatDraft(ComposerValue("这句话还没发出去"))
        core.saveChatDraft(draftSession, 1, local)
        val file = core.paths.backups.resolve("s.zip")
        try {
            core.exportBackup(file, BackupOptions(), overwrite = true)
            java.util.zip.ZipFile(file).use { zip ->
                val rows = zip.getInputStream(zip.getEntry("database/source_blobs.jsonl")).bufferedReader().use { it.readText() }
                assertFalse(rows.contains(local.current.text))
                assertFalse(rows.contains("local:composer"))
            }
            core.deleteScenario(story)
            assertNull(core.readScenarioState(a.id).memory)
            // Exercise archive validation and real row restoration. The OS inode / fsync
            // journal for publishing attachment files needs an Android file system.
            val manifest = core.preflightNativeBackup(file).manifest
            val app = RuntimeEnvironment.getApplication()
            val stage = app.cacheDir.resolve("scenario-rows.db")
            NativeDatabaseRestorePlan.prepare(AppDatabase.get(app), file, manifest, stage).use {
                it.commit("2".repeat(32), NativeRestoreMode.REPLACE_INCLUDED) { rows -> assertTrue(rows > 0) }
            }
            assertEquals(local, core.openChatDraft(a.id).initial)
            assertEquals(snapshot.scenario, core.readScenarioState(a.id).scenario)
            assertEquals(snapshot.memory, core.getMemory(b.id))
            assertEquals(2, core.readScenarioState(b.id).sharing)
        } finally {
            file.delete()
        }
    }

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

    private suspend fun questionChat(model: String, limit: Int? = null, maxTurns: Int? = null): ChatSession {
        val gemini = model.startsWith("gemini")
        val preset = core.getPreset(PRESET)
        val config = JSONObject(preset.configJson).put("model", model).put("models", JSONArray().put(model))
            .put("protocol", if (gemini) "gemini_generate_content" else "openai_compatible_chat")
            .put("replayReasoningContent", !gemini)
        core.savePreset(preset.copy(configJson = config.toString()))
        if (limit != null || maxTurns != null) {
            val settings = JSONObject("""{"presetId":"$PRESET","localTools":[{"type":"ask_user"}]}""")
            limit?.let { settings.put("maxToolsPerTurn", it) }
            maxTurns?.let { settings.put("maxToolTurns", it) }
            core.saveAssistantConfig(AssistantConfig("questions", settings.toString(), at))
            return core.createAssistantChat(AssistantChatBinding("questions"))
        }
        core.saveCharacterSettings(HERO, CharacterSettings(localTools = listOf("ask_user")))
        return newChat(model)
    }

    // Deliberately reuse both tool and question names. Only the call identity (or native order) differentiates them.
    private fun questionArgs(index: Int) = """{"questions":[{"id":"q","question":"问题$index","selection_type":"text"}]}"""

    private suspend fun nextQuestion(chatId: String, index: Int): String {
        val request = waitForQuestion(chatId)
        assertEquals("问题$index", core.getUserQuestion(request.id).questions.single().question)
        return request.id
    }

    private suspend fun answerQuestion(chatId: String, index: Int, answer: String) {
        core.submitUserAnswers(nextQuestion(chatId, index), mapOf("q" to UserQuestionAnswer(text = answer)))
    }

    private fun enqueueDeepSeekCalls(vararg ids: String, reasoning: String = "先确认") {
        fun fragments(start: Boolean): JSONArray = JSONArray().apply {
            for (i in (if (start) ids.indices else ids.indices.reversed())) {
                val args = questionArgs(i)
                val fn = JSONObject().put("arguments", if (start) args.take(12) else args.drop(12))
                put(JSONObject().put("index", i).put("function", fn).apply {
                    if (start) {
                        put("id", ids[i]); put("type", "function")
                        fn.put("name", "ask_user")
                    }
                })
            }
        }
        fake.enqueueStream(
            """{"choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":${JSONObject.quote(reasoning)}}}]}""",
            """{"choices":[{"index":0,"delta":{"tool_calls":${fragments(true)}}}]}""",
            """{"choices":[{"index":0,"delta":{"tool_calls":${fragments(false)}},"finish_reason":"tool_calls"}]}""",
            "[DONE]")
    }

    @Test fun batchDeepSeekAnswersRejectsAndLimitsByCallIdInOneExchange() = drive {
        val chat = questionChat("deepseek-flash", limit = 2)
        val ids = listOf("call_a", "call_b", "call_c")
        enqueueDeepSeekCalls(*ids.toTypedArray())
        val task = core.startAssistantGeneration(chat.id, "依次确认")
        core.reject(nextQuestion(chat.id, 0))
        answerQuestion(chat.id, 1, "第二项同意")
        val done = awaitTask(task.id)
        assertEquals(done.errorMessage, TaskStatus.SUCCEEDED, done.status)
        assertTrue(core.pendingApprovals(chat.id).isEmpty())
        assertEquals(2, fake.requests.size)
        val sent = fake.requests.last().messages
        val head = sent.getJSONObject(sent.length() - 4)
        assertEquals("先确认", head.getString("reasoning_content"))
        assertEquals(ids, ids.indices.map { head.getJSONArray("tool_calls").getJSONObject(it).getString("id") })
        val results = ids.indices.map { sent.getJSONObject(sent.length() - 3 + it) }
        assertEquals(ids, results.map { it.getString("tool_call_id") })
        val saved = messages(chat.id).mapNotNull { it.selected }.filter { it.role == ChatRole.tool }
        assertEquals(ids, saved.map { it.toolCallId })
        assertEquals(saved.map { it.content }, results.map { it.getString("content") })
        assertTrue(JSONObject(saved[0].content).getBoolean("rejected"))
        assertEquals("第二项同意", JSONObject(saved[1].content).getString("q"))
        assertEquals("LIMIT_EXCEEDED", JSONObject(saved[2].content).getString("code"))
        assertTrue(JSONObject(saved[2].toolRecordJson!!).getBoolean("skipped"))
    }

    @Test fun batchDeepSeekKeepsExplicitEmptyReasoningOnContinuationAndReplay() = drive {
        val chat = questionChat("deepseek-flash")
        enqueueDeepSeekCalls("empty", reasoning = "")
        val task = core.startGeneration(chat.id, "确认")
        answerQuestion(chat.id, 0, "同意")
        val done = awaitTask(task.id)
        assertEquals(done.errorMessage, TaskStatus.SUCCEEDED, done.status)
        val turn = messages(chat.id).mapNotNull { it.selected }.single { it.toolCallsJson != null }
        assertEquals("", turn.reasoningContent)
        assertNull(turn.reasoningDurationSec)
        send(chat.id, "继续")
        assertEquals(3, fake.requests.size)
        for (request in fake.requests.drop(1)) {
            val sent = request.messages
            val assistant = (0 until sent.length()).map { sent.getJSONObject(it) }.single { it.has("tool_calls") }
            assertEquals("", assistant.getString("reasoning_content"))
        }
    }

    @Test fun batchDeepSeekRejectsDuplicateIdsBeforeStartingAnyTool() = drive {
        val chat = questionChat("deepseek-flash")
        enqueueDeepSeekCalls("repeat", "repeat")
        assertEquals(TaskStatus.FAILED, awaitTask(core.startGeneration(chat.id, "不要重复调用").id).status)
        assertEquals(1, fake.requests.size)
        assertTrue(core.pendingApprovals(chat.id).isEmpty())
        assertFalse(messages(chat.id).any { it.selected?.role == ChatRole.tool })
    }

    private fun geminiFrame(parts: String, stop: Boolean = false): String {
        val finish = if (stop) ""","finishReason":"STOP"""" else ""
        return """{"candidates":[{"index":0,"content":{"role":"model","parts":[$parts]}$finish}]}"""
    }

    private fun enqueueGeminiCalls() {
        fake.enqueueStream(
            geminiFrame("""{"text":"有两个问题。"}"""),
            geminiFrame("""{"functionCall":{"name":"ask_user","args":${questionArgs(0)}},"thoughtSignature":"c2ln"}"""),
            geminiFrame("""{"functionCall":{"name":"ask_user","args":${questionArgs(1)}}}""", stop = true))
        fake.enqueueStream(geminiFrame("""{"text":"收到。"}""", stop = true))
    }

    @Test fun batchGeminiPreservesSignatureOrderAndIdlessCallsAcrossHistory() = drive {
        val chat = questionChat("gemini-3-flash-preview")
        enqueueGeminiCalls()
        val task = core.startGeneration(chat.id, "依次确认")
        answerQuestion(chat.id, 0, "第一项")
        answerQuestion(chat.id, 1, "第二项")
        val done = awaitTask(task.id)
        assertEquals(done.errorMessage, TaskStatus.SUCCEEDED, done.status)
        val history = messages(chat.id).mapNotNull { it.selected }
        val turn = history.single { it.toolCallsJson != null }
        assertNull(turn.reasoningContent)
        val calls = JSONArray(turn.toolCallsJson!!)
        val ids = (0 until calls.length()).map { calls.getJSONObject(it).getString("id") }
        assertEquals(2, ids.distinct().size)
        assertEquals(ids, history.filter { it.role == ChatRole.tool }.map { it.toolCallId })

        fake.enqueueStream(geminiFrame("""{"text":"继续。"}""", stop = true))
        send(chat.id, "继续")
        assertEquals(3, fake.requests.size)
        for (request in fake.requests.drop(1)) {
            val contents = request.body.getJSONArray("contents")
            val groups = (0 until contents.length()).map { contents.getJSONObject(it).getJSONArray("parts") }
            val callParts = groups.single { parts -> (0 until parts.length()).any { parts.getJSONObject(it).has("functionCall") } }
            assertEquals("c2ln", callParts.getJSONObject(1).getString("thoughtSignature"))
            val results = groups.single { it.getJSONObject(0).has("functionResponse") }
            assertEquals(2, results.length())
            for (i in ids.indices) {
                val result = results.getJSONObject(i).getJSONObject("functionResponse")
                assertFalse(result.has("id"))
                assertEquals("ask_user", result.getString("name"))
                assertEquals(listOf("第一项", "第二项")[i], result.getJSONObject("response").getString("q"))
            }
        }
    }

    @Test fun batchGeminiReturnsPendingSignedPartsBeforeProjectingCompletedHistory() = drive {
        val chat = questionChat("gemini-3-flash-preview")
        core.saveSessionContentRegexRules(chat.id, listOf(ContentRegexRule("questions", pattern = "有两个问题",
            action = "replace", replacement = "已询问", roles = setOf(ChatRole.assistant), skipOpeningMessage = false)),
            emptyList())
        enqueueGeminiCalls()
        val task = core.startGeneration(chat.id, "准备")
        answerQuestion(chat.id, 0, "第一项")
        answerQuestion(chat.id, 1, "第二项")
        val done = awaitTask(task.id)
        assertEquals(done.errorMessage, TaskStatus.SUCCEEDED, done.status)
        val contents = fake.requests[1].body.getJSONArray("contents")
        val parts = contents.getJSONObject(contents.length() - 2).getJSONArray("parts")
        assertEquals("有两个问题。", parts.getJSONObject(0).getString("text"))
        assertEquals("c2ln", parts.getJSONObject(1).getString("thoughtSignature"))
        val responses = contents.getJSONObject(contents.length() - 1).getJSONArray("parts")
        assertEquals(2, responses.length())
        for (i in 0..1) {
            assertTrue(parts.getJSONObject(i + 1).has("functionCall"))
            val result = responses.getJSONObject(i).getJSONObject("functionResponse")
            assertFalse(result.has("id"))
            assertEquals(listOf("第一项", "第二项")[i], result.getJSONObject("response").getString("q"))
        }
        fake.enqueueStream(geminiFrame("""{"text":"继续。"}""", stop = true))
        send(chat.id, "继续")
        val history = fake.requests.last().body.getJSONArray("contents").toString()
        assertTrue(history.contains("已询问。"))
        assertFalse(history.contains("有两个问题"))
        assertFalse(history.contains("thoughtSignature"))
        assertEquals("有两个问题。", messages(chat.id).mapNotNull { it.selected }.single { it.toolCallsJson != null }.content)
    }

    @Test fun batchGeminiRoundLimitRetainsTheRequestWithoutReplayingUnansweredCalls() = drive {
        val chat = questionChat("gemini-3-flash-preview", maxTurns = 1)
        enqueueGeminiCalls()
        val task = core.startAssistantGeneration(chat.id, "依次确认")
        val failed = awaitTask(task.id)
        assertEquals(TaskStatus.FAILED, failed.status)
        assertEquals("tool round limit reached", failed.errorMessage)
        assertTrue(core.pendingApprovals(chat.id).isEmpty())
        val history = messages(chat.id).mapNotNull { it.selected }
        assertFalse(history.any { it.role == ChatRole.tool })
        val turn = history.single { it.role == ChatRole.assistant }
        assertEquals(2, JSONArray(turn.toolCallsJson!!).length())
        val next = awaitTask(core.startAssistantGeneration(chat.id, "换个话题").id)
        assertEquals(next.errorMessage, TaskStatus.SUCCEEDED, next.status)
        assertEquals(2, fake.requests.size)
        val contents = fake.requests.last().body.getJSONArray("contents").toString()
        assertTrue(contents, contents.contains("有两个问题。"))
        assertFalse(contents, contents.contains("functionCall"))
    }

    @Test fun batchGeminiStopDuringSecondQuestionKeepsFirstResultButDoesNotReplayAnIncompleteGroup() = drive {
        val chat = questionChat("gemini-3-flash-preview")
        enqueueGeminiCalls()
        val task = core.startGeneration(chat.id, "依次确认")
        answerQuestion(chat.id, 0, "仅留本地")
        val second = nextQuestion(chat.id, 1)
        assertEquals(TaskStatus.STOPPED, core.stopTask(task.id).status)
        assertTrue(core.pendingApprovals(chat.id).isEmpty())
        assertEquals(ApprovalDecision.EXPIRED, core.approvals.get(second)?.status)
        assertEquals(1, fake.requests.size)
        val first = messages(chat.id).mapNotNull { it.selected }.single { it.role == ChatRole.tool }
        assertEquals("仅留本地", JSONObject(first.content).getString("q"))
        send(chat.id, "换个话题")
        assertEquals(2, fake.requests.size)
        val contents = fake.requests.last().body.getJSONArray("contents").toString()
        assertTrue(contents, contents.contains("有两个问题。"))
        assertFalse(contents, listOf("functionCall", "functionResponse", "仅留本地", "thoughtSignature").any { it in contents })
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

    private val markedPersona = UserPersona("player", "周掌柜", "不应出现在纯 AI 中的身份描述",
        avatarRelativePath = "player-old.png", createdAt = at, updatedAt = at)

    private suspend fun deliverPureAiDraft(chat: ChatSession): MessageCandidate {
        val file = core.importChatAttachment(chat.id, "附件里的灯笼".toByteArray(), "线索.txt", "text/plain")
        val lease = core.openChatDraft(chat.id)
        val pending = DraftDelivery("pure-input", ComposerValue("  让故事进入雨夜  ", files = listOf(file)))
        val next = ComposerValue("下一段旁白")
        core.saveChatDraft(lease, 1, ChatDraft(current = next, pending = pending))
        val before = fake.requests.size
        val text = pending.value.text.trim()
        val task = if (chat.isGroup) core.startGroupGeneration(chat.id, text,
            attachmentIds = listOf(file.id), draftToken = pending.token)
        else core.startGeneration(chat.id, text, attachmentIds = listOf(file.id), draftToken = pending.token)
        val done = awaitTask(task.id)
        assertEquals(done.errorMessage, TaskStatus.SUCCEEDED, done.status)
        val saved = messages(chat.id).mapNotNull { it.selected }.single { it.content == text }
        assertEquals(ChatRole.system, saved.role)
        assertTrue(saved.isSystemInput)
        assertNull(saved.senderPersonaId)
        assertNull(saved.senderName)
        assertNull(saved.senderAvatar)
        assertEquals(file.id, saved.attachments.single().id)
        assertEquals(true, core.chatDraftDelivered(lease, pending.token))
        assertEquals(ChatDraft(current = next), core.openChatDraft(chat.id).initial)
        val requests = fake.requests.drop(before)
        assertEquals(if (chat.isGroup) 2 else 1, requests.size)
        for (request in requests) {
            val sent = request.messages
            assertFalse(sent.toString().contains(markedPersona.description))
            assertTrue((0 until sent.length()).any { index ->
                val message = sent.getJSONObject(index)
                message.optString("role") == "system" && message.optString("content").contains(text)
            })
            assertTrue(sent.toString().contains("附件里的灯笼"))
        }
        return saved
    }

    @Test fun pureAiSingleChatUsesSystemInputAndPreservesPriorSignatureAndFilesOnSwitch() = drive {
        core.savePersona(markedPersona)
        val chat = core.createChat(HERO, userPersonaId = markedPersona.id, pureAiMode = false, useOpeningMessage = false)
        useModel(chat.id, "fake-fast")
        val earlierFile = core.importChatAttachment(chat.id, "第一张字条".toByteArray(), "字条.txt", "text/plain")
        val initial = core.startGeneration(chat.id, "旧署名", attachmentIds = listOf(earlierFile.id))
        assertEquals(TaskStatus.SUCCEEDED, awaitTask(initial.id).status)
        assertTrue(fake.requests.last().messages.toString().contains(markedPersona.description))
        val earlier = messages(chat.id).first().selected!!
        assertEquals(markedPersona.name, earlier.senderName)
        assertEquals(markedPersona.avatarRelativePath, earlier.senderAvatar)
        val pure = core.setPureAiMode(core.getChat(chat.id), true)
        assertTrue(core.effectivePureAiMode(pure))
        val system = deliverPureAiDraft(pure)
        assertTrue(fake.requests.last().messages.toString().contains("第一张字条"))
        core.savePersona(markedPersona.copy(name = "新署名", avatarRelativePath = "player-new.png"))
        core.setPureAiMode(core.getChat(chat.id), false)
        send(chat.id, "新输入")
        val saved = messages(chat.id).mapNotNull { it.selected }
        assertEquals(earlier, saved.single { it.id == earlier.id })
        assertEquals(system, saved.single { it.id == system.id })
        assertEquals("新署名", saved.single { it.content == "新输入" }.senderName)
        assertTrue(fake.requests.last().messages.toString().contains("附件里的灯笼"))
        assertTrue(fake.requests.last().messages.toString().contains(markedPersona.description))
    }

    @Test fun pureAiGroupInputReachesEachMemberOnceAndRemainsSystemAfterReturningToAPersona() = drive {
        core.savePersona(markedPersona)
        val chat = pauseTestGroup(0)
        val setup = com.simpletavern.core.conversation.GroupSetup(chat.title, chat.memberIds, chat.memberSettings,
            delayMs = 0, personaId = markedPersona.id, presetId = PRESET)
        core.saveGroup(setup, chat)
        val previous = core.appendManualMessage(chat.id, ChatRole.user, "群聊中原来的发言", null).selected!!
        assertEquals(markedPersona.id, previous.senderPersonaId)
        val pure = core.saveGroup(setup.copy(pureAi = true), core.getChat(chat.id))
        val saved = deliverPureAiDraft(pure)
        core.saveGroup(setup, core.getChat(chat.id))
        val restored = messages(chat.id).mapNotNull { it.selected }
        assertEquals(previous, restored.first())
        assertEquals(saved, restored.single { it.id == saved.id })
        for (member in listOf(HERO, "guest")) {
            val context = core.buildContext(chat.id, member)
            assertTrue(context.messages.any { it.role == ChatRole.system && saved.content in it.content })
            assertEquals(listOf(saved.attachments.single().id), context.messages.flatMap { it.attachments }.map { it.id })
        }
    }

    @Test fun pureAiOnlyAnExplicitBooleanMarkerCanSendSystemInputFilesAlongsideOtherMetadata() = drive {
        val chat = newChat("fake-fast")
        val file = core.importChatAttachment(chat.id, "允许的文件".toByteArray(), "允许.txt", "text/plain")
        val hidden = core.importChatAttachment(chat.id, "系统消息内部文件".toByteArray(), "内部.txt", "text/plain")
        val input = MessageCandidate("input", ChatRole.system, "已增加其他元数据", attachments = listOf(file),
            extraJson = """{"source":"note", "pureAiInput": true, "version":2}""", createdAt = at)
        assertTrue(input.isSystemInput)
        assertFalse(input.copy(role = ChatRole.user).isSystemInput)
        for (raw in listOf(null, "{", "[]", """{"pureAiInput":"true"}""", """{"pureAiInput":false}""",
            """{"pureAiInput":1}""", """{"nested":{"pureAiInput":true}}""")) {
            assertFalse(input.copy(extraJson = raw).isSystemInput)
        }
        core.appendMessage(chat.id, input)
        core.appendMessage(chat.id, input.copy(id = "other", content = "普通系统消息", attachments = listOf(hidden),
            extraJson = """{"historyCheckpoint":true}"""))
        val context = core.buildContext(chat.id)
        assertEquals(listOf(file.id), context.messages.flatMap { it.attachments }.map { it.id })
        send(chat.id, "接着说")
        assertTrue(fake.requests.last().messages.toString().contains("允许的文件"))
        assertFalse(fake.requests.last().messages.toString().contains("系统消息内部文件"))
    }

    @Test fun pureAiManualGroupMemberIsValidatedAndSignedWithoutSchedulingGeneration() = drive {
        val chat = pauseTestGroup(0)
        core.saveCharacter(core.getCharacter("guest").copy(avatarRelativePath = "guest-old.png"))
        core.saveCharacter(CharacterCard("outside", "群外成员", createdAt = at, updatedAt = at))
        val group = core.saveGroup(com.simpletavern.core.conversation.GroupSetup(chat.title, chat.memberIds,
            pureAi = true, presetId = PRESET), chat)
        for (member in listOf(null, "outside", "deleted")) {
            val error = runCatching { core.appendManualMessage(group.id, ChatRole.assistant, "不能代发", member) }.exceptionOrNull()
            assertTrue(error is StError.Conflict)
        }
        val node = core.appendManualMessage(group.id, ChatRole.assistant, "我到了。", "guest")
        val spoken = node.selected!!
        assertEquals("guest", spoken.characterId)
        assertEquals("客人", spoken.senderName)
        assertEquals("guest-old.png", spoken.senderAvatar)
        assertNull(spoken.senderPersonaId)
        core.saveCharacter(core.getCharacter("guest").copy(name = "改名", avatarRelativePath = null))
        assertEquals(node, messages(group.id).single())
        assertTrue(core.buildContext(group.id, HERO).messages.any { "客人" in it.content && "我到了。" in it.content })
        assertTrue(core.tasks.activeGeneration(group.id).isEmpty())
        assertTrue(fake.requests.isEmpty())
    }

    private suspend fun pauseTestGroup(delayMs: Int, model: String = "fake-fast"): ChatSession {
        core.saveCharacter(CharacterCard("guest", "客人", createdAt = at, updatedAt = at))
        core.saveCharacter(CharacterCard("silent", "旁听", createdAt = at, updatedAt = at))
        val group = core.createChat(HERO, "轮次", isGroup = true, memberIds = listOf(HERO, "guest", "silent"),
            pureAiMode = false, useOpeningMessage = false)
        core.saveChat(group.copy(groupDelayMs = delayMs,
            memberSettings = mapOf("silent" to GroupMemberSettings(probability = 0.0))))
        useModel(group.id, model)
        return core.getChat(group.id)
    }

    private suspend fun waitForGroup(id: String, until: (GroupGenerationProgress) -> Boolean): GroupGenerationProgress =
        withTimeout(8_000) {
            var progress = core.getGroupGenerationProgress(id)
            while (!until(progress)) {
                val task = core.getTask(id)
                check(!task.status.isTerminal) { "Group ended unexpectedly: $task / $progress" }
                delay(10)
                progress = core.getGroupGenerationProgress(id)
            }
            progress
        }

    private suspend fun waitForQuestion(chatId: String) = withTimeout(8_000) {
        var pending = core.pendingApprovals(chatId)
        while (pending.isEmpty()) { delay(10); pending = core.pendingApprovals(chatId) }
        pending.single()
    }

    @Test fun groupPauseCompletesTheWholeSpeakingMemberIncludingInteractiveTools() = drive {
        core.saveCharacterSettings(HERO, CharacterSettings(localTools = listOf("ask_user")))
        val chat = pauseTestGroup(0, "fake-tool")
        val task = core.startGroupGeneration(chat.id, "随便问我点什么")
        val request = waitForQuestion(chat.id)
        val requested = core.pauseGroupGeneration(task.id)
        assertTrue(requested.pauseRequested)
        assertFalse(requested.paused)
        assertEquals(0, requested.currentTurnIndex)
        assertFalse(core.resumeGroupGeneration(task.id).pauseRequested)
        assertTrue(core.pauseGroupGeneration(task.id).pauseRequested)
        core.submitUserAnswers(request.id, mapOf("q1" to UserQuestionAnswer(listOf("包子")),
            "q2" to UserQuestionAnswer(text = "少放盐")))
        val parked = waitForGroup(task.id) { it.paused }
        assertFalse(parked.pauseRequested)
        assertNull(parked.currentTurnIndex)
        assertEquals(listOf(GroupTurnStatus.SUCCEEDED, GroupTurnStatus.QUEUED, GroupTurnStatus.SKIPPED),
            parked.turns.map { it.status })
        assertEquals(2, parked.turns.first().assistantMessageIds.size)
        assertTrue(texts(chat.id).last().contains("工具返回"))
        assertTrue(runCatching { core.startGroupGeneration(chat.id, "不应发送") }.exceptionOrNull() is StError.Conflict)
        delay(100)
        assertEquals(parked, core.getGroupGenerationProgress(task.id))
        assertEquals(2, fake.requests.size)
        assertFalse(core.resumeGroupGeneration(task.id).paused)
        assertEquals(TaskStatus.SUCCEEDED, awaitTask(task.id).status)
        assertEquals(3, fake.requests.size)
        assertEquals(1, messages(chat.id).count { it.selected?.role == ChatRole.user })
        assertEquals("guest", messages(chat.id).last().selected?.characterId)
    }

    @Test fun groupResumeDuringDelayUsesTheSampledOrderAndNeverStartsASecondWorker() = drive {
        val chat = pauseTestGroup(60_000)
        val options = GroupGenerationOptions(rounds = 2, memberIds = listOf("guest", "silent", HERO))
        val id = core.startGroupGeneration(chat.id, "按顺序来", options).id
        for (completed in 1..3) {
            waitForGroup(id) { p -> p.turns.count { it.status == GroupTurnStatus.SUCCEEDED } == completed }
            val paused = core.pauseGroupGeneration(id)
            assertTrue(paused.paused)
            assertEquals(paused, core.pauseGroupGeneration(id))
            assertEquals(completed, fake.requests.size)
            // Two simultaneous taps must wake the same worker, even if they race the member delay.
            val resumes = List(2) { async { runCatching { core.resumeGroupGeneration(id) } } }
            assertTrue(resumes.map { it.await() }.any { it.isSuccess })
        }
        assertEquals(TaskStatus.SUCCEEDED, withTimeout(8_000) { awaitTask(id) }.status)
        val progress = core.getGroupGenerationProgress(id)
        assertFalse(progress.paused || progress.pauseRequested)
        assertEquals(listOf(1, 2), progress.turns.filter { it.status == GroupTurnStatus.SKIPPED }.map { it.round })
        val turns = progress.turns.filter { it.status == GroupTurnStatus.SUCCEEDED }
        val expected = listOf("guest", HERO, "guest", HERO)
        assertEquals(expected, turns.map { it.characterId })
        assertEquals(expected, messages(chat.id).drop(1).map { it.selected?.characterId })
        assertEquals(turns.map { it.assistantMessageIds.single() }, messages(chat.id).drop(1).map { it.selected?.id })
        assertEquals(4, fake.requests.size)
        assertEquals(1, texts(chat.id).count { it == "按顺序来" })
    }

    @Test fun groupStopCancelsDelayAndParkedWaitAndRejectsCommandsForAnOldTask() = drive {
        val chat = pauseTestGroup(60_000)
        suspend fun waiting(): String {
            val id = core.startGroupGeneration(chat.id, "下一轮").id
            waitForGroup(id) { it.turns.first().status == GroupTurnStatus.SUCCEEDED }
            return id
        }
        val first = waiting()
        assertEquals(TaskStatus.STOPPED, withTimeout(5_000) { core.stopTask(first) }.status)
        val second = waiting()
        assertTrue(core.pauseGroupGeneration(second).paused)
        assertTrue(runCatching { core.pauseGroupGeneration(first) }.exceptionOrNull() is StError.Conflict)
        assertTrue(runCatching { core.resumeGroupGeneration(first) }.exceptionOrNull() is StError.Conflict)
        assertEquals(TaskStatus.STOPPED, core.stopTask(first).status)
        assertTrue(core.getGroupGenerationProgress(second).paused)
        assertEquals(TaskStatus.STOPPED, withTimeout(5_000) { core.stopTask(second) }.status)
        for (id in listOf(first, second)) {
            val p = core.getGroupGenerationProgress(id)
            assertFalse(p.pauseRequested || p.paused)
            assertNull(p.currentTurnIndex)
            assertEquals(listOf(GroupTurnStatus.SUCCEEDED, GroupTurnStatus.STOPPED, GroupTurnStatus.SKIPPED),
                p.turns.map { it.status })
        }
        val third = waiting()
        core.pauseGroupGeneration(third)
        core.conversation.signalHostInterruption(TaskTerminalReason.HOST_TIMEOUT)
        val interrupted = withTimeout(5_000) { awaitTask(third) }
        assertEquals(TaskStatus.INTERRUPTED, interrupted.status)
        assertEquals(TaskTerminalReason.HOST_TIMEOUT, interrupted.terminalReason)
        val progress = core.getGroupGenerationProgress(third)
        assertFalse(progress.paused || progress.pauseRequested)
        assertEquals(GroupTurnStatus.INTERRUPTED, progress.turns[1].status)
        assertTrue(core.tasks.activeGeneration(chat.id).isEmpty())
        assertEquals(3, fake.requests.size)
    }

    @Test fun groupStoppingWhileAnAnswerIsPendingDoesNotWakeAnotherChatsSchedule() = drive {
        core.saveCharacterSettings(HERO, CharacterSettings(localTools = listOf("ask_user")))
        val a = pauseTestGroup(0, "fake-tool")
        val b = pauseTestGroup(60_000)
        val first = core.startGroupGeneration(a.id, "等我回答")
        waitForQuestion(a.id)
        assertTrue(core.pauseGroupGeneration(first.id).pauseRequested)
        val second = core.startGroupGeneration(b.id, "稍后继续")
        waitForGroup(second.id) { it.turns.first().status == GroupTurnStatus.SUCCEEDED }
        val parked = core.pauseGroupGeneration(second.id)
        assertTrue(parked.paused)
        assertEquals(TaskStatus.STOPPED, withTimeout(5_000) { core.stopTask(first.id) }.status)
        assertTrue(core.pendingApprovals(a.id).isEmpty())
        assertFalse(core.getGroupGenerationProgress(first.id).pauseRequested)
        assertEquals(parked, core.getGroupGenerationProgress(second.id))
        core.resumeGroupGeneration(second.id)
        assertEquals(TaskStatus.SUCCEEDED, withTimeout(8_000) { awaitTask(second.id) }.status)
        assertEquals(3, fake.requests.size)
        assertTrue(core.tasks.activeGeneration(a.id).isEmpty())
        assertTrue(core.tasks.activeGeneration(b.id).isEmpty())
    }

    @Test fun nativeSearchKeepsEachRoundsSourcesOnItsOwnCandidateAndFinalEvent() = drive {
        val chat = questionChat("gemini-3-flash-preview")
        fun grounded(part: String, label: String) = """{"candidates":[{"index":0,"content":{"role":"model","parts":[$part]},
            "groundingMetadata":{"webSearchQueries":["$label"],"groundingChunks":[{"web":{"uri":"https://example.org/$label","title":"$label"}}]},
            "finishReason":"STOP"}]}""".replace("\n", "")
        fake.enqueueStream(grounded("""{"functionCall":{"name":"ask_user","args":${questionArgs(0)}}}""", "before"))
        fake.enqueueStream(grounded("""{"text":"查到了。"}""", "after"))
        val event = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            core.observeGeneration(chat.id).filterIsInstance<StreamEvent.Done>().first()
        }
        val task = core.startGeneration(chat.id, "查资料", webSearch = WebSearchOptions(enabled = true, source = "native", fetchEnabled = false))
        answerQuestion(chat.id, 0, "继续")
        val done = awaitTask(task.id)
        assertEquals(done.errorMessage, TaskStatus.SUCCEEDED, done.status)
        val stored = messages(chat.id).mapNotNull { it.selected }.mapNotNull {
            com.simpletavern.core.data.Jsonx.decodeOrNull<GenerationMetadata>(it.generationMetadataJson)
        }
        assertEquals(2, stored.size)
        assertTrue(stored.all { it.generationTaskId == task.id && it.webSearchMode == "native" })
        assertNotEquals(stored.first().requestId, stored.last().requestId)
        assertEquals(listOf("before", "after"), stored.map {
            JSONArray(it.search!!.metadataJson).getJSONObject(0).getJSONArray("webSearchQueries").getString(0)
        })
        assertEquals(stored.last().search, event.await().search)
        assertEquals(stored.last().messageId, event.await().assistantMessageId)
        assertTrue(fake.requests.all { "google_search" in it.body.toString() })
        fake.enqueueStream(geminiFrame("""{"text":"没有新来源。"}""", stop = true))
        val next = send(chat.id, "普通消息")
        val last = com.simpletavern.core.data.Jsonx.decode<GenerationMetadata>(messages(chat.id).last().selected!!.generationMetadataJson!!)
        assertEquals(next.id, last.generationTaskId)
        assertNull(last.search)
    }

    @Test fun nativeSearchKeepsTheFullLongAnswerAndMarksOversizedSourceTitles() = drive {
        val chat = questionChat("gemini-3-flash-preview")
        val answer = "正文".repeat(20_000)
        val title = "资".repeat(45_000)
        fake.enqueueStream("""{"candidates":[{"index":0,"content":{"role":"model","parts":[{"text":"$answer"}]},"groundingMetadata":{"groundingChunks":[{"web":{"title":"$title","uri":"https://example.org/long"}}]},"finishReason":"STOP"}]}""")
        val task = core.startGeneration(chat.id, "查长文",
            webSearch = WebSearchOptions(enabled = true, source = "native", fetchEnabled = false))
        val done = awaitTask(task.id)
        assertEquals(done.errorMessage, TaskStatus.SUCCEEDED, done.status)
        val reply = messages(chat.id).last().selected!!
        assertEquals(answer, reply.content)
        val metadata = com.simpletavern.core.data.Jsonx.decode<GenerationMetadata>(reply.generationMetadataJson!!)
        assertEquals(task.id, metadata.generationTaskId)
        val trace = requireNotNull(metadata.search)
        assertTrue(trace.truncated)
        assertTrue("https://example.org/long" in trace.metadataJson)
        assertTrue(trace.metadataJson.toByteArray().size < 4096)
    }

    companion object {
        const val PRESET = "fake-llm"
        const val HERO = "hero"
        const val OPENING = "（开场白）店里还亮着灯。"
    }
}
