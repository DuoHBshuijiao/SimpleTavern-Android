package com.simpletavern.app.ui

import android.app.Application
import com.simpletavern.app.CoreDatabaseTest
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.activity.ComponentActivity
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.stage.ledger.LocalDark
import com.simpletavern.app.stage.ledger.Palette
import com.simpletavern.app.stage.pages.ReaderPrefs
import androidx.compose.ui.graphics.luminance
import com.simpletavern.app.stage.pages.PersonaActions
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.*
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w393dp-h852dp-xhdpi")
class WorkspaceTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var core: SimpleTavernCore
    private val dark = mutableStateOf(true)
    private val at = "2026-11-02T00:00:00Z"

    @Before fun open() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        runBlocking(Dispatchers.IO) { core.onProcessStart() }
    }

    private fun launch(seed: Boolean = true, fontScale: Float = 1f, variant: Boolean = false) {
        if (seed) runBlocking(Dispatchers.IO) {
            core.savePersona(UserPersona("me", "旅人", createdAt = at, updatedAt = at))
            PersonaActions.setDefault(core, "me")
            core.saveCharacter(CharacterCard("b", "温屿", "给旧地图做批注的人", createdAt = at, updatedAt = at))
            core.saveCharacter(CharacterCard("c", "夏弦", "收集深夜电台的修理师", createdAt = at, updatedAt = at))
            core.saveCharacter(CharacterCard("a", "林岚", "山脊观测站的夜班记录员",
                firstMessage = "林岚把星图转向北窗，铅笔圈刚好套住山脊上的缺口。\n\n「那是我画的。十二年前，有人用这里发过一条没有收到回信的讯号。」",
                createdAt = at, updatedAt = at))
            core.createChat("a", "没有寄出的明信片")
            core.createChat("a", "雾线整理笔记")
            val id = core.createChat("a", "山脊观测站 · 深夜来信").id
            core.appendMessage(id, MessageCandidate("q", ChatRole.user, "「那我们今晚把它听完。」我关了桌灯，把椅子挪到收音机旁。", createdAt = at))
            core.appendMessage(id, MessageCandidate("r", ChatRole.assistant, "指针刚碰到红线，杂音便退了下去。林岚没有说话，只在记录纸上写下时间。\n\n**23:17，北窗。** 第一声像潮水，第二声像有人在敲门。", reasoningContent = "检查频率。", createdAt = at))
            if (variant) core.addCandidate(core.pageMessages(id, 10, 0).last().id,
                MessageCandidate("alt", ChatRole.assistant, "来自海岸的另一处信号。", createdAt = at), select = false)
        }
        compose.setContent {
            CompositionLocalProvider(LocalDark provides dark.value, LocalCore provides core, LocalDensity provides Density(LocalDensity.current.density, fontScale)) { Workspace(core) }
        }
    }

    private fun waitFor(text: String) {
        try {
            compose.waitUntil(12000) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError("没有等到 $text\n" + compose.onRoot().printToString(), timeout)
        }
    }
    private fun shot(name: String) {
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }

    @Test fun narrationUsesUprightThemedText() {
        val text = formatted("*窗外下起了雨。*\n\n**你好**", Color.Magenta)
        Assert.assertEquals("窗外下起了雨。\n\n你好", text.text)
        Assert.assertEquals(Color.Magenta, text.spanStyles.first().item.color)
        Assert.assertEquals(FontStyle.Normal, text.spanStyles.first().item.fontStyle)
    }

    private fun openChat() {
        launch()
        waitFor("山脊观测站 · 深夜来信")
        compose.onNodeWithText("山脊观测站 · 深夜来信").performClick()
        waitFor("发送消息…")
    }

    @Test fun searchingOtherVersionsNeverChangesTheConversationWithoutConfirmation() {
        launch(variant = true)
        waitFor("山脊观测站 · 深夜来信")
        compose.onNodeWithText("山脊观测站 · 深夜来信").performClick()
        waitFor("发送消息…")
        fun searchVersion() {
            compose.onNodeWithContentDescription("搜索当前会话").performClick()
            compose.onNode(hasSetTextAction()).performTextInput("海岸")
            waitFor("设为当前版本")
        }
        searchVersion()
        shot("version-preview")
        compose.onNodeWithContentDescription("关闭搜索").performClick()
        compose.onNodeWithText("来自海岸", substring = true).assertDoesNotExist()
        compose.onNodeWithText("指针刚碰到", substring = true).assertIsDisplayed()
        searchVersion()
        compose.onNodeWithText("设为当前版本").performClick()
        compose.waitUntil(8000) { compose.onAllNodesWithText("设为当前版本").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithContentDescription("关闭搜索").performClick()
        compose.onNodeWithText("来自海岸", substring = true).assertIsDisplayed()
    }

    @Test fun searchNavigatesInPlaceAndKeepsDraft() {
        openChat()
        compose.onNode(hasSetTextAction()).performTextInput("待续")
        compose.onNodeWithContentDescription("搜索当前会话").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("北窗")
        waitFor("1 / 2")
        compose.onNodeWithContentDescription("下一处").performClick()
        waitFor("2 / 2")
        shot("find")
        compose.onNodeWithContentDescription("下一处").performClick()
        waitFor("1 / 2")
        compose.onNodeWithContentDescription("关闭搜索").performClick()
        compose.onNodeWithText("待续").assertIsDisplayed()
    }

    @Test fun reopenedFullDraftUsesPrivateStorageAndRestoresAttachmentsOnSave() {
        runBlocking(Dispatchers.IO) {
            core.saveCharacter(CharacterCard("a", "林岚", createdAt = at, updatedAt = at))
            val id = core.createChat("a", "待发记录").id
            val file = core.importChatAttachment(id, "北窗".toByteArray(), "记录.txt", "text/plain")
            core.saveChatDraft(core.openChatDraft(id), 1, ChatDraft(
                current = ComposerValue("原稿", 1, files = listOf(file)),
                expanded = ComposerValue("全屏续写", 2),
            ))
        }
        launch(seed = false)
        waitFor("草稿")
        compose.onNodeWithText("待发记录").performClick()
        waitFor("编辑草稿")
        compose.onNodeWithText("全屏续写").assertIsDisplayed()
        compose.onNodeWithText("保存").performClick()
        waitFor("记录.txt")
        compose.onNodeWithText("全屏续写").assertIsDisplayed()
        shot("restored-draft")
        compose.onNodeWithText("记录.txt", substring = true).performClick()
        waitFor("北窗")
        compose.onNodeWithText("关闭").performClick()
        compose.onNodeWithContentDescription("移除附件").performClick()
        compose.onNode(hasSetTextAction()).performTextClearance()
        compose.onNodeWithContentDescription("返回会话列表").performClick()
        compose.waitUntil(10000) { compose.onAllNodesWithText("草稿").fetchSemanticsNodes().isEmpty() }
    }

    @Test fun quickExitBeforeDebouncePersistsLastEditAndKeepsChatsSeparate() {
        openChat()
        val id = runBlocking(Dispatchers.IO) { core.listChats().single { it.title.contains("深夜来信") }.id }
        compose.onNode(hasSetTextAction()).performTextInput("手稿末行")
        compose.onNodeWithContentDescription("返回会话列表").performClick()
        waitFor("草稿")
        compose.onNodeWithText("雾线整理笔记").performClick()
        waitFor("发送消息…")
        compose.onNodeWithText("手稿末行").assertDoesNotExist()
        compose.onNodeWithContentDescription("返回会话列表").performClick()
        waitFor("深夜来信")
        val saved = runBlocking(Dispatchers.IO) { core.openChatDraft(id).initial }
        Assert.assertEquals("手稿末行", saved.current.text)
        Assert.assertEquals(4, saved.current.end)
    }

    @Test fun oldResultOpensOutsideFirstWindowThenReturnsToSameGlobalQuery() {
        runBlocking(Dispatchers.IO) {
            core.saveCharacter(CharacterCard("a", "林岚", firstMessage = "风穿过冬日的塔楼。", createdAt = at, updatedAt = at))
            val id = core.createChat("a", "城北往事").id
            repeat(100) {
                core.appendMessage(id, MessageCandidate("q$it", ChatRole.user, "第${it + 1}封信", createdAt = at))
            }
        }
        launch(seed = false)
        waitFor("城北往事")
        compose.onNodeWithContentDescription("搜索全部会话").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("塔楼")
        waitFor("已找到 1 条消息")
        compose.onAllNodesWithText("塔楼", substring = true).onLast().performClick()
        waitFor("1 / 1")
        compose.onAllNodesWithText("风穿过冬日", substring = true).onLast().assertIsDisplayed()
        compose.onNodeWithContentDescription("返回搜索结果").performClick()
        waitFor("已找到 1 条消息")
        compose.onNode(hasSetTextAction()).assertTextContains("塔楼")
        shot("return-search")
    }

    @Test fun expandedEditorReaderAndStoryShortcut() {
        openChat()
        compose.onNode(hasSetTextAction()).performTextInput("写到这里")
        compose.onNodeWithContentDescription("全屏编辑草稿").performClick()
        compose.onNodeWithText("编辑草稿").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput("，继续。")
        compose.onNodeWithText("查找").performClick()
        shot("draft")
        compose.onNodeWithText("保存").performClick()
        compose.onNodeWithText("写到这里，继续。").assertIsDisplayed()
        compose.onNodeWithText("北窗。", substring = true).performClick()
        compose.onNodeWithText("全屏阅读").performClick()
        compose.onNodeWithText("阅读设置").performClick()
        compose.onNodeWithText("宽松").performClick()
        shot("read")
        compose.onNodeWithText("默认").performClick()
        compose.onNodeWithText("关闭").performClick()
        compose.onNodeWithContentDescription("情景记忆").performClick()
        waitFor("新建情景")
        compose.onNodeWithText("关闭").performClick()
        compose.onNodeWithText("写到这里，继续。").assertIsDisplayed()
    }

    @Test fun missingModelKeepsTheEditedMessageAndLaterReplies() {
        openChat()
        compose.onNodeWithText("把椅子", substring = true).performClick()
        compose.onNodeWithText("编辑").performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("修改过的新台词。")
        compose.onNodeWithText("保存并发送").performClick()
        compose.onAllNodesWithText("保存并发送").onLast().performClick()
        waitFor("会话模型")
        compose.onNodeWithText("完成").performClick()
        compose.onNodeWithText("修改过的新台词。").assertIsDisplayed()
        compose.onNodeWithText("关闭").performClick()
        compose.onNodeWithText("不保存").performClick()
        compose.onNodeWithText("把椅子", substring = true).assertExists()
        compose.onNodeWithText("指针", substring = true).assertExists()
    }

    @Test fun themeColorsPersistAndKeepLegiblePrimaryActions() {
        fun contrast(a: Color, b: Color): Float {
            val l = a.luminance()
            val r = b.luminance()
            return (maxOf(l, r) + .05f) / (minOf(l, r) + .05f)
        }
        Palette.entries.forEach {
            Assert.assertTrue(it.key, contrast(it.fill, it.foreground) >= 4.5f)
            Assert.assertTrue(it.key, contrast(it.light, Color.White) >= 4.5f)
        }
        launch()
        waitFor("深夜来信")
        compose.onNodeWithContentDescription("设置").performClick()
        compose.onNodeWithText("鼠尾草").performScrollTo().performClick()
        compose.runOnIdle {
            ReaderPrefs.load(compose.activity)
            Assert.assertEquals(Palette.GREEN, ReaderPrefs.palette)
        }
        compose.onNodeWithText("关闭").performClick()
        compose.onNodeWithText("山脊观测站 · 深夜来信").performClick()
        waitFor("发送消息…")
        shot("sage")
        compose.runOnIdle { ReaderPrefs.choosePalette(compose.activity, Palette.ROSE) }
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h740dp-xhdpi")
    fun smallWindowWithDoubleFont() {
        dark.value = false
        launch(fontScale = 2f)
        waitFor("深夜来信")
        compose.onNodeWithText("山脊观测站 · 深夜来信").performScrollTo().performClick()
        waitFor("发送消息…")
        compose.onNodeWithText("发送").assertIsDisplayed()
        compose.onNodeWithContentDescription("全屏编辑草稿").assertIsDisplayed()
        compose.onNodeWithContentDescription("会话模型，选择模型").assertIsDisplayed()
        shot("large-font")
    }

    @Test fun globalSearchOpensHighlightedText() {
        launch()
        waitFor("深夜来信")
        compose.onNodeWithContentDescription("搜索全部会话").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("退了下去")
        waitFor("已找到 1 条消息")
        compose.onAllNodesWithText("退了下去", substring = true).onLast().performClick()
        waitFor("1 / 1")
        compose.onNodeWithContentDescription("关闭搜索").performClick()
        compose.onNodeWithText("退了下去", substring = true).assertIsDisplayed()
    }

    @Test fun unfinishedPresetIsProtectedAcrossBackAndDismiss() {
        openChat()
        compose.onNodeWithContentDescription("会话模型，选择模型").performClick()
        waitFor("新建预设")
        compose.onNodeWithText("新建预设").performClick()
        compose.onAllNodes(hasSetTextAction()).onFirst().performTextInput("临时名称")
        compose.onNodeWithText("返回").performClick()
        waitFor("预设尚未保存")
        compose.onNodeWithText("继续编辑").performClick()
        compose.onNodeWithText("临时名称").assertExists()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        waitFor("放弃修改")
        compose.onNodeWithText("放弃修改").performClick()
        waitFor("还没有模型预设")
        compose.onNodeWithText("完成").performClick()
        waitFor("发送消息…")
    }

    @Test fun aNewChatCanCombinePersonaAndAlternateOpeningWithoutOfferingDrafts() {
        runBlocking(Dispatchers.IO) {
            core.savePersona(UserPersona("someone", "候鸟", createdAt = at, updatedAt = at))
            core.saveCharacter(CharacterCard("host", "信使", firstMessage = "普通开场",
                extraJson = """{"extraFirstMessageEntries":[{"text":"未定稿","chip":false},{"text":"来自大海","chip":true}]}""",
                createdAt = at, updatedAt = at))
        }
        launch(seed = false)
        waitFor("信使")
        compose.onNodeWithContentDescription("信使的角色操作").performClick()
        compose.onNodeWithText("使用其他身份新建会话").performClick()
        waitFor("来自大海")
        compose.onNodeWithText("未定稿").assertDoesNotExist()
        compose.onNodeWithText("来自大海").performClick()
        waitFor("候鸟")
        compose.onNodeWithText("候鸟").performClick()
        waitFor("发送消息…")
        compose.onNodeWithText("来自大海").assertIsDisplayed()
        runBlocking(Dispatchers.IO) { Assert.assertEquals("someone", core.listChats().single().userPersonaId) }
    }

    @Test fun phone() {
        launch()
        waitFor("深夜来信")
        shot("list")
        compose.onNodeWithText("山脊观测站 · 深夜来信").performClick()
        waitFor("指针")
        shot("chat")
        compose.onNodeWithText("思考 ·", substring = true).performClick()
        compose.onNodeWithText("检查频率。").assertExists()
        compose.onNode(hasSetTextAction()).performTextInput("草稿")
        compose.onNodeWithContentDescription("返回会话列表").performClick()
        waitFor("温屿")
        compose.onNodeWithText("温屿").performClick()
        compose.onNodeWithText("新建会话").performClick()
        waitFor("发第一条消息")
        compose.onNodeWithText("草稿").assertDoesNotExist()
        compose.onNodeWithContentDescription("返回会话列表").performClick()
        compose.onNodeWithText("林岚").performClick()
        waitFor("深夜来信")
        compose.onNodeWithText("山脊观测站 · 深夜来信").performClick()
        waitFor("草稿")
        compose.onNodeWithText("发送").performClick()
        waitFor("新建预设")
        shot("models")
        compose.onNodeWithText("新建预设").performClick()
        compose.onNodeWithText("保存").performScrollTo().performClick()
        waitFor("还差")
        compose.onNodeWithText("还差", substring = true).assertIsDisplayed()
        shot("preset-error")
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-xhdpi")
    fun compact() {
        dark.value = false
        launch(false)
        waitFor("开始第一段对话")
        shot("empty")
        compose.onNodeWithContentDescription("设置").performClick()
        waitFor("搜索全部会话")
        shot("settings")
        compose.onNodeWithText("关闭").performClick()
        compose.onNodeWithText("新建角色").performClick()
        waitFor("新角色")
        compose.onNodeWithText("保存").assertIsDisplayed()
        shot("edit")
        compose.onAllNodes(hasSetTextAction()).onFirst().performTextInput("测试角色")
        compose.onNodeWithText("关闭").performClick()
        compose.onNodeWithText("有未保存的更改").assertExists()
        compose.onNodeWithText("不保存").performClick()
        waitFor("开始第一段对话")
    }

    @Test @Config(qualifiers = "zh-rCN-w740dp-h320dp-land-mdpi")
    fun landscape() {
        launch(fontScale = 1.3f)
        waitFor("角色列表")
        compose.onNodeWithText("林岚").performClick()
        waitFor("深夜来信")
        compose.onNodeWithText("山脊观测站 · 深夜来信").assertIsDisplayed()
        shot("landscape")
        compose.onNodeWithText("山脊观测站 · 深夜来信").performClick()
        waitFor("发送消息")
        compose.onNodeWithText("发送").assertIsDisplayed()
        compose.onNodeWithText("思考 ·", substring = true).assertIsDisplayed()
        shot("landscape-chat")
    }

    @Test @Config(qualifiers = "zh-rCN-w1024dp-h768dp-land-mdpi")
    fun tablet() {
        dark.value = false
        launch()
        waitFor("深夜来信")
        compose.onNodeWithText("山脊观测站 · 深夜来信").performClick()
        waitFor("指针")
        compose.onNodeWithText("角色列表").assertIsDisplayed()
        shot("wide")
    }
}
