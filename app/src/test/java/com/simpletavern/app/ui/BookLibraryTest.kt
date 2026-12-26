package com.simpletavern.app.ui

import android.app.Application
import android.os.Looper
import org.robolectric.Shadows.shadowOf
import com.simpletavern.app.CoreDatabaseTest
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.stage.ledger.LocalDark
import com.simpletavern.app.stage.pages.WorldBookLibraryPage
import com.simpletavern.app.stage.pages.BookEditorPage
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w393dp-h852dp-xhdpi")
class BookLibraryTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var core: SimpleTavernCore
    private val at = "2026-11-02T00:00:00Z"
    private val book = WorldBook("station", "北岸电台", listOf(
        WorldBookEntry("ferry", "末班渡轮", "渡轮|离港", "末班渡轮每晚六点半离港，周一停航。", orderIndex = 10),
        WorldBookEntry("station", "电台呼号", "/radio/iu", "每晚九点，电台用两声短铃开始播报。", orderIndex = 20),
        WorldBookEntry("key", "暗号", "海风", "在窗台点一盏灯。", orderIndex = 30, enabled = false)
    ), createdAt = at, updatedAt = at, extraJson = """{"future":true}""")
    private fun <T> io(block: suspend () -> T) = runBlocking(Dispatchers.IO) { block() }

    @Before fun open() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        io {
            core.onProcessStart()
            core.saveWorldBook(book)
            core.saveWorldBook(WorldBook("weather", "山脊气象站", book.entries.take(1),
                globalActive = true, createdAt = at, updatedAt = at))
        }
    }
    private fun waitFor(text: String) {
        try {
            compose.waitUntil(15_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (e: ComposeTimeoutException) { throw AssertionError("未找到 $text\n" + compose.onRoot().printToString(), e) }
    }
    private fun field(index: Int = 0) = compose.onAllNodes(hasSetTextAction())[index]
    private fun tap(text: String) = compose.onNodeWithText(text).performClick()
    private fun row(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()
    private fun shot(name: String) {
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }
    private fun launch(dark: Boolean = true) {
        compose.setContent {
            CompositionLocalProvider(LocalDark provides dark, LocalCore provides core) {
                WorldBookLibraryPage(core) {}
            }
        }
        waitFor("北岸电台")
        waitFor("最近 2 条")
    }
    private fun read() {
        tap("北岸电台")
        waitFor("末班渡轮")
    }

    @Test fun addAndTryEntryCommitsOnlyAfterSavingWholeBook() {
        val before = core.httpLog()
        launch()
        waitFor("3 条")
        shot("book-library")
        tap("新建世界书")
        field().performTextReplacement("潮汐手册")
        tap("全局启用")
        tap("新建条目")
        waitFor("应用后请保存整本书")
        field().performTextReplacement("换班时间")
        field(1).performTextReplacement("/radio/iu")
        row("全屏编辑")
        field().performTextReplacement("每晚九点整，接班人走上灯塔。")
        tap("关闭")
        compose.onNodeWithText("还没保存。").assertIsDisplayed()
        tap("接着写")
        field().assertTextContains("每晚九点整，接班人走上灯塔。")
        tap("写好了")
        field(2).assertTextContains("每晚九点整，接班人走上灯塔。")
        shot("book-entry")
        tap("试匹配")
        waitFor("测试文本")
        field().performTextReplacement("Radio")
        tap("试匹配")
        waitFor("发送时的触发规则")
        tap("关闭")
        waitFor("换班时间")
        tap("应用")
        waitFor("1 条 · 尚未保存")
        assertTrue(io { core.listWorldBooks().none { it.name == "潮汐手册" } })
        tap("保存")
        waitFor("潮汐手册")
        val saved = io { core.listWorldBooks().single { it.name == "潮汐手册" } }
        assertTrue(saved.globalActive)
        assertEquals("换班时间", saved.entries.single().title)
        assertEquals("每晚九点整，接班人走上灯塔。", saved.entries.single().content)
        assertEquals(0, saved.entries.single().orderIndex)
        assertEquals("/radio/iu", saved.entries.single().regex)
        tap("潮汐手册")
        waitFor("换班时间")
        assertEquals(before, core.httpLog())
    }

    @Test fun moveCopyAndDisableCanAllBeAbandonedAndSavedInOneEdit() {
        launch(false)
        read()
        tap("电台呼号")
        waitFor("上移")
        tap("上移")
        waitFor("尚未保存")
        tap("停用")
        tap("复制")
        waitFor("电台呼号（副本）")
        assertEquals(book, io { core.getWorldBook(book.id) })
        tap("关闭")
        tap("不保存")
        waitFor("北岸电台")
        assertEquals(book, io { core.getWorldBook(book.id) })
        read()
        tap("电台呼号")
        tap("上移")
        tap("停用")
        tap("复制")
        waitFor("电台呼号（副本）")
        tap("保存")
        waitFor("共 2 本")
        val saved = io { core.getWorldBook(book.id) }
        assertEquals(listOf("station","ferry","key"), saved.entries.take(3).map { it.id })
        assertEquals(listOf(0, 1, 2, 3), saved.entries.map { it.orderIndex })
        assertFalse(saved.entries.first().enabled)
        assertFalse(saved.entries.last().enabled)
        assertEquals(4, saved.entries.map { it.id }.toSet().size)
        assertEquals(book.extraJson, saved.extraJson)
    }

    @Test fun staleRenameIsKeptAsAnIndependentLocalCopy() {
        launch()
        read()
        field().performTextReplacement("海岸联络点")
        tap("全局启用")
        val remote = book.copy(name = "刚导入的电台")
        io { core.saveWorldBook(remote) }
        tap("保存")
        waitFor("另存副本")
        tap("另存副本")
        waitFor("海岸联络点（副本）")
        assertEquals(remote, io { core.getWorldBook(book.id) })
        val copy = io { core.listWorldBooks().single { it.name == "海岸联络点（副本）" } }
        assertFalse(copy.globalActive)
        assertTrue(copy.sessionChatIds.isEmpty())
        assertEquals(book.entries.map { it.content }, copy.entries.map { it.content })
        assertTrue(copy.entries.none { c -> book.entries.any { it.id == c.id } })
    }

    @Test fun deletePreviewListsAffectedChatsAndCancelsSafely() {
        val chat = io {
            core.saveCharacter(CharacterCard("hero", "林岚", createdAt = at, updatedAt = at,
                attachedWorldBookIds = listOf(book.id, "weather")))
            core.createChat("hero", "码头的来信")
        }
        launch()
        read()
        tap("删除世界书")
        waitFor("关联角色 · 1")
        compose.onNodeWithText("林岚").assertIsDisplayed()
        compose.onNodeWithText("码头的来信").assertIsDisplayed()
        shot("book-delete")
        tap("取消")
        waitFor("末班渡轮")
        assertEquals(book, io { core.getWorldBook(book.id) })
        tap("删除世界书")
        waitFor("永久删除")
        tap("永久删除")
        waitFor("共 1 本")
        assertEquals(listOf("weather"), io { core.getCharacter("hero").attachedWorldBookIds })
        assertEquals(chat.title, io { core.getChat(chat.id).title })
        assertEquals(listOf("weather"), io { core.activeWorldBooks(chat.id).map { it.id } })
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h720dp-xhdpi")
    fun narrowScreenSearchFindsEntryBodyAndRemovalRequiresConfirmation() {
        launch(false)
        field().performTextReplacement("北岸")
        read()
        field(1).performTextReplacement("短铃")
        waitFor("找到 1 条")
        tap("电台呼号")
        waitFor("移至…")
        shot("book-search")
        row("删除")
        row("取消")
        row("删除")
        row("确认移除")
        waitFor("2 条 · 尚未保存")
        tap("保存")
        waitFor("共 2 本")
        field().assertTextContains("北岸")
        assertEquals(listOf("ferry","key"), io { core.getWorldBook(book.id).entries.map { it.id } })
    }

    @Test fun editingInvalidRegexDoesNotReplaceTheStoredVersion() {
        launch(false)
        read()
        tap("末班渡轮")
        shot("book-editor")
        tap("编辑")
        field(1).performTextReplacement("[")
        tap("应用")
        waitFor("正则无效")
        tap("关闭")
        tap("不保存")
        waitFor("末班渡轮")
        assertEquals(book, io { core.getWorldBook(book.id) })
    }

    @Test fun libraryHandlesLargeBooksWithoutInflatingOffscreenEntriesAndMovesByNumber() {
        io {
            core.saveWorldBook(book.copy(entries = List(1000) { i ->
                WorldBookEntry("a$i", "信号 $i", "灯塔", "潮汐与海风 $i", orderIndex = i)
            }))
        }
        launch()
        tap("北岸电台")
        waitFor("信号 0")
        compose.onNodeWithText("信号 999").assertDoesNotExist()
        tap("信号 0")
        tap("移至…")
        field().performTextReplacement("1000")
        tap("移动")
        waitFor("信号 999")
        compose.onNodeWithContentDescription("返回列表顶部").performClick()
        waitFor("信号 1")
        compose.onNodeWithText("世界书名称").assertIsDisplayed()
        tap("保存")
        waitFor("搜索书名")
        assertEquals("a0", io { core.getWorldBook(book.id).entries.last().id })
    }

    @Test @Config(qualifiers = "zh-rCN-w740dp-h360dp-land-mdpi")
    fun landscapeKeepsPreviewAndTheDraftReachable() {
        compose.setContent {
            CompositionLocalProvider(LocalDark provides false) { BookEditorPage(core, book) {} }
        }
        waitFor("世界书名称")
        field().performTextReplacement("改名后再试")
        row("整书试匹配")
        waitFor("测试文本")
        field().performTextReplacement("Radio")
        row("试匹配")
        waitFor("触发 1 条")
        tap("关闭")
        waitFor("改名后再试")
        shot("book-landscape")
        field().assertTextContains("改名后再试")
        assertEquals(book, io { core.getWorldBook(book.id) })
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h740dp-xhdpi")
    fun largeTypeRetainsUsableActionsAndAnUnsavedChangesPrompt() {
        var closed = false
        compose.setContent {
            CompositionLocalProvider(LocalDark provides true, LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                BookEditorPage(core, book) { closed = true }
            }
        }
        waitFor("世界书名称")
        field().performTextReplacement("尚未保存的改动")
        compose.onNodeWithText("保存").assertIsDisplayed()
        compose.onNodeWithText("关闭").assertIsDisplayed()
        shot("book-large-type")
        tap("关闭")
        tap("继续编辑")
        assertFalse(closed)
        tap("关闭")
        tap("不保存")
        assertTrue(closed)
        assertEquals(book, io { core.getWorldBook(book.id) })
    }

    @Test fun globalDepthExplainsZeroAndRejectsOutOfRangeInput() {
        launch()
        tap("默认扫描深度")
        field().performTextReplacement("501")
        tap("保存")
        waitFor("0 到 500")
        assertEquals(2, io { core.worldBookScanDepth() })
        field().performTextReplacement("0")
        waitFor("无需命中关键词")
        tap("保存")
        waitFor("常驻")
        assertEquals(0, io { core.worldBookScanDepth() })
        tap("默认扫描深度")
        field().assertTextContains("0")
        tap("恢复默认值")
        tap("保存")
        waitFor("最近 2 条")
        assertEquals(2, io { core.worldBookScanDepth() })
    }
}
