package com.simpletavern.app.ui

import android.app.Application
import com.simpletavern.app.CoreDatabaseTest
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.stage.ledger.LocalDark
import com.simpletavern.app.stage.pages.BookPlan
import com.simpletavern.app.stage.pages.CharacterPage
import com.simpletavern.app.stage.pages.SessionWorldBooksPage
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.data.WorldBookOrder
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

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w393dp-h852dp-xhdpi")
class SessionBookPageTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var core: SimpleTavernCore
    private lateinit var chat: ChatSession
    private val at = "2026-11-02T00:00:00Z"
    private val hero = CharacterCard("lin", "林岚", attachedWorldBookIds = listOf("a", "b"), createdAt = at, updatedAt = at)
    private fun book(id: String, name: String, global: Boolean = false) = WorldBook(id, name,
        entries = listOf(WorldBookEntry("entry-$id", name, content = "记录-$name", constantActive = true)),
        globalActive = global, createdAt = at, updatedAt = at)

    @Before fun setup() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        runBlocking(Dispatchers.IO) {
            core.onProcessStart()
            core.saveWorldBook(book("a", "北岸地理志"))
            core.saveWorldBook(book("b", "电台手册"))
            core.saveWorldBook(book("c", "夜班名单"))
            core.saveWorldBook(book("g", "岛屿历法", true))
            core.saveCharacter(hero)
            chat = core.createChat(hero.id, "雾港档案")
        }
    }

    private fun waitFor(label: String) {
        try {
            compose.waitUntil(10_000) { compose.onAllNodesWithText(label, substring = true).fetchSemanticsNodes().isNotEmpty() }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("等待“$label”超时\n" + compose.onRoot().printToString(), e)
        }
    }
    private fun tap(label: String) = compose.onNodeWithText(label).performClick()
    private fun row(label: String) = compose.onNodeWithText(label).performScrollTo().performClick()
    private fun icon(label: String) = compose.onNodeWithContentDescription(label).performScrollTo().performClick()
    private fun field(index: Int, value: String) = compose.onAllNodes(hasSetTextAction())[index].performTextReplacement(value)

    @Test fun reorderSetDepthExcludeGlobalTryDraftAndRestoreInheritance() {
        compose.setContent { SessionWorldBooksPage(core, chat.id) {} }
        waitFor("继承角色书单")
        icon("上移电台手册")
        icon("电台手册 的挂载选项")
        tap("设置深度")
        field(0, "0")
        tap("保存")
        waitFor("扫描深度应为")
        field(0, "3")
        field(1, "2")
        tap("保存")
        waitFor("扫描 3 · 插入 2")
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/session-books.png")
        icon("岛屿历法 的挂载选项")
        tap("在当前会话排除")
        waitFor("已排除的全局来源")
        row("试匹配")
        waitFor("当前书单 · 2 本")
        tap("关闭")
        runBlocking(Dispatchers.IO) { assertEquals(chat, core.getChat(chat.id)) }
        tap("保存")
        waitFor("已保存会话书单")
        runBlocking(Dispatchers.IO) {
            val stored = core.getChat(chat.id).overrides
            assertEquals("session", stored.worldBookSelectionMode)
            assertEquals(listOf(WorldBookAttachment("b", 3, 2), WorldBookAttachment("a")), stored.worldBookAttachments)
            assertEquals(listOf("g"), stored.worldBookGlobalExclusions)
            assertEquals(listOf("b", "a"), core.activeWorldBooks(chat.id).map { it.id })
        }
        row("恢复角色继承")
        row("岛屿历法")
        tap("保存")
        waitFor("已保存会话书单")
        runBlocking(Dispatchers.IO) {
            assertEquals(chat.overrides, core.getChat(chat.id).overrides)
            assertEquals(listOf("a", "b", "g"), core.activeWorldBooks(chat.id).map { it.id })
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h680dp-xhdpi")
    fun editingBookSeparatelyRetainsDraftAndCancelLeavesSessionUntouched() {
        var closed = false
        compose.setContent {
            CompositionLocalProvider(LocalDark provides false) { SessionWorldBooksPage(core, chat.id) { closed = true } }
        }
        waitFor("继承角色书单")
        icon("上移电台手册")
        icon("北岸地理志 的挂载选项")
        tap("编辑整书")
        waitFor("世界书名称")
        field(0, "南岸地理志")
        tap("保存")
        waitFor("2. 南岸地理志")
        compose.onNodeWithText("1. 电台手册").assertExists()
        tap("关闭")
        tap("不保存")
        assertTrue(closed)
        runBlocking(Dispatchers.IO) {
            assertEquals("南岸地理志", core.getWorldBook("a").name)
            assertEquals(chat, core.getChat(chat.id))
        }
    }

    @Test fun characterReorderAddAndRemovePreserveConcurrentToolSettings() {
        compose.setContent { CharacterPage(core, hero.id, onClose = {}) }
        waitFor("1. 北岸地理志")
        icon("上移电台手册")
        icon("移除北岸地理志")
        row("添加世界书")
        tap("夜班名单")
        waitFor("2. 夜班名单")
        val tools = CharacterSettings(workspaceTools = true, localTools = listOf("time_info"))
        runBlocking(Dispatchers.IO) {
            assertEquals(hero, core.getCharacter(hero.id))
            core.saveCharacterSettings(hero.id, tools)
        }
        tap("保存")
        waitFor("已保存")
        runBlocking(Dispatchers.IO) {
            assertEquals(listOf("b", "c"), core.getCharacter(hero.id).attachedWorldBookIds)
            assertEquals(tools, core.getCharacterSettings(hero.id))
            assertEquals(listOf("b", "c", "g"), core.activeWorldBooks(chat.id).map { it.id })
        }
    }

    @Test fun sessionWritesOnlyBookFieldsAndRejectsStaleConflictingBindings() {
        runBlocking(Dispatchers.IO) {
            val initial = core.readSessionBooks(chat.id)
            val other = chat.copy(title = "新的标题", overrides = chat.overrides.copy(prompt = "新的提示词"))
            core.saveChat(other)
            val next = BookPlan(initial, initial.initial, null).configure(WorldBookAttachment("c", 1, 500))
            val updated = core.saveSessionBooks(initial, next)
            assertEquals(other.title, updated.chat.title)
            assertEquals(other.overrides.prompt, updated.chat.overrides.prompt)
            assertTrue(runCatching { core.saveSessionBooks(initial, initial.initial) }.exceptionOrNull() is StError.Conflict)
            val invalid = next.copy(attachments = listOf(WorldBookAttachment("c", scanDepth = 501)))
            assertTrue(runCatching { core.saveSessionBooks(updated, invalid) }.exceptionOrNull() is StError.Validation)
            assertEquals(updated.chat, core.getChat(chat.id))
        }
    }

    @Test fun overlappingAndBookSideSourcesUseRealActivationRules() {
        runBlocking(Dispatchers.IO) {
            val peer = core.createChat(hero.id)
            val linked = book("old", "航海图").copy(sessionChatIds = listOf(peer.id, chat.id))
            core.saveWorldBook(linked)
            core.saveWorldBook(core.getWorldBook("a").copy(globalActive = true))
            val foreign = book("foreign", "不同来源", true).copy(sourceNamespace = "elsewhere")
            core.saveWorldBook(foreign)
            val initial = core.readSessionBooks(chat.id)
            val first = BookPlan(initial, initial.initial, hero.id)
            assertEquals(core.activeWorldBooks(chat.id).map { it.id }, first.active.map { it.id })
            assertFalse(WorldBookOrder.applies(chat, hero.attachedWorldBookIds, foreign))
            assertEquals("角色 · 全局", first.origins(initial.index.getValue("a")))
            val changes = BookPlan(initial, first.remove("a"), hero.id).remove(linked.id)
            core.saveSessionBooks(initial, changes)
            assertEquals(listOf("b", "g"), core.activeWorldBooks(chat.id).map { it.id })
            val saved = core.getWorldBook(linked.id)
            assertEquals(linked.entries, saved.entries)
            assertEquals(listOf(peer.id), saved.sessionChatIds)
            assertTrue(core.activeWorldBooks(peer.id).any { it.id == linked.id })
        }
    }

    @Test fun groupPreviewUsesEachSpeakerUntilAnIndependentOrderIsSaved() {
        runBlocking(Dispatchers.IO) {
            core.saveCharacter(hero.copy(id = "xu", name = "许秋", attachedWorldBookIds = listOf("c")))
            val group = core.createChat(hero.id, isGroup = true, memberIds = listOf("lin", "xu"))
            val snapshot = core.readSessionBooks(group.id)
            val plan = BookPlan(snapshot, snapshot.initial, "xu")
            assertEquals(listOf("c", "g"), plan.active.map { it.id })
            assertEquals(plan.active.map { it.id }, core.buildContext(group.id, "xu").injectedWorldBookIds)
            assertEquals(listOf("a", "b", "g"), core.buildContext(group.id, "lin").injectedWorldBookIds)
            core.saveSessionBooks(snapshot, plan.configure(WorldBookAttachment("c", 10, 1)))
            assertEquals(listOf("c", "g"), core.buildContext(group.id, "lin").injectedWorldBookIds)
        }
    }

    @Test fun concurrentlyDeletedBookCannotBeReattachedFromOldDraft() {
        runBlocking(Dispatchers.IO) {
            val old = core.readSessionBooks(chat.id)
            val order = BookPlan(old, old.initial, hero.id).move("b", -1)
            core.deleteWorldBook("b", at)
            assertTrue(runCatching { core.saveSessionBooks(old, order) }.exceptionOrNull() is StError.Conflict)
            val stale = hero.copy(attachedWorldBookIds = listOf("b", "a"))
            assertTrue(runCatching { core.saveCharacterForm(stale, hero, CharacterSettings(), CharacterSettings()) }
                .exceptionOrNull() is StError.Conflict)
            assertEquals(listOf("a"), core.getCharacter(hero.id).attachedWorldBookIds)
        }
    }
}
