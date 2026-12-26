package com.simpletavern.app.ui

import android.app.Application
import com.simpletavern.app.CoreDatabaseTest
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.stage.ledger.LocalDark
import com.simpletavern.app.stage.pages.GroupEditorPage
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.conversation.GroupSetup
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
class GroupEditorTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var core: SimpleTavernCore
    private val at = "2026-11-02T00:00:00Z"
    private val group = GroupSetup("雾港电台", listOf("lin", "xu"))
    private var saved: ChatSession? = null

    @Before fun setup() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        runBlocking(Dispatchers.IO) {
            core.onProcessStart()
            core.saveCharacter(CharacterCard("lin", "林岚", "夜班记录员", firstMessage = "今晚有雾。", createdAt = at, updatedAt = at))
            core.saveCharacter(CharacterCard("xu", "许秋", "领航员", firstMessage = "{{user}}，该出发了。",
                extraJson = """{"extraFirstMessageEntries":[{"text":"晚安。","chip":true}]}""",
                mvuDirective = "记录里程", createdAt = at, updatedAt = at))
            core.saveCharacter(CharacterCard("lu", "陆明", "旅人", createdAt = at, updatedAt = at))
            core.savePersona(UserPersona("me", "阿羽", createdAt = at, updatedAt = at))
            core.savePreset(ModelPreset("p", "电台预设", """{"model":"test-radio"}""", at, at))
        }
    }

    private fun launch(source: String? = null, edit: String? = null, dark: Boolean = true) {
        compose.setContent {
            CompositionLocalProvider(LocalDark provides dark) {
                GroupEditorPage(core, "lin", source, edit, onSaved = { saved = it }, onClose = {})
            }
        }
        waitFor("发言顺序")
    }

    private fun waitFor(label: String) {
        until("等待“$label”") { compose.onAllNodesWithText(label, substring = true).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun until(action: String, condition: () -> Boolean) {
        try {
            compose.waitUntil(8_000, condition)
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError("$action 超时，当前界面\n" + compose.onRoot().printToString(), timeout)
        }
    }
    private fun row(label: String) = compose.onNodeWithText(label).performScrollTo().performClick()
    private fun tap(label: String) = compose.onNodeWithText(label).performClick()
    private fun field(index: Int, value: String) = compose.onAllNodes(hasSetTextAction())[index].performScrollTo().performTextReplacement(value)
    private fun capture(name: String) {
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }
    private fun finish(): ChatSession {
        tap("保存")
        until("群聊保存") { compose.runOnIdle { saved != null } }
        return checkNotNull(saved)
    }

    @Test fun addAndReorderMembersChoosePersonaAndGreetingWithoutGeneration() {
        launch()
        field(0, "北岸值班室")
        row("添加成员")
        tap("许秋")
        waitFor("已选 2 位成员")
        row("添加成员")
        tap("陆明")
        compose.onNodeWithContentDescription("上移陆明").performScrollTo().performClick()
        capture("group-editor")
        row("我的身份")
        tap("阿羽")
        row("开场白")
        compose.onAllNodesWithText("许秋").onLast().performClick()
        waitFor("默认开场白")
        tap("默认开场白")
        waitFor("许秋 · {{user}}，该出发了。")
        val result = finish()
        assertEquals(listOf("lin", "lu", "xu"), result.memberIds)
        assertEquals("北岸值班室", result.title)
        assertEquals("me", result.userPersonaId)
        runBlocking(Dispatchers.IO) {
            val node = core.pageMessages(result.id, 10, 0).single()
            assertEquals("xu", node.selected?.characterId)
            assertEquals("阿羽，该出发了。", node.selected?.content)
            assertEquals(2, node.candidates.size)
            assertTrue(core.tasks.nonTerminal().isEmpty())
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h680dp-xhdpi")
    fun memberSettingsStayLocalUntilFinalSaveAndKeepFractionalProbability() {
        val original = runBlocking(Dispatchers.IO) { core.saveGroup(group) }
        launch(edit = original.id, dark = false)
        row("许秋")
        waitFor("成员设置")
        capture("group-member")
        field(0, "1.01")
        tap("保存")
        waitFor("发言概率应为")
        field(0, "0.483")
        row("成员预设")
        tap("电台预设")
        row("选择模型")
        tap("test-radio")
        row("加入性格描述")
        tap("保存")
        waitFor("48.3%")
        runBlocking(Dispatchers.IO) { assertEquals(original, core.getChat(original.id)) }
        field(1, "0")
        tap("关闭")
        tap("继续编辑")
        val result = finish()
        assertEquals(original.id, result.id)
        assertEquals(0, result.groupDelayMs)
        assertEquals(GroupMemberSettings(probability = .483, model = "test-radio", presetId = "p",
            includePersonality = false), result.memberSettings["xu"])
    }

    @Test fun copyKeepsTheOriginalAndTakesAnIndependentMemorySnapshot() {
        val source = runBlocking(Dispatchers.IO) {
            val single = core.createChat("lin", userPersonaId = "me")
            val story = core.createScenario("lin", "灯塔", "信号在午夜中断。")
            core.mountScenario(single.id, story.id)
        }
        launch(source = source.id)
        row("添加成员")
        tap("许秋")
        row("纯 AI 模式")
        val result = finish()
        assertTrue(result.isGroup)
        assertNull(result.userPersonaId)
        assertEquals(true, result.overrides.pureAiMode)
        assertEquals(source.id, result.forkedFromChatId)
        runBlocking(Dispatchers.IO) {
            assertEquals(source, core.getChat(source.id))
            val before = core.pageMessages(source.id, 10, 0).single()
            val after = core.pageMessages(result.id, 10, 0).single()
            assertNotEquals(before.id, after.id)
            assertEquals(before.selected?.content, after.selected?.content)
            assertEquals("lin", after.selected?.characterId)
            val copied = checkNotNull(core.readScenarioState(result.id).scenario)
            assertNotEquals(source.overrides.scenarioId, copied.id)
            assertEquals("信号在午夜中断。", copied.content)
            core.editScenarioMemory(result.id, "群里的记录", copied.version, copied.id)
            assertEquals("信号在午夜中断。", core.getMemory(source.id)?.content)
            assertTrue(core.tasks.nonTerminal().isEmpty())
        }
    }

    @Test fun staleGroupShowsConflictAndKeepsDraft() {
        val chat = runBlocking(Dispatchers.IO) { core.saveGroup(group) }
        launch(edit = chat.id)
        field(0, "未保存的标题")
        val updated = runBlocking(Dispatchers.IO) { core.saveGroup(group.copy(title = "已更新的标题"), chat) }
        tap("保存")
        waitFor("原会话已变化")
        compose.onAllNodes(hasSetTextAction())[0].assertTextEquals("未保存的标题")
        assertNull(saved)
        runBlocking(Dispatchers.IO) { assertEquals(updated, core.getChat(chat.id)) }
    }

    @Test fun sameOwnerDoesNotTransferAGroupStoryOrPresetToNewGroups() {
        runBlocking(Dispatchers.IO) {
            val first = core.saveGroup(group.copy(presetId = "p"))
            val mounted = core.mountScenario(first.id, core.createScenario("lin", "航线", "仅旧群可见").id)
            val legacy = core.createChat("lin", isGroup = true, memberIds = listOf("lin", "lu"))
            val next = core.saveGroup(group.copy(memberIds = listOf("lin", "lu")))
            for (chat in listOf(legacy, next)) {
                assertNull(chat.overrides.scenarioId)
                assertNull(chat.overrides.presetId)
                assertNull(core.getMemory(chat.id))
            }
            val reordered = core.saveGroup(group.copy(memberIds = listOf("xu", "lin"), presetId = "p",
                mvu = true, anchorId = "lin", templateId = "xu", systemDepth = 9, systemAtBottom = false), mounted)
            assertEquals("lin", reordered.characterId)
            assertEquals(mounted.overrides.scenarioId, reordered.overrides.scenarioId)
            assertEquals("lin", reordered.overrides.groupMvuAnchorCharacterId)
            assertEquals("xu", reordered.overrides.groupMvuTemplateCharacterId)
            assertEquals("记录里程", reordered.overrides.mvuDirective)
            assertEquals(9, reordered.groupSystemInjectDepth)
            assertFalse(reordered.groupSystemAlwaysAtBottom)
        }
    }

    @Test fun invalidSelectionsAndChangedOpeningsCannotCreatePartialChats() {
        runBlocking(Dispatchers.IO) {
            val original = core.listChats()
            for (bad in listOf(group.copy(memberIds = listOf("lin")), group.copy(memberIds = listOf("lin", "lin")),
                group.copy(memberIds = listOf("lin", "missing")), group.copy(anchorId = "lu"), group.copy(templateId = "lu"),
                group.copy(delayMs = 60_001), group.copy(systemDepth = -1), group.copy(presetId = "missing"),
                group.copy(memberSettings = mapOf("lin" to GroupMemberSettings(probability = Double.NaN))),
                group.copy(opening = GroupSetup.Opening("xu", 1, "旧首句")))) {
                assertTrue(runCatching { core.saveGroup(bad) }.exceptionOrNull() is StError)
            }
            assertEquals(original, core.listChats())
        }
    }
}
