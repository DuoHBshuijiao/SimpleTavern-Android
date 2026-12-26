package com.simpletavern.app.stage.pages

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.CoreDatabaseTest
import com.simpletavern.app.stage.ledger.*
import androidx.lifecycle.ViewModelProvider
import com.simpletavern.app.ui.Workspace
import com.simpletavern.app.ui.LocalCore
import com.simpletavern.core.api.*
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w360dp-h780dp-xhdpi")
class ContentRulesPageTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun waitFor(text: String) {
        compose.waitUntil(12_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }
    private fun tap(text: String) = compose.onNodeWithText(text).performClick()
    private fun shot(name: String, dialog: Boolean = false) {
        compose.waitForIdle()
        val node = if (dialog) compose.onNode(isDialog()) else compose.onRoot()
        node.captureRoboImage("build/outputs/roborazzi/$name.png")
    }


    private lateinit var core: SimpleTavernCore
    private lateinit var sessions: ContentRuleSessions
    private lateinit var chat: ChatSession
    private val at = "2026-11-02T00:00:00Z"
    private fun <T> io(block: suspend () -> T): T = runBlocking(Dispatchers.IO) { block() }
    private fun row(label: String) = compose.onNodeWithText(label).performScrollTo().performClick()
    private fun await(check: () -> Boolean) {
        compose.waitUntil(12_000) { shadowOf(Looper.getMainLooper()).idle(); check() }
    }

