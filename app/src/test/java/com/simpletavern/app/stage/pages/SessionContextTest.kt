package com.simpletavern.app.stage.pages

import android.app.Application
import com.simpletavern.app.CoreDatabaseTest
import com.github.takahirom.roborazzi.captureRoboImage
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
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

private const val at = "2026-01-01T00:00:00Z"
private fun message(key: String) = MessageCandidate(key, ChatRole.assistant, "测试消息-$key", createdAt = at)

private fun contextFixture(): Pair<SimpleTavernCore, String> {
    FakeAndroidKeyStore.install()
    val app = RuntimeEnvironment.getApplication()
    app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
    val core = SimpleTavernCore.get(app)
    return runBlocking(Dispatchers.IO) {
        core.onProcessStart()
        core.saveCharacter(CharacterCard("actor", createdAt = at, updatedAt = at))
        core to core.createChat("actor", "会话", useOpeningMessage = false).id
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SessionContextTest : CoreDatabaseTest() {
    private lateinit var core: SimpleTavernCore
    private lateinit var id: String
    private suspend fun read() = SessionContextEditor.read(core, id)
    private suspend fun change(block: ChatOverrides.() -> ChatOverrides) {
        val chat = core.getChat(id)
        core.saveChat(chat.copy(overrides = chat.overrides.block()))
    }
    private suspend fun conflict(page: SessionContextEditor, draft: SessionContextDraft) {
        val prior = core.getChat(id)
        val result = runCatching { page.save(core, draft) }
        assertTrue(result.exceptionOrNull() is StError.Conflict)
        assertEquals(prior, core.getChat(id))
    }

    @Before fun open() {
        val fixture = contextFixture()
        core = fixture.first
        id = fixture.second
    }

    @Test fun memoryOverridesLegacyMarkerAndOnlySaveChangesTheActualHistoryWindow() = runBlocking(Dispatchers.IO) {
        listOf("a", "b", "c", "d").forEach { core.appendMessage(id, message(it)) }
        core.memoryStore.saveMemory(LongTermMemory(id, "记忆", anchorMessageId = "c", updatedAt = at))
        change { copy(lastAutoMemorySummaryAfterMessageId = "a", contextStartKeepBeforeMessages = 1) }
        val page = read()
        val draft = page.fromMemory(page.original)
        assertEquals("c", draft.start)
        assertEquals("测试消息-c", page.preview(draft))
        assertNull(core.getChat(id).overrides.contextStartMessageId)
        page.save(core, draft)
        assertEquals("c", core.getChat(id).overrides.contextStartMessageId)
        val context = core.buildContext(id).messages.joinToString { it.content }
        assertFalse(context.contains("测试消息-a"))
        listOf("b", "c", "d").forEach { assertTrue(context.contains("测试消息-$it")) }
        val reset = read()
        val full = reset.original.copy(start = null)
        assertEquals("c", core.getChat(id).overrides.contextStartMessageId)
        reset.save(core, full)
        assertNull(core.getChat(id).overrides.contextStartMessageId)
        assertEquals(1, core.getChat(id).overrides.contextStartKeepBeforeMessages)
        assertTrue(core.buildContext(id).messages.any { "测试消息-a" in it.content })
        assertEquals("c", core.getMemory(id)?.anchorMessageId)
    }

    @Test fun fallbackUsesThisChatsSelectedCandidateOrNodeAndRejectsStaleSelection() = runBlocking(Dispatchers.IO) {
        val empty = read()
        assertNull(empty.marker)
        assertEquals(empty.original, empty.fromMemory(empty.original))
        val node = core.appendMessage(id, message("a"))
        change { copy(lastAutoMemorySummaryAfterMessageId = "a") }
        val page = read()
        val draft = page.fromMemory(page.original)
        assertEquals("a", draft.start)
        core.addCandidate(node.id, message("other"), select = true)
        conflict(page, draft.copy(prompt = "不应保存"))
        assertNull(read().markerText)
        change { copy(lastAutoMemorySummaryAfterMessageId = node.id) }
        val compatible = read()
        assertEquals("测试消息-other", compatible.markerText)
        compatible.save(core, compatible.fromMemory(compatible.original))
        assertEquals(node.id, core.getChat(id).overrides.contextStartMessageId)
    }

    @Test fun foreignDeletedAndAdvancedMemoryAnchorsCannotBecomeNewCutoffs() = runBlocking(Dispatchers.IO) {
        val foreign = core.createChat("actor", "其他会话", useOpeningMessage = false)
        core.appendMessage(foreign.id, message("foreign"))
        change { copy(lastAutoMemorySummaryAfterMessageId = "foreign") }
        val invalid = read()
        assertNull(invalid.markerText)
        conflict(invalid, invalid.original.copy(start = "foreign"))
        core.appendMessage(id, message("a"))
        val newer = core.appendMessage(id, message("b"))
        core.memoryStore.saveMemory(LongTermMemory(id, "早期", anchorMessageId = "a", updatedAt = at))
        val early = read()
        core.memoryStore.saveMemory(LongTermMemory(id, "之后", anchorMessageId = "b", updatedAt = at))
        conflict(early, early.fromMemory(early.original))
        val late = read()
        core.deleteMessageNode(newer.id)
        conflict(late, late.fromMemory(late.original))
    }

    @Test fun mergedSettingsKeepUnrelatedConcurrentEditsAndHandleBothBudgetNames() = runBlocking(Dispatchers.IO) {
        change { copy(paramsJson = """{"contextSize":8192,"temperature":0.2}""") }
        val page = read()
        assertEquals(8192, page.original.budget)
        val chat = core.getChat(id)
        core.saveChat(chat.copy(title = "新标题", overrides = chat.overrides.copy(
            paramsJson = """{"temperature":0.7,"contextSize":8192}""", autoMemorySummaryEveryN = 42)))
        val saved = page.save(core, page.original.copy(budget = 128_000, enabled = false, mode = "override", prompt = "提示"))
        assertEquals("新标题", saved.title)
        assertEquals(42, saved.overrides.autoMemorySummaryEveryN)
        val params = JSONObject(requireNotNull(saved.overrides.paramsJson))
        assertEquals(0.7, params.getDouble("temperature"), 0.001)
        assertEquals(128_000, params.getInt("context_size"))
        assertFalse(params.has("contextSize"))
        val latest = read()
        assertFalse(latest.original.enabled)
        assertEquals("提示", latest.original.prompt)
        val cleared = latest.save(core, latest.original.copy(budget = null)).overrides
        assertNull(SessionPromptWords.budgetOf(cleared.paramsJson))
        assertEquals(0.7, JSONObject(requireNotNull(cleared.paramsJson)).getDouble("temperature"), 0.001)
    }

    @Test fun concurrentContextChangesAreNotOverwrittenAndManualCutoffsCanBeCleared() = runBlocking(Dispatchers.IO) {
        val node = core.appendMessage(id, message("manual"))
        var page = read()
        change { copy(contextStartMessageId = node.id) }
        conflict(page, page.original.copy(prompt = "用户修改"))
        page = read()
        change { copy(prompt = "外部修改") }
        conflict(page, page.original.copy(start = null))
        page = read()
        change { copy(paramsJson = """{"context_size":64000}""") }
        conflict(page, page.original.copy(start = null))
        val latest = read()
        val invalid = latest.original.copy(keep = "2147483648")
        assertFalse(invalid.validKeep)
        assertTrue(runCatching { latest.save(core, invalid) }.exceptionOrNull() is StError.Validation)
        latest.save(core, latest.original.copy(start = null))
        assertNull(core.getChat(id).overrides.contextStartMessageId)
        assertEquals("外部修改", core.getChat(id).overrides.prompt)
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w360dp-h720dp-xhdpi")
class SessionContextPageTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun closeAndBackProtectTheDraftAndOnlyExplicitSaveAppliesIt() {
        compose.activity.actionBar?.hide()
        val (core, id) = contextFixture()
        runBlocking(Dispatchers.IO) {
            core.appendMessage(id, message("a").copy(content = "我们约好在北岸的灯塔见面。"))
            val chat = core.getChat(id)
            core.saveChat(chat.copy(overrides = chat.overrides.copy(lastAutoMemorySummaryAfterMessageId = "a")))
        }
        fun start() = runBlocking(Dispatchers.IO) { core.getChat(id).overrides.contextStartMessageId }
        val visible = mutableStateOf(true)
        compose.setContent { if (visible.value) SessionContextPage(core, id) { visible.value = false } }
        fun cutoff() {
            val text = "从已存记忆处截断"
            compose.waitUntil(12000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(text).performScrollTo().performClick()
            compose.onNodeWithText("有未保存的更改").assertExists()
            assertNull(start())
        }
        cutoff()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/context-anchor.png")
        compose.onNodeWithText("关闭").performClick()
        compose.onNodeWithText("继续编辑").performClick()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("放弃更改").performClick()
        compose.waitForIdle()
        assertFalse(visible.value)
        assertNull(start())
        compose.runOnIdle { visible.value = true }
        cutoff()
        compose.onNodeWithText("恢复完整上下文").performScrollTo().performClick()
        compose.onNodeWithText("保存").assertIsNotEnabled()
        cutoff()
        compose.onNodeWithText("保存").performScrollTo().performClick()
        compose.waitUntil(12000) { !visible.value }
        assertEquals("a", start())
    }
}
