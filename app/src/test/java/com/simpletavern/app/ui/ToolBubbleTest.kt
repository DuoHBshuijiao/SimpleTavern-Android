package com.simpletavern.app.ui

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.CoreDatabaseTest
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.stage.session.ProcessBlock.ToolUse
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w360dp-h780dp-xhdpi")
class ToolBubbleTest : CoreDatabaseTest() {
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

    private fun open(dark: Boolean) {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        val core = SimpleTavernCore.get(app)
        val at = "2026-11-02T00:00:00Z"
        runBlocking(Dispatchers.IO) {
            core.onProcessStart()
            core.saveCharacter(CharacterCard("lin", "林岚", createdAt = at, updatedAt = at))
            val id = core.createChat("lin", "港口电台", useOpeningMessage = false).id
            fun call(key: String, tool: String, path: String) = JSONObject().put("id", key).put("type", "function")
                .put("function", JSONObject().put("name", tool).put("arguments", JSONObject().put("path", path).toString()))
            val calls = JSONArray().put(call("a", "read_file", "电台/北岸.md"))
                .put(call("b", "read_file", "电台/南岸.md")).put(call("c", "write_file", "电台/汇总.md"))
            core.appendMessage(id, MessageCandidate("q", ChatRole.user, "两座灯塔昨晚的记录对得上吗？", createdAt = at))
            core.appendMessage(id, MessageCandidate("batch", ChatRole.assistant, "", createdAt = at, toolCallsJson = calls.toString()))
            suspend fun answer(key: String, text: String, record: String? = null) {
                core.appendMessage(id, MessageCandidate("result-$key", ChatRole.tool, text,
                    toolCallId = key, toolRecordJson = record, createdAt = at))
            }
            // Two reads, returned in reverse order, followed by a rejected write.
            answer("b", "南岸 · 00:17\n短波信号持续四秒。")
            answer("a", "北岸 · 00:16\n收到三次短促的信号，随后恢复安静。")
            answer("c", """{"ok":false,"rejected":true}""", """{"rejected":true}""")
            core.appendMessage(id, MessageCandidate("reply", ChatRole.assistant,
                "两边只差一分钟。北岸先听见，南岸随后也收到了信号。", createdAt = at))
        }
        compose.setContent {
            CompositionLocalProvider(LocalDark provides dark, LocalCore provides core) { Workspace(core) }
        }
        waitFor("港口电台")
        tap("港口电台")
        waitFor("3 项工具调用")
    }

    @Test fun returningCallsAreGroupedAndReverseOrderDoesNotSwapResults() {
        open(false)
        compose.onNodeWithText("1 项已拒绝").assertIsDisplayed()
        compose.onNodeWithText("北岸.md").assertDoesNotExist()
        compose.onNodeWithText("北岸 · 00:16", substring = true).assertDoesNotExist()
        shot("tools-compact")
        tap("3 项工具调用")
        waitFor("北岸.md")
        compose.onAllNodesWithText("已返回").assertCountEquals(2)
        compose.onNodeWithText("已拒绝").assertIsDisplayed()
        shot("tools-open")
        tap("北岸.md")
        waitFor("北岸 · 00:16")
        compose.onNodeWithText("南岸 · 00:17", substring = true).assertDoesNotExist()
        compose.onNodeWithText("电台/北岸.md", substring = true).assertExists()
        shot("tool-details", true)
        compose.onAllNodesWithText("复制")[0].performClick()
        waitFor("已复制")
        val clipboard = compose.activity.getSystemService(android.content.ClipboardManager::class.java)
        val raw = clipboard.primaryClip!!.getItemAt(0).text.toString()
        assertEquals(JSONObject().put("path", "电台/北岸.md").toString(), raw)
        compose.onNodeWithContentDescription("关闭工具详情").performClick()
        tap("南岸.md")
        waitFor("南岸 · 00:17")
        compose.onNodeWithText("北岸 · 00:16", substring = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("关闭工具详情").performClick()
        tap("3 项工具调用")
        compose.onNodeWithText("北岸.md").assertDoesNotExist()
        compose.onNodeWithText("两边只差一分钟", substring = true).assertIsDisplayed()
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h720dp-xhdpi")
    fun narrowDarkConversationKeepsActionAndRejectedRowsVisible() {
        open(true)
        tap("3 项工具调用")
        waitFor("汇总.md")
        compose.onNodeWithText("汇总.md").assertIsDisplayed()
        shot("tools-dark")
        tap("汇总.md")
        waitFor("第 3 / 3 项 · 已拒绝")
        compose.onNodeWithContentDescription("关闭工具详情").assertIsDisplayed()
    }

    @Test fun toolOnlyReplyStopsWaitingAndDoesNotMergeAdjacentRounds() {
        val busy = mutableStateOf(true)
        val calls = listOf(ToolUse("list_dir", "{}", "one", "before", "x"),
            ToolUse("read_file", "{}", null, "after", "x"))
        compose.setContent {
            CompositionLocalProvider(LocalDark provides true, LocalDensity provides Density(LocalDensity.current.density, 1.8f)) {
                Column(Modifier.fillMaxSize().background(Ledger.paper).padding(20.dp)) {
                    ProcessRows(calls, busy.value)
                }
            }
        }
        compose.onNodeWithText("2 项工具调用").assertDoesNotExist()
        compose.onNodeWithText("等待结果").assertIsDisplayed()
        compose.runOnIdle { busy.value = false }
        compose.onNodeWithText("未完成").assertIsDisplayed()
        tap("读取文件")
        waitFor("此轮已结束")
        compose.onNodeWithContentDescription("关闭工具详情").assertIsDisplayed()
    }

    @Test fun statusUsesStructuredReceiptsAndNeverInterpretsFileContents() {
        val value = """{"ok":false,"isError":true}"""
        assertEquals(ToolState.Returned, ToolUse("read_file", "{}", value).state(false))
        assertEquals(ToolState.Failed, ToolUse("shell", "{}", "", record = """{"exitCode":2}""").state(false))
        assertEquals(ToolState.Failed, ToolUse("external", "{}", value).state(false))
        assertEquals(ToolState.Skipped, ToolUse("other", "{}", value, record = """{"skipped":true}""").state(false))
        assertEquals(ToolState.Ambiguous, ToolUse("other", "{}", null, ambiguous = true).state(true))
    }

    @Test fun longResultsPreserveEveryCharacterIncludingEmojiAtChunkEdges() {
        val text = ("字".repeat(1535) + "🌙 台站\n").repeat(300)
        val ends = toolChunkEnds(text)
        assertEquals(text.length, ends.last())
        assertTrue(ends.none { text[it - 1].isHighSurrogate() })
        assertTrue((listOf(0) + ends).zipWithNext().all { (a, b) -> b - a in 1..1536 })
    }
}
