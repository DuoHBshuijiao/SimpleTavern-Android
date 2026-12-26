package com.simpletavern.app.stage.pages

import android.app.Application
import com.simpletavern.app.CoreDatabaseTest
import com.github.takahirom.roborazzi.captureRoboImage
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.data.TaskStore
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w393dp-h852dp-xhdpi")
class MessageDetailsPageTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var core: SimpleTavernCore
    private lateinit var chat: String
    private val at = "2026-11-02T00:00:00Z"
    private val historical = MessageCandidate("reply", ChatRole.assistant, "保留这段正文", "原有的思考",
        reasoningDurationSec = 1.25, characterId = "author", senderName = "昔日的署名", senderAvatar = "old.png",
        usageJson = "{}", generationMetadataJson = "{}", extraJson = "{\"other\":1}", createdAt = at)

    @Before fun open() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        runBlocking(Dispatchers.IO) {
            core.onProcessStart()
            core.savePersona(UserPersona("reader", "旅人", avatarRelativePath = "reader.png", createdAt = at, updatedAt = at))
            core.saveCharacter(CharacterCard("author", "林岚", avatarRelativePath = "author.png", createdAt = at, updatedAt = at))
            chat = core.createChat("author", userPersonaId = "reader", useOpeningMessage = false, pureAiMode = false).id
        }
    }

    @Test fun changingTheReasoningKeepsTheOriginalSenderImagesFilesDurationAndOlderVersion() = runBlocking(Dispatchers.IO) {
        val node = core.appendMessage(chat, MessageCandidate("old", ChatRole.user, "旧版本", createdAt = at))
        val file = core.importChatAttachment(chat, "附件".toByteArray(), "便签.txt", "text/plain")
        val bytes = ByteArrayOutputStream().also {
            Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
        val image = core.importChatAttachment(chat, bytes, "图片.png", "image/png")
        val before = core.addCandidate(node.id, historical.copy(images = listOf(image), attachments = listOf(file)))
        val details = core.messageDetails(chat, node.id, historical.id)
        val changed = core.editMessageDetails(chat, node.id, details, ChatRole.assistant, " 新思考\n")
        assertEquals(before.candidates.first(), changed.candidates.first())
        assertEquals(before.selected!!.copy(reasoningContent = " 新思考\n"), changed.selected)
        assertEquals(1, changed.selectedIndex)
        val user = core.editMessageDetails(chat, node.id, core.messageDetails(chat, node.id, historical.id), ChatRole.user, "")
        assertEquals(changed.selected!!.copy(role = ChatRole.user, reasoningContent = null, characterId = null,
            senderPersonaId = "reader", senderName = "旅人", senderAvatar = "reader.png"), user.selected)
        val system = core.editMessageDetails(chat, node.id, core.messageDetails(chat, node.id, historical.id), ChatRole.system, "")
        assertEquals(user.selected!!.copy(role = ChatRole.system, senderPersonaId = null, senderName = null,
            senderAvatar = null), system.selected)
        val character = core.editMessageDetails(chat, node.id, core.messageDetails(chat, node.id, historical.id), ChatRole.assistant, "")
        assertEquals(system.selected!!.copy(role = ChatRole.assistant, characterId = "author", senderName = "林岚",
            senderAvatar = "author.png"), character.selected)
    }

    private suspend fun conflict(action: suspend () -> Unit) {
        try {
            action()
            fail("必须拒绝覆盖")
        } catch (_: StError.Conflict) { }
    }

    @Test fun aChangedSelectionOrConcurrentEditCannotBeOverwritten() = runBlocking(Dispatchers.IO) {
        val node = core.appendMessage(chat, historical)
        val original = core.messageDetails(chat, node.id, historical.id)
        val changed = core.addCandidate(node.id, historical.copy(id = "other", content = "另一个版本"))
        conflict { core.editMessageDetails(chat, node.id, original, ChatRole.user, "") }
        conflict { core.messageDetails("not-this-chat", node.id, "other") }
        assertEquals(changed, core.getMessageNode(node.id))
        core.selectCandidate(node.id, 0)
        core.editSelected(node.id, "来自别处的编辑")
        conflict { core.editMessageDetails(chat, node.id, original, ChatRole.system, "") }
        assertEquals("来自别处的编辑", core.getMessageNode(node.id).selected?.content)
    }

    @Test fun toolTurnsKeepTheirProtocolAndGenerationBlocksEvenAStaleEditor() = runBlocking(Dispatchers.IO) {
        val request = core.appendMessage(chat, historical.copy(id = "call", toolCallsJson = "[{\"id\":\"c\"}]"))
        val call = core.messageDetails(chat, request.id, "call")
        assertNotNull(call.roleLock)
        conflict { core.editMessageDetails(chat, request.id, call, ChatRole.user, "") }
        val result = core.appendMessage(chat, MessageCandidate("result", ChatRole.tool, "ok", toolCallId = "c", createdAt = at))
        val answer = core.appendMessage(chat, historical)
        val details = core.messageDetails(chat, answer.id, historical.id)
        assertNotNull(details.roleLock)
        conflict { core.editMessageDetails(chat, answer.id, details, ChatRole.system, "") }
        val edited = core.editMessageDetails(chat, answer.id, details, ChatRole.assistant, "工具已回复")
        assertEquals(historical.copy(reasoningContent = "工具已回复"), edited.selected)
        assertEquals(request, core.getMessageNode(request.id))
        assertEquals(result, core.getMessageNode(result.id))
        val fresh = core.messageDetails(chat, answer.id, historical.id)
        val tasks = TaskStore(AppDatabase.get(RuntimeEnvironment.getApplication()))
        for (kind in listOf(TaskKind.CHAT_GENERATION, TaskKind.GROUP_GENERATION)) {
            val task = TaskSnapshot(kind.name, kind, TaskStatus.RUNNING, chatId = chat, createdAt = at, updatedAt = at)
            tasks.upsert(task)
            conflict { core.editMessageDetails(chat, answer.id, fresh, ChatRole.assistant, "不能保存") }
            tasks.upsert(task.copy(status = TaskStatus.SUCCEEDED))
        }
        assertEquals(edited, core.getMessageNode(answer.id))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun fullEditorPreservesSelectionAndClosingRequiresAChoice() {
        val node = runBlocking(Dispatchers.IO) { core.appendMessage(chat, historical) }
        var saved = false
        var closed = false
        compose.setContent { MessageDetailsPage(core, chat, node.id, historical.id, { saved = true }, { closed = true }) }
        compose.waitUntil(8_000) {
            compose.onAllNodes(hasText("全屏编辑") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        val input = compose.onNode(hasSetTextAction())
        val selection = TextRange(1, 4)
        input.performClick().performTextInputSelection(selection)
        compose.onNodeWithText("全屏编辑").performClick()
        assertEquals(selection, input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        input.performTextReplacement("修改后的思考")
        compose.onNodeWithText("完成").performClick()
        compose.onNodeWithText("用户").performClick()
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/message-details.png")
        compose.onNodeWithText("关闭").performClick()
        compose.onNodeWithText("继续编辑").performClick()
        assertFalse(closed)
        assertFalse(saved)
        assertEquals(historical, runBlocking(Dispatchers.IO) { core.getMessageNode(node.id).selected })
        compose.onNodeWithText("保存").performClick()
        compose.waitUntil(8_000) { compose.runOnIdle { saved } }
        val current = runBlocking(Dispatchers.IO) { core.getMessageNode(node.id).selected!! }
        assertEquals("修改后的思考", current.reasoningContent)
        assertEquals(ChatRole.user, current.role)
        assertEquals("旅人", current.senderName)
    }
}
