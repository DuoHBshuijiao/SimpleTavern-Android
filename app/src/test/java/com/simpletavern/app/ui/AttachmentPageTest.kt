package com.simpletavern.app.ui

import android.app.Application
import com.simpletavern.app.CoreDatabaseTest
import android.graphics.Bitmap
import android.net.Uri
import android.system.Os
import android.system.StructStat
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.IntSize
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.stage.ledger.LocalDark
import com.simpletavern.app.stage.pages.*
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.data.StoragePaths
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.data.db.SandboxEntity
import com.simpletavern.core.model.AttachmentRef
import com.simpletavern.core.model.CharacterCard
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import java.io.ByteArrayOutputStream
import java.io.FileDescriptor
import java.util.WeakHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** Robolectric 4.14 returns stat(null) for every fd. Use its real backing file for regular-file checks. */
@Implements(Os::class)
class AttachmentTestOs {
    companion object {
        private val names = WeakHashMap<FileDescriptor, String>()

        @JvmStatic @Implementation
        fun open(path: String, flags: Int, mode: Int): FileDescriptor {
            val fd = Shadow.directlyOn<FileDescriptor, Os>(Os::class.java, "open",
                ClassParameter.from(String::class.java, path),
                ClassParameter.from(Int::class.javaPrimitiveType!!, flags),
                ClassParameter.from(Int::class.javaPrimitiveType!!, mode))
            synchronized(names) { names[fd] = path }
            return fd
        }

        @JvmStatic @Implementation
        fun fstat(fd: FileDescriptor): StructStat =
            synchronized(names) { names[fd] }?.let { Os.stat(it) }
                ?: Shadow.directlyOn<StructStat, Os>(Os::class.java, "fstat", ClassParameter.from(FileDescriptor::class.java, fd))
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w393dp-h852dp-xhdpi")
class AttachmentPageTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var core: SimpleTavernCore
    private lateinit var app: Application
    private lateinit var chat: String
    private val at = "2026-11-02T00:00:00Z"
    @Volatile private var picked: AttachmentRef? = null

    @Before fun setup() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        runBlocking(Dispatchers.IO) {
            core.onProcessStart()
            core.saveCharacter(CharacterCard("lin", "林岚", "夜班记录员", createdAt = at, updatedAt = at))
            chat = core.createChat("lin", "深夜来信").id
        }
    }

