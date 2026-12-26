package com.simpletavern.app.ui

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
import com.simpletavern.app.stage.session.*
import com.simpletavern.core.data.Jsonx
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
class WebSearchUiTest : CoreDatabaseTest() {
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
    private lateinit var id: String
    private val at = "2026-11-02T00:00:00Z"
    private fun <T> io(block: suspend () -> T): T = runBlocking(Dispatchers.IO) { block() }
    private fun row(label: String) = compose.onNodeWithText(label).performScrollTo().performClick()
    private fun globe() = compose.onNodeWithContentDescription("联网搜索")
    private fun waitForButton(label: String) {
        compose.waitUntil(14_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty()
        }
    }
    private fun candidate(name: String, content: String, task: String, frame: String? = null,
                          calls: String? = null) = MessageCandidate(name, ChatRole.assistant, content,
        generationMetadataJson = Jsonx.encode(GenerationMetadata(requestId = "req-$name", generationTaskId = task,
            search = frame?.let { NativeSearchTrace("gemini_generate_content", it) })), createdAt = at, toolCallsJson = calls)

    private fun setup(paid: Boolean = true, isGroup: Boolean = false) {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        io {
            core.onProcessStart()
            val cfg = """{"protocol":"gemini_generate_content","baseUrl":"https://generativelanguage.googleapis.com","model":"gemini-2.5-flash"}"""
            core.savePreset(ModelPreset("lighthouse", "灯塔观测", cfg, at, at))
            core.setProviderCredential("lighthouse", "fake-model-secret")
            core.saveCharacter(CharacterCard("lin", "林岚", createdAt = at, updatedAt = at))
            if (isGroup) core.saveCharacter(CharacterCard("bo", "周泊", createdAt = at, updatedAt = at))
            val chat = core.createChat("lin", "港口电台", isGroup, if (isGroup) listOf("lin", "bo") else emptyList(),
                useOpeningMessage = false)
            core.saveChat(chat.copy(overrides = chat.overrides.copy(presetId = "lighthouse")))
            id = chat.id
            if (paid) {
                val snapshot = core.loadSearchSettings()
                core.saveSearchSettings(snapshot, SearchSettingsEdit("tavily", snapshot.options,
                    mapOf("tavily" to "fake-access-test-key")))
            }
        }
    }

    private fun show(dark: Boolean = false, scale: Float = 1f, group: Boolean = false) {
        compose.setContent {
            CompositionLocalProvider(LocalDark provides dark, LocalCore provides core,
                LocalDensity provides Density(LocalDensity.current.density, scale)) { Workspace(core) }
        }
        if (group) { waitFor("群聊"); tap("群聊") }
        waitFor("港口电台")
        tap("港口电台")
        waitForButton("联网搜索")
    }

    @Test fun consentIsVisibleCanBeRevokedAndNeverTravelsWithTheDraft() {
        setup()
        show()
        globe().assertIsNotSelected().performClick()
        waitFor("开启联网")
        shot("search-google")
        row("第三方")
        waitFor("Tavily")
        compose.onNodeWithText("fake-", substring = true).assertDoesNotExist()
        row("开启联网")
        globe().assertIsSelected()
        shot("search-composer")
        globe().performClick()
        waitFor("Tavily")
        row("关闭联网")
        globe().assertIsNotSelected().performClick()
        waitFor("开启联网")
        row("开启联网")
        globe().assertIsSelected()
        compose.onNodeWithContentDescription("返回会话列表").performClick()
        waitFor("港口电台")
        tap("港口电台")
        waitForButton("联网搜索")
        globe().assertIsNotSelected()
    }

    @Test fun noCredentialCannotConfirmAndEditorReturnsToTheChosenService() {
        setup(false)
        show()
        globe().performClick()
        waitFor("开启联网")
        row("第三方")
        waitFor("配置所选搜索服务")
        compose.onNodeWithText("开启联网").assertDoesNotExist()
        row("配置搜索服务")
        waitFor("第三方搜索服务")
        tap("关闭")
        waitFor("配置所选搜索服务")
        compose.onNodeWithText("开启联网").assertDoesNotExist()
        tap("关闭")
        globe().assertIsNotSelected()
    }