    @Before fun setup() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        io {
            core.onProcessStart()
            core.saveCharacter(CharacterCard("lin", "林岚", createdAt = at, updatedAt = at))
            chat = core.createChat("lin", "港口电台", useOpeningMessage = false)
        }
        compose.runOnIdle { sessions = ViewModelProvider(compose.activity)[ContentRuleSessions::class.java] }
    }

    private fun mount(dark: Boolean = false, scale: Float = 1f) {
        compose.setContent {
            CompositionLocalProvider(LocalDark provides dark, LocalCore provides core,
                LocalDensity provides Density(LocalDensity.current.density, scale)) { Workspace(core) }
        }
        waitFor("港口电台")
    }


    private val clock = ContentRegexRule("clock", "提取时间", pattern = """\[时间：(.*?)\]""",
        action = "extract_and_replace", extractSource = "capture_group", extractGroupIndex = 1,
        replacement = "$1", roles = setOf(ChatRole.assistant), order = 1)
    private val role = ContentRegexRule("nick", "称呼替换", pattern = "旅人", action = "replace",
        replacement = "听众", visualOnly = true, order = 2)
    private val raw = "[时间：傍晚] 旅人，欢迎回到港口。"
    private val draft get() = checkNotNull(sessions.editor)
    private fun draftReady() = await { sessions.editor?.busy == false }
    private fun button(label: String) = compose.onNodeWithContentDescription(label).performClick()
    private fun input(i: Int, text: String) = compose.onAllNodes(hasSetTextAction())[i].performTextReplacement(text)
    private fun seed() = io {
        val global = core.loadContentRegex(ContentRegexScope.GLOBAL)
        core.saveContentRegex(global, ContentRegexEdit(listOf(ContentRegexRule("tags", "移除旁白标记", pattern = "</?旁白>"))))
        core.saveCharacterContentRegexRules("lin", listOf(clock, role), emptyList())
        core.appendMessage(chat.id, MessageCandidate("q", ChatRole.user, "旅人准备好了", createdAt = at))
        core.appendMessage(chat.id, MessageCandidate("a", ChatRole.assistant, raw, createdAt = at))
    }

    @Test fun globalDraftValidatesBeforeStagingAndCommitsOnlyOnListSave() {
        mount()
        button("设置")
        waitFor("全局正文正则")
        row("全局正文正则")
        draftReady()
        tap("新建规则")
        input(0, "隐藏备注")
        input(1, "(")
        tap("添加")
        await { draft.problem != null }
        assertNotNull(draft.fields)
        input(1, """\[注释\](.*?)\[/注释\]""")
        tap("试运行")
        input(0, "早安[注释]备忘[/注释]")
        tap("运行")
        await { draft.result != null }
        assertEquals("早安", draft.result?.displayText)
        tap("关闭")
        tap("添加")
        await { draft.fields == null }
        assertTrue(io { core.loadContentRegex(ContentRegexScope.GLOBAL).edit.rules.isEmpty() })
        tap("保存")
        await { sessions.editor == null }
        assertEquals("隐藏备注", io { core.effectiveContentRegexRules(chat.id).single().name })
    }

    @Test fun sessionUsesLatestOriginalAndRefreshesVisibleMessagesWithoutRewritingThem() {
        seed()
        mount()
        tap("港口电台")
        waitFor("傍晚 听众")
        button("会话设置")
        waitFor("正文正则…")
        row("正文正则…")
        draftReady()
        assertTrue(draft.edit.inherit)
        shot("regex-list")
        tap("试运行")
        tap("取最近一条")
        await { draft.sample.text == raw }
        tap("运行")
        await { draft.result != null }
        assertEquals("傍晚 听众，欢迎回到港口。", draft.result?.displayText)
        assertEquals(raw, draft.result?.persistedText)
        assertEquals("傍晚", draft.result?.extractedItems?.single()?.value)
        shot("regex-trial")
        compose.onAllNodes(hasScrollToIndexAction())[0].performScrollToIndex(0)
        tap("用户")
        assertNull(draft.result)
        tap("取最近一条")
        await { draft.sample.text == "旅人准备好了" }
        tap("运行")
        await { draft.result != null }
        assertEquals("听众准备好了", draft.result?.displayText)
        tap("关闭")
        tap("1. 移除旁白标记")
        compose.onAllNodesWithText("删除规则").assertCountEquals(0)
        tap("关闭")
        tap("2. 提取时间")
        shot("regex-editor")
        tap("关闭")
        tap("全部关闭")
        tap("排序")
        button("上移称呼替换")
        tap("完成排序")
        assertEquals(listOf("tags", "nick", "clock"), draft.rows.map { it.id })
        tap("保存")
        await { sessions.editor == null }
        tap("关闭")
        waitFor("旅人，欢迎回到港口")
        val snapshot = io { core.loadContentRegex(ContentRegexScope.SESSION, chat.id) }
        assertTrue(snapshot.edit.inherit)
        assertTrue(snapshot.effectiveRules.none { it.enabled })
        assertEquals(raw, io { core.pageMessages(chat.id, 10, 0).last().selected!!.content })
        assertTrue(io { core.listContentRegexRecords(chat.id).isEmpty() })
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h680dp-xhdpi")
    fun narrowRoleSheetConfirmsBeforeDeleteOrDiscardAndMergesACharacterForm() {
        seed()
        val original = io { core.getCharacter("lin") }
        mount(dark = true, scale = 1.35f)
        button("林岚的角色操作")
        waitFor("角色正文正则")
        row("角色正文正则")
        draftReady()
        shot("regex-compact")
        tap("1. 提取时间")
        row("删除规则")
        row("取消")
        row("删除规则")
        row("确认删除")
        assertEquals(listOf(role), draft.rows)
        tap("关闭")
        tap("继续编辑")
        tap("保存")
        await { sessions.editor == null }
        io {
            core.saveCharacterForm(original.copy(description = "电台主持人"), original, CharacterSettings(), CharacterSettings())
            assertEquals(listOf(role), core.characterContentRegexRules("lin"))
            assertEquals("电台主持人", core.getCharacter("lin").description)
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w780dp-h360dp-land-xhdpi")
    fun wideSessionCopyKeepsSwitchesAndOrderAndCanReturnToInheritance() {
        seed()
        mount()
        fun open() {
            compose.runOnIdle { sessions.open(core, ContentRegexScope.SESSION, chat.id, chat.title) }
            draftReady()
        }
        open()
        button("启用提取时间")
        tap("排序")
        shot("regex-wide")
        button("上移提取时间")
        tap("完成排序")
        tap("1. 提取时间")
        input(0, "本地提取")
        tap("应用")
        await { draft.fields == null }
        assertFalse(draft.edit.inherit)
        assertFalse(draft.rows.first().enabled)
        tap("保存")
        await { sessions.editor == null }
        assertEquals("提取时间", io { core.characterContentRegexRules("lin").first().name })
        open()
        assertEquals("本地提取", draft.rows.first().name)
        compose.onAllNodes(hasScrollToIndexAction())[0].performScrollToIndex(draft.rows.size + 1)
        row("恢复跟随角色")
        tap("确认恢复")
        assertTrue(draft.edit.inherit)
        assertEquals("提取时间", draft.rows[1].name)
        assertTrue(draft.rows[1].enabled)
        tap("保存")
        await { sessions.editor == null }
        assertTrue(io { core.loadContentRegex(ContentRegexScope.SESSION, chat.id).edit.inherit })
    }

    @Test fun globalSearchCanLocateHiddenTextAndEditTheOriginalWithoutSwitchingVersion() {
        val rawText = "雨夜里传来鲸鸣。"
        io {
            core.saveSessionContentRegexRules(chat.id, listOf(ContentRegexRule("hide", pattern = ".+")), emptyList())
            core.appendMessage(chat.id, MessageCandidate("a", ChatRole.assistant, rawText, createdAt = at))
        }
        mount()
        button("搜索全部会话")
        input(0, "鲸鸣")
        waitFor("已找到 1 条消息")
        compose.onAllNodesWithText("鲸鸣", substring = true).onLast().performClick()
        waitFor("原文预览")
        compose.onAllNodesWithText(rawText, substring = true).onLast().assertIsDisplayed()
        button("关闭搜索")
        waitFor("正文已被正则隐藏")
        shot("regex-hidden")
        tap("正文已被正则隐藏")
        waitFor("复制原文")
        compose.onAllNodesWithText("复制正文").assertCountEquals(0)
        row("编辑")
        waitFor("编辑第 1 条消息")
        compose.onNode(hasSetTextAction()).assertTextContains(rawText)
    }

    @Test fun longSampleAndBadGroupReturnFeedbackWhileRetainingDraft() {
        seed()
        mount()
        compose.runOnIdle { sessions.open(core, ContentRegexScope.SESSION, chat.id, chat.title) }
        draftReady()
        tap("2. 提取时间")
        compose.runOnIdle { draft.fields = draft.fields!!.copy(group = "7") }
        tap("应用")
        waitFor("提取分组不存在")
        compose.runOnIdle { draft.fields = draft.fields!!.copy(group = "1") }
        tap("试运行")
        compose.runOnIdle { draft.updateSample(RuleSample("观察".repeat(5001))) }
        compose.onAllNodes(hasScrollToIndexAction())[0].performScrollToIndex(1)
        tap("运行")
        waitFor("样例超过")
        compose.runOnIdle { draft.updateSample(RuleSample("观察".repeat(1500) + raw)) }
        tap("运行")
        await { draft.result != null }
        assertEquals("傍晚", draft.result?.extractedItems?.single()?.value)
        compose.waitForIdle()
        tap("关闭")
        tap("关闭")
        assertTrue(draft.edit.inherit)
        assertFalse(draft.dirty)
    }

    @Test fun staleSaveKeepsDraftUntilUserConfirmsReload() {
        seed()
        mount()
        compose.runOnIdle { sessions.open(core, ContentRegexScope.SESSION, chat.id, chat.title) }
        draftReady()
        compose.runOnIdle { draft.depth = "0" }
        tap("保存")
        waitFor("会话扫描深度须为")
        compose.runOnIdle { draft.depth = "9" }
        tap("全部关闭")
        io {
            val snapshot = core.loadContentRegex(ContentRegexScope.SESSION, chat.id)
            core.saveContentRegex(snapshot, snapshot.edit.copy(depth = 8))
        }
        tap("保存")
        waitFor("草稿已保留")
        assertEquals("9", draft.depth)
        tap("重新读取")
        tap("取消")
        assertTrue(draft.rows.none { it.enabled })
        tap("重新读取")
        tap("丢弃更改")
        await { draft.depth == "8" }
        assertFalse(draft.dirty)
    }
}
