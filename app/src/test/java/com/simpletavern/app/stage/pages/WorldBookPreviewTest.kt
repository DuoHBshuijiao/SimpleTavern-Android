package com.simpletavern.app.stage.pages

import android.app.Application
import com.simpletavern.app.CoreDatabaseTest
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.memory.WorldBookMatcher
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
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w360dp-h720dp-xhdpi")
class WorldBookPreviewTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var core: SimpleTavernCore
    private val at = "2026-01-01T00:00:00Z"
    private val book = WorldBook("lore", "海港", listOf(
        WorldBookEntry("tower", "灯塔", "^北岸$", "旧灯塔在港口北边。"),
        WorldBookEntry("bay", "码头", "/bay/iu", "渔船泊在西码头。"),
    ), createdAt = at, updatedAt = at)

    @Before fun setup() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        runBlocking(Dispatchers.IO) { core.onProcessStart() }
    }


    private fun awaitText(value: String) {
        compose.waitUntil(12_000) { compose.onAllNodesWithText(value).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
    }

    @Test fun draftEditorSeparatesTheRawRegexAndTheLiveMatchWithoutSaving() {
        val visible = mutableStateOf(true)
        val draft = book.copy(entries = book.entries.take(1))
        compose.setContent {
            if (visible.value) WorldBookPreview(core, listOf(draft), singleEntry = true) { visible.value = false }
        }
        compose.onNode(hasSetTextAction()).performTextInput("北岸\nBay")
        compose.onNodeWithText("试匹配").performScrollTo().performClick()
        awaitText("无匹配")
        compose.onNodeWithText("灯塔 · 已触发").assertExists()
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
        compose.onNode(hasSetTextAction()).performTextReplacement("南岸")
        compose.onNodeWithText("灯塔 · 已触发").assertDoesNotExist()
        compose.onNodeWithText("试匹配").performScrollTo().performClick()
        awaitText("灯塔 · 未触发")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        assertFalse(visible.value)
        assertTrue(runBlocking(Dispatchers.IO) { core.listWorldBooks().isEmpty() })
    }

    @Test fun draftAttachmentsDriveTheWindowAndFilterAndClearInvalidateResults() {
        compose.setContent {
            WorldBookPreview(core, listOf(book), listOf(WorldBookAttachment(book.id, scanDepth = 1))) {}
        }
        compose.onNode(hasSetTextAction()).performTextInput("北岸\nBay")
        compose.onNodeWithText("试匹配").performScrollTo().performClick()
        awaitText("触发 1 条 · 可注入 1 条")
        compose.onNodeWithText("已触发 1").performClick()
        compose.onNodeWithText("灯塔 · 未触发").assertDoesNotExist()
        compose.onNodeWithText("码头 · 已触发").assertExists()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/worldbook-preview.png")
        compose.onNodeWithText("清空").performClick()
        compose.onNodeWithText("触发 1 条 · 可注入 1 条").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).assertTextEquals("")
    }

    @Test fun realContextUsesTheSameRegexAndActivationWindow() = runBlocking(Dispatchers.IO) {
        core.saveWorldBook(book.copy(globalActive = true))
        core.saveCharacter(CharacterCard("test", createdAt = at, updatedAt = at))
        val chatId = core.createChat("test", "试匹配", useOpeningMessage = false).id
        val input = listOf(ContextMessage(ChatRole.user, "北岸"), ContextMessage(ChatRole.assistant, "Bay"))
        input.forEachIndexed { i, message ->
            core.appendMessage(chatId, MessageCandidate("m$i", message.role, message.content, createdAt = at))
        }
        suspend fun compare(depth: Int, expected: List<String>) {
            val report = WorldBookMatcher.preview(core.activeWorldBooks(chatId), input, defaultScanDepth = depth)
            val prompt = core.buildContext(chatId)
            assertEquals(listOf(book.id), prompt.injectedWorldBookIds)
            assertEquals(expected, report.filter { it.injectable }.map { it.entry.id })
            report.forEach { row ->
                assertEquals(row.injectable, prompt.messages.any { row.entry.content in it.content })
            }
        }
        compare(2, listOf("tower", "bay"))
        core.saveWorldBookScanDepth(2, 1)
        compare(1, listOf("bay"))
    }
}
