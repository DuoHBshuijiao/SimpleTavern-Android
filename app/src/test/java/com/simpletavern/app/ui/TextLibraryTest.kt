package com.simpletavern.app.ui

import android.app.Application
import com.simpletavern.app.CoreDatabaseTest
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.stage.ledger.LocalDark
import com.simpletavern.app.stage.pages.CharacterPage
import com.simpletavern.app.stage.pages.PromptInjectionLibraryPage
import com.simpletavern.app.stage.pages.QuickMessagesPage
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.model.CharacterCard
import com.simpletavern.core.model.CharacterSettings
import com.simpletavern.core.model.ChatRole
import com.simpletavern.core.model.PromptInjection
import com.simpletavern.core.model.QuickMessage
import com.simpletavern.core.model.StError
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
class TextLibraryTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var core: SimpleTavernCore
    private val at = "2026-11-02T00:00:00Z"
    private val quick = QuickMessage("lin", "林岚小传", "林岚是山脊观测站的夜班记录员。代号 NORTH。", at, at)
    private val prompt = PromptInjection("tone", "叙述视角", content = "以 {{char}} 所见所闻推进故事。", createdAt = at, updatedAt = at)

    @Before fun setup() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        runBlocking(Dispatchers.IO) {
            core.onProcessStart()
            core.saveQuickMessage(quick, null)
            core.savePromptInjection(prompt, null)
        }
    }

    private fun waitFor(text: String) {
        compose.waitUntil(12_000) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun field(index: Int = 0) = compose.onAllNodes(hasSetTextAction())[index]
    private fun tap(text: String) = compose.onNodeWithText(text).performClick()
    private fun shot(name: String) {
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun searchLongPressAndEditWithoutInsertingUntilTapped() {
        runBlocking(Dispatchers.IO) {
            core.saveQuickMessage(quick.copy(id = "dock", name = "旧港时刻表", content = "末班渡轮每天傍晚六点离港，周日停航。"), null)
            core.saveQuickMessage(quick.copy(id = "signal", name = "转场到夜班", content = "天色暗了下去，收音机里传来断续的敲击声。"), null)
        }
        var picked: String? = null
        compose.setContent { QuickMessagesPage(core, onPick = { picked = it }, onClose = {}) }
        waitFor("林岚小传")
        shot("quick-library")
        field().performTextReplacement("north")
        waitFor("找到 1 项")
        compose.onNodeWithText("旧港时刻表").assertDoesNotExist()
        compose.onNodeWithText("林岚小传").performTouchInput { longClick() }
        waitFor("编辑快捷消息")
        assertNull(picked)
        field(1).performTextInputSelection(TextRange(2, 4))
        tap("全屏编辑")
        assertEquals(TextRange(2, 4), field().fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        tap("查找")
        field().performTextReplacement("观测站")
        tap("下一个")
        tap("完成")
        val start = quick.content.indexOf("观测站")
        assertEquals(TextRange(start, start + 3), field(1).fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
        val revised = quick.content + "她带着一张旧地图。"
        field(1).performTextReplacement(revised)
        tap("全屏编辑")
        field().performTextReplacement("暂不保留的编辑")
        tap("关闭")
        tap("不保存")
        field(1).assertTextEquals(revised)
        tap("关闭")
        tap("继续编辑")
        tap("保存")
        waitFor("已保存快捷消息")
        waitFor("她带着一张旧地图")
        compose.onNodeWithText("林岚小传").assertIsEnabled().assertHasClickAction().performTouchInput { click() }
        try {
            compose.waitUntil(12_000) { compose.runOnIdle { picked != null } }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("快捷消息插入回调超时，当前界面\n" + compose.onRoot().printToString(), e)
        }
        compose.runOnIdle { assertEquals(revised, picked) }
    }

    @Test fun staleEditsAreSavedSeparatelyAndDeletionNeedsConfirmation() {
        compose.setContent { QuickMessagesPage(core, onPick = null, onClose = {}) }
        waitFor("林岚小传")
        tap("林岚小传")
        field(1).performTextReplacement("我的草稿")
        val other = quick.copy(content = "更新的内容")
        runBlocking(Dispatchers.IO) { core.saveQuickMessage(other, quick) }
        tap("保存")
        waitFor("原内容已更改")
        field(1).assertTextEquals("我的草稿")
        tap("另存为副本")
        waitFor("林岚小传（副本）")
        runBlocking(Dispatchers.IO) {
            val items = core.listQuickMessages()
            assertEquals(other, items.single { it.id == quick.id })
            assertEquals("我的草稿", items.single { it.id != quick.id }.content)
        }
        compose.onNodeWithContentDescription("林岚小传的更多操作").performClick()
        tap("删除")
        tap("取消")
        compose.onNodeWithText("林岚小传").assertExists()
        compose.onNodeWithContentDescription("林岚小传的更多操作").performClick()
        tap("删除")
        tap("确认删除「林岚小传」")
        waitFor("已删除。")
        runBlocking(Dispatchers.IO) { assertEquals("我的草稿", core.listQuickMessages().single().content) }
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-xhdpi")
    fun injectionValidatesDepthAndPreservesRoleAndPriority() {
        compose.setContent {
            CompositionLocalProvider(LocalDark provides false) { PromptInjectionLibraryPage(core, onClose = {}) }
        }
        waitFor("叙述视角")
        compose.onNodeWithText("叙述视角").performTouchInput { longClick() }
        waitFor("编辑提示词")
        shot("injection-editor")
        compose.onNodeWithText("倒数第几条消息之前").performScrollTo().performClick()
        compose.onNodeWithText("以角色的口吻").performScrollTo().performClick()
        field(2).performScrollTo().performTextReplacement("0")
        tap("保存")
        waitFor("1 到 1000")
        field(2).performScrollTo().performTextReplacement("2")
        field(3).performScrollTo().performTextReplacement("-5")
        tap("保存")
        waitFor("倒数第 2 条之前")
        compose.onNodeWithContentDescription("叙述视角的更多操作").performClick()
        tap("停用提示词")
        waitFor("已停用提示词")
        runBlocking(Dispatchers.IO) {
            val saved = core.listPromptInjections().single()
            assertEquals("at_depth", saved.position)
            assertEquals(ChatRole.assistant, saved.role)
            assertEquals(2, saved.injectDepth)
            assertEquals(-5, saved.priority)
            assertEquals(prompt.content, saved.content)
            assertFalse(saved.enabled)
        }
    }

    @Test fun staleWritesAndDeletesCannotOverrideTheLatestRevision() {
        runBlocking(Dispatchers.IO) {
            val updated = prompt.copy(enabled = false)
            core.savePromptInjection(updated, prompt)
            assertTrue(runCatching { core.savePromptInjection(prompt, null) }.exceptionOrNull() is StError.Conflict)
            assertTrue(runCatching { core.savePromptInjection(prompt, prompt) }.exceptionOrNull() is StError.Conflict)
            assertTrue(runCatching { core.deletePromptInjection(prompt.id, prompt) }.exceptionOrNull() is StError.Conflict)
            assertEquals(updated, core.listPromptInjections().single())
            core.deleteQuickMessage(quick.id, quick)
            assertTrue(runCatching { core.saveQuickMessage(quick, quick) }.exceptionOrNull() is StError.Conflict)
            assertTrue(runCatching { core.deleteQuickMessage(quick.id, quick) }.exceptionOrNull() is StError.Conflict)
            assertTrue(core.listQuickMessages().isEmpty())
        }
    }

    @Test fun staleOpenCharacterCannotRestoreDeletedInjectionWhenSavingTools() {
        runBlocking(Dispatchers.IO) {
            core.saveCharacter(CharacterCard("hero", "林岚", "记录员", createdAt = at, updatedAt = at))
            core.saveCharacterSettings("hero", CharacterSettings(promptInjectionIds = listOf(prompt.id), workspaceTools = true))
        }
        compose.setContent { CharacterPage(core, "hero", onClose = {}) }
        waitFor("叙述视角")
        runBlocking(Dispatchers.IO) { core.deletePromptInjection(prompt.id, prompt) }
        compose.onNodeWithText("关 · 时间").performScrollTo().performClick()
        tap("保存")
        waitFor("已保存")
        compose.onNodeWithText("叙述视角").assertDoesNotExist()
        runBlocking(Dispatchers.IO) {
            assertEquals(CharacterSettings(localTools = listOf("time_info"), workspaceTools = true),
                core.getCharacterSettings("hero"))
        }
    }

    @Test fun deletionPatchesOnlyMatchingReferencesAndPreservesOlderImports() {
        runBlocking(Dispatchers.IO) {
            val dao = AppDatabase.get(RuntimeEnvironment.getApplication()).imports()
            val keep = prompt.copy(id = "keep", enabled = false)
            core.savePromptInjection(keep, null)
            val settings = CharacterSettings(promptInjectionIds = listOf(prompt.id, keep.id),
                localTools = listOf("ask_user"), workspaceTools = true, destructiveTools = true)
            for (id in listOf("one", "two")) {
                core.saveCharacter(CharacterCard(id, id, "角色", createdAt = at, updatedAt = at))
                core.saveCharacterSettings(id, settings)
            }
            val first = dao.getBlob("character-settings:one")!!
            val raw = JSONObject(first.contentJson).put("futureOption", true)
            raw.getJSONArray("promptInjectionIds").put("legacy")
            dao.upsertBlob(first.copy(contentJson = raw.toString()))
            val stale = core.getCharacterSettings("one")
            assertTrue(runCatching { core.deletePromptInjection(prompt.id, prompt.copy(priority = 99)) }
                .exceptionOrNull() is StError.Conflict)
            assertEquals(stale, core.getCharacterSettings("one"))
            core.deletePromptInjection(prompt.id, prompt)
            assertEquals(settings.copy(promptInjectionIds = listOf(keep.id)), core.getCharacterSettings("two"))
            core.saveCharacterSettings("one", stale)
            assertEquals(settings.copy(promptInjectionIds = listOf(keep.id, "legacy")), core.getCharacterSettings("one"))
            assertTrue(JSONObject(dao.getBlob(first.id)!!.contentJson).getBoolean("futureOption"))
            assertEquals(keep, core.listPromptInjections().single())
        }
    }
}