    @Test fun eachGroupMemberGetsAnExplicitRoute() {
        setup(isGroup = true)
        show(true, group = true)
        globe().performClick()
        waitFor("各成员使用的服务")
        waitFor("林岚 · Google 搜索")
        waitFor("周泊 · Google 搜索")
        row("第三方")
        waitFor("林岚 · Tavily")
        waitFor("周泊 · Tavily")
        shot("search-group")
        row("开启联网")
        globe().assertIsSelected()
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h720dp-xhdpi")
    fun darkNarrowConversationShowsCitationsAndSwipingDropsOldEvidence() {
        setup()
        val frame = """[{"webSearchQueries":["北岸灯塔 开放时间"],"groundingChunks":[{"web":{"title":"北岸灯塔参观指南","uri":"https://harbor.example/visit"}},{"web":{"title":"海事博物馆 · 冬季开放时间与临时闭馆安排","uri":"https://museum.example/hours"}}],"groundingSupports":[{"segment":{"text":"周末可以登塔。"},"groundingChunkIndices":[0]}]}]"""
        io {
            core.appendMessage(id, MessageCandidate("q", ChatRole.user, "周末可以去灯塔吗？", createdAt = at))
            val node = core.appendMessage(id, candidate("v1", "周末可以登塔，出发前记得看闭馆公告。", "first", frame))
            core.addCandidate(node.id, candidate("v2", "我们还可以去看海。", "second"), select = false)
        }
        show(true, 1.25f)
        waitFor("2 个来源")
        shot("search-reply")
        tap("2 个来源")
        waitFor("北岸灯塔参观指南")
        tap("北岸灯塔参观指南")
        waitFor("对应引文")
        shot("search-citations", true)
        compose.onNodeWithContentDescription("关闭搜索来源").performClick()
        compose.onNodeWithContentDescription("下一个版本").performClick()
        waitFor("我们还可以去看海")
        compose.onNodeWithText("2 个来源").assertDoesNotExist()
        compose.onNodeWithContentDescription("上一个版本").performClick()
        waitFor("2 个来源")
    }

    @Test fun aToolResultIsTakenFromTheMatchingCallNotFromAssistantText() {
        setup()
        io {
            val call = """[{"id":"s","type":"function","function":{"name":"web_search","arguments":"{}"}}]"""
            core.appendMessage(id, candidate("batch", "", "request", calls = call))
            val record = Jsonx.encode(WebSearchResult(provider = "brave",
                hits = listOf(WebSearchHit("海事图鉴", "https://harbor.example/lights", "南岸灯塔记录"))))
            core.appendMessage(id, MessageCandidate("tool", ChatRole.tool, "https://untrusted.example",
                createdAt = at, toolCallId = "s", toolRecordJson = record))
            val node = core.appendMessage(id, candidate("reply", "先看南岸的记录。", "request"))
            core.addCandidate(node.id, candidate("other", "稍等一会儿。", "other-task"), select = false)
        }
        show()
        waitFor("1 个来源")
        tap("1 个来源")
        waitFor("海事图鉴")
        tap("海事图鉴")
        waitFor("南岸灯塔记录")
        compose.onNodeWithText("untrusted", substring = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("关闭搜索来源").performClick()
        compose.onNodeWithContentDescription("下一个版本").performClick()
        waitFor("稍等一会儿")
        compose.onNodeWithText("1 个来源").assertDoesNotExist()
    }

    @Test fun oldFramesKeepLocalIndicesAndUnsafeTargetsRemainInert() {
        val gemini = """[{"groundingChunks":[{},{"web":{"uri":"https://a.example/1"}}],"groundingSupports":[{"segment":{"text":"甲"},"groundingChunkIndices":[1]}]},{"groundingChunks":[{"web":{"uri":"https://b.example"}}],"groundingSupports":[{"segment":{"text":"乙"},"groundingChunkIndices":[0]}]}]"""
        val responses = """[{"action":{"query":"潮汐","sources":[{"url":"https://b.example"}]}},{"annotations":[{"type":"url_citation","url":"https://a.example/1","title":"港口"}]}]"""
        val claude = """[{"citations":[{"url":"javascript:test","cited_text":"无效"},{"url":"https://a.example/1","cited_text":"丙"}]},{"type":"web_search_tool_result","content":[{"url":"https://c.example","title":"C"}]}]"""
        val result = collectWebReferences(listOf(gemini, responses, claude).map {
            SearchStep("task", "hero", NativeSearchTrace("test", it))
        })
        assertTrue(result.incomplete)
        assertEquals(listOf("a.example", "b.example", "c.example"), result.links.map { it.host })
        assertEquals("港口", result.links.first().title)
        assertEquals(listOf("甲", "丙"), result.links.first().citations)
        assertEquals(listOf("乙"), result.links[1].citations)
        assertEquals(listOf("潮汐"), result.queries)
        listOf("http://localhost", "https://127.0.0.1", "file:///data/local/file", "intent:/view",
            "http://xxx:secret@example.org/", "https://site.example\\@host.org", "https://site.example:70000",
            "https://site.example/%\n", "http://0x7f.0x01", "https://abc.local/path").forEach { assertNull(it, webAddress(it)) }
        assertNotNull(webAddress("https://harbor.example/栈桥?q=站点"))
    }

    @Test fun sourceListIsBoundedAndOtherMembersCannotContribute() {
        val large = (0..120).map { WebSearchHit("$it", "https://map.example/$it", "data") }
        val step = SearchStep("task", "lin", providerRecord = Jsonx.encode(WebSearchResult(provider = "brave", hits = large)))
        assertTrue(SearchStep.forReply(listOf(step), "task", "other", null, 1).isEmpty())
        val data = collectWebReferences(listOf(step))
        assertTrue(data.incomplete)
        assertEquals(100, data.links.size)
        assertTrue(collectWebReferences(listOf(SearchStep(null, null, providerRecord = "{"))).incomplete)
    }

    @Test fun changedDefaultRequiresNewConsentAndGeminiCanExplicitlyOverrideIt() {
        setup()
        show()
        globe().performClick()
        waitFor("开启联网")
        row("开启联网")
        io {
            val old = core.loadSearchSettings()
            core.saveSearchSettings(old, SearchSettingsEdit("tavily", old.options, geminiSearch = "independent"))
        }
        globe().performClick()
        waitFor("原确认已失效")
        compose.onNodeWithText("Tavily").assertExists()
        compose.onNodeWithText("重新确认").assertExists()
        tap("Google 搜索")
        waitFor("确认更改")
        compose.onNodeWithText("Tavily").assertDoesNotExist()
        row("确认更改")
        globe().assertIsSelected()
    }

    @Test @Config(qualifiers = "zh-rCN-w640dp-h320dp-land-xhdpi")
    fun landscapeUsesOneExplicitBrowserIntentAndKeepsTheSourceListOpen() {
        setup()
        val link = "https://harbor.example/lighthouse?view=map#hours"
        val step = SearchStep("a", "lin", providerRecord = Jsonx.encode(WebSearchResult(provider = "brave",
            hits = listOf(WebSearchHit("北岸灯塔", link, "冬季开放时间")))))
        compose.setContent {
            CompositionLocalProvider(LocalDark provides false, LocalCore provides core) { WebSources(listOf(step)) }
        }
        waitFor("1 个来源")
        tap("1 个来源")
        tap("北岸灯塔")
        waitFor("打开网页")
        val app = shadowOf(RuntimeEnvironment.getApplication())
        assertNull(app.nextStartedActivity)
        assertFalse(openWebAddress(compose.activity, "javascript:void(0)"))
        assertNull(app.nextStartedActivity)
        compose.onNodeWithText("打开网页").performScrollTo()
        shot("search-landscape", true)
        tap("打开网页")
        val intent = app.nextStartedActivity
        assertEquals(android.content.Intent.ACTION_VIEW, intent.action)
        assertTrue(intent.hasCategory(android.content.Intent.CATEGORY_BROWSABLE))
        assertEquals(link, intent.dataString)
        assertNull(app.nextStartedActivity)
        compose.onNodeWithText("搜索来源").assertIsDisplayed()
    }
}