    private fun waitFor(text: String) {
        compose.waitUntil(12_000) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun shot(name: String) {
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }

    private fun image(): ByteArray {
        val bitmap = Bitmap.createBitmap(180, 120, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xff49617a.toInt())
        val stream = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
        bitmap.recycle()
        return stream.toByteArray()
    }

    @Test @Config(shadows = [AttachmentTestOs::class])
    fun browseOtherWorkspaceAndAttachWithoutChangingMount() {
        val body = "笔记写在旧地图背面。"
        runBlocking(Dispatchers.IO) {
            for ((id, name) in listOf("first" to "观测站", "second" to "档案室")) {
                StoragePaths(app).sandboxRoot(id).resolve("home").mkdirs()
                AppDatabase.get(app).sandboxes().upsert(SandboxEntity(id, name, "sandboxes/$id", at, at, null))
            }
            val home = StoragePaths(app).sandboxRoot("second").resolve("home")
            home.resolve("往来信件").mkdirs()
            home.resolve("往来信件/北窗.txt").writeText(body)
            home.resolve("值班表.csv").writeText("日期,姓名")
            home.resolve("航海日志.md").writeText("九月十七日")
            home.resolve("空文档.txt").writeText("")
            home.resolve("记录.bin").writeBytes(byteArrayOf(1, 2))
            core.setChatWorkspace(chat, "first")
            assertTrue(runCatching { core.listWorkspaceFiles("second", "../") }.isFailure)
            val direct = core.exportSandboxFileToChatAttachment("second", "/home/航海日志.md", chat,
                "航海日志.md", "text/markdown")
            assertEquals("九月十七日", core.getChatAttachmentContent(direct.id).text)
        }
        compose.setContent { WorkspaceFilesPage(core, chat, { picked = it }, {}) }
        waitFor("此目录为空")
        compose.onNodeWithText("所有工作区").performClick()
        waitFor("档案室")
        compose.onNodeWithText("档案室").performClick()
        waitFor("往来信件")
        compose.onNodeWithText("空文档.txt").assertIsNotEnabled()
        compose.onNodeWithText("记录.bin").assertIsNotEnabled()
        shot("workspace-files")
        compose.onNodeWithText("往来信件").performClick()
        waitFor("北窗.txt")
        compose.onNodeWithText("北窗.txt").performClick()
        compose.waitUntil(12_000) { picked != null || compose.onAllNodesWithText("重试").fetchSemanticsNodes().isNotEmpty() }
        val file = requireNotNull(picked) { compose.onRoot().printToString() }
        assertEquals("北窗.txt", file.filename)
        assertEquals("text/plain", file.mimeType)
        runBlocking(Dispatchers.IO) {
            assertEquals(body, core.getChatAttachmentContent(file.id).text)
            assertEquals("first", core.getChat(chat).sandboxId)
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-xhdpi")
    fun reuseSearchPreviewAndReturnTheStoredId() {
        val (photo, text) = runBlocking(Dispatchers.IO) {
            val old = core.createChat("lin", "历史会话").id
            core.importChatAttachment(old, image(), "窗外.PNG", "image/png") to
                core.importChatAttachment(old, "灯塔的方向".toByteArray(), "航线.txt", "text/plain")
        }
        compose.setContent {
            CompositionLocalProvider(LocalDark provides false) {
                ReuseFilesPage(core, chat, { picked = it }, {}, attached = listOf(photo))
            }
        }
        waitFor("航线.txt")
        compose.onNodeWithText("窗外.PNG").assertIsNotEnabled()
        compose.waitUntil(12_000) { compose.onAllNodesWithContentDescription("缩略图 · 窗外.PNG").fetchSemanticsNodes().isNotEmpty() }
        shot("reuse-attachments")
        compose.onNodeWithContentDescription("预览窗外.PNG").performClick()
        waitFor("放大")
        compose.onNodeWithText("放大").performClick()
        waitFor("150%")
        compose.onNodeWithText("还原").performClick()
        waitFor("100%")
        compose.onNodeWithText("关闭").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("航线")
        compose.onNodeWithText("窗外.PNG").assertDoesNotExist()
        compose.onNodeWithContentDescription("预览航线.txt").performClick()
        waitFor("灯塔的方向")
        compose.onNodeWithText("关闭").performClick()
        assertNull(picked)
        compose.onNodeWithText("航线.txt").performClick()
        compose.waitUntil(12_000) { picked != null }
        assertEquals(text.id, picked?.id)
    }

    @Test fun corruptImageCanBeRetriedAndClosed() {
        val bad = runBlocking(Dispatchers.IO) { core.importChatAttachment(chat, byteArrayOf(1, 2, 3), "坏图.png", "image/png") }
        var closed = false
        compose.setContent { AttachmentsPage(core, "消息附件", listOf(bad)) { closed = true } }
        waitFor("重试")
        compose.onNodeWithText("重试").performClick()
        waitFor("重试")
        compose.onNodeWithText("关闭").performClick()
        assertTrue(closed)
    }

    @Test fun identicalNamesAndSizesRemainDistinctAcrossFilteredPages() {
        runBlocking(Dispatchers.IO) {
            val first = core.importChatAttachment(chat, "上卷".toByteArray(), "笔记.txt", "text/plain")
            val second = core.importChatAttachment(chat, "下卷".toByteArray(), "笔记.txt", "text/plain")
            val dao = AppDatabase.get(app).attachments()
            // Tied timestamps and a more recent non-reusable file exercise SQL ordering and filtering before LIMIT.
            dao.upsert(dao.get(first.id)!!.copy(createdAt = at))
            dao.upsert(dao.get(second.id)!!.copy(createdAt = at))
            core.importChatAttachment(chat, byteArrayOf(1), "录音.wav", "audio/wav")
            core.importChatAttachment(chat, byteArrayOf(1), "数据.bin", "application/octet-stream")
            val page1 = core.listRecentChatAttachments(1, 0).single()
            val page2 = core.listRecentChatAttachments(1, 1).single()
            assertEquals(listOf(first.id, second.id).sortedDescending(), listOf(page1.id, page2.id))
            assertTrue(core.listRecentChatAttachments(1, 2).isEmpty())
            assertEquals("上卷", core.getChatAttachmentContent(core.reuseChatAttachment(chat, first.id).id).text)
            assertEquals("下卷", core.getChatAttachmentContent(core.reuseChatAttachment(chat, second.id).id).text)
        }
    }

    @Test fun emptyWorkspacePickerClosesWithoutSelecting() {
        var closed = false
        compose.setContent { WorkspaceFilesPage(core, chat, { picked = it }, { closed = true }) }
        waitFor("还没有工作区")
        compose.onNodeWithText("关闭").performClick()
        assertTrue(closed)
        assertNull(picked)
    }

    @Test fun deviceImportCopiesTheGrantAndHandlesDeniedRead() {
        val allowed = Uri.parse("content://test.attachments/files/allowed.txt")
        val denied = Uri.parse("content://test.attachments/files/denied.txt")
        val resolver = shadowOf(app.contentResolver)
        resolver.registerInputStreamSupplier(allowed) { "临时读取".byteInputStream() }
        resolver.registerInputStreamSupplier(denied) { throw SecurityException("private detail") }
        runBlocking(Dispatchers.IO) {
            val attachment = Attachments.import(core, app, chat, allowed)
            resolver.registerInputStreamSupplier(allowed) { throw SecurityException("expired") }
            assertEquals("临时读取", core.getChatAttachmentContent(attachment.id).text)
            assertNull(attachment.sourceUri)
            val error = runCatching { Attachments.import(core, app, chat, denied) }.exceptionOrNull()
            assertTrue(error?.message.orEmpty().contains("权限"))
            assertEquals(listOf(attachment.id), core.listRecentChatAttachments().map { it.id })
        }
    }

    @Test fun permissionErrorsAreActionableAndDoNotDisclosePaths() {
        val error = Attachments.problem(SecurityException("/private/name.png"))
        assertTrue(error.contains("权限"))
        assertFalse(error.contains("private"))
        assertEquals("image/jpeg", Attachments.resolveType("A.JPEG", "application/octet-stream"))
        assertEquals("image/png", Attachments.resolveType("file", "image/png; charset=UTF-8"))
    }

    @Test fun zoomKeepsLetterboxedAxisCenteredAndBoundsThePan() {
        val view = IntSize(200, 400)
        val image = IntSize(400, 200)
        val zoomed = ImagePosition().adjust(view, image, Offset(150f, 200f), Offset.Zero, 2f)
        assertEquals(Offset(-50f, 0f), zoomed.offset)
        val moved = zoomed.adjust(view, image, Offset.Zero, Offset(800f, 400f), 1f)
        assertEquals(Offset(100f, 0f), moved.offset)
        assertEquals(ImagePosition(), moved.adjust(view, image, Offset.Zero, Offset.Zero, .1f))
    }
}
