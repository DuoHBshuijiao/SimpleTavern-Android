package com.simpletavern.app.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.LocalDark
import com.simpletavern.app.stage.session.StageCard
import com.simpletavern.app.stage.session.Suit
import com.simpletavern.core.model.CharacterCard
import com.simpletavern.core.model.ChatSession
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w393dp-h852dp-xhdpi")
class ReadingPositionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val height = mutableIntStateOf(620)
    private val version = mutableIntStateOf(0)
    private val jump = mutableStateOf<String?>(null)
    private val pending = mutableStateOf(false)
    private val older = mutableStateOf(false)
    private val jumps = mutableListOf<Boolean>()
    private val actions = ChatActions(
        {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, { _, v -> version.intValue = v }, {}, {},
    )

    private fun start(query: String? = null, content: () -> List<StageCard>) {
        compose.activity.actionBar?.hide()
        compose.setContent {
            CompositionLocalProvider(LocalDark provides true, LocalDensity provides Density(2f, 1f)) {
                Conversation(
                    ChatSession("chat", "writer", createdAt = "", updatedAt = ""),
                    CharacterCard("writer", "林岚", createdAt = "", updatedAt = ""),
                    null, content(), false, TextFieldValue(), emptyList(), false,
                    "模型", null, null, 0, query?.let { FindRequest(it) }, actions,
                    Modifier.fillMaxWidth().height(height.intValue.dp),
                    jumpNodeId = jump.value, hasOlder = older.value, loadingOlder = pending.value,
                    onJumped = { jumps.add(it); jump.value = null },
                )
            }
        }
    }

    private val list = SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)

    // Read the physical line of the actual highlight, not the clipped bounds of its tall bubble.
    private fun awaitLine(text: String, offset: Int) {
        var lastTop = Float.NaN
        var goal = Float.NaN
        try {
            compose.waitUntil(8_000) {
                val node = compose.onAllNodesWithText(text, useUnmergedTree = true)
                    .fetchSemanticsNodes().singleOrNull() ?: return@waitUntil false
                val marked = node.config[SemanticsProperties.Text].single()
                if (marked.spanStyles.lastOrNull()?.start != offset) return@waitUntil false
                val layouts = mutableListOf<TextLayoutResult>()
                node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
                val layout = layouts.firstOrNull() ?: return@waitUntil false
                val bounds = compose.onNode(list).fetchSemanticsNode().boundsInRoot
                val line = layout.getLineForOffset(offset)
                val top = layout.getLineTop(line)
                lastTop = node.positionInRoot.y + top - bounds.top
                goal = (bounds.height - (layout.getLineBottom(line) - top)) * .25f
                abs(lastTop - goal) < 4f
            }
        } catch (failure: Throwable) {
            throw AssertionError("Hit at $offset was at $lastTop px, expected $goal px", failure)
        }
    }

    @Test fun jumpBetweenLongParagraphHitsAndKeepTheSelectedLineThroughResizeAndVersionChange() {
        val padding = "冬夜的海风吹开了木窗。".repeat(32)
        val text = padding + "灯" + padding + "灯" + padding
        val versions = listOf("原来的灯", text)
        start("灯") {
            val v = version.intValue
            listOf(StageCard(
                "n", "n", 1, Suit.CHARACTER, versions[v], 2, v, false, false,
                texts = versions, candidateIds = listOf("old", "new"),
            ))
        }
        awaitLine(text, text.indexOf("灯"))
        compose.onNodeWithContentDescription("下一处").performClick()
        awaitLine(text, text.lastIndexOf("灯"))
        compose.runOnIdle { height.intValue = 360 }
        awaitLine(text, text.lastIndexOf("灯"))
        compose.runOnIdle { height.intValue = 620 }
        awaitLine(text, text.lastIndexOf("灯"))
        compose.onNodeWithContentDescription("上一处").performClick()
        awaitLine(text, text.indexOf("灯"))
        compose.runOnIdle { assertEquals(0, version.intValue) }
        compose.onNodeWithText("设为当前版本").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, version.intValue) }
        awaitLine(text, text.indexOf("灯"))
        compose.onNodeWithContentDescription("上一处").performClick()
        // The search excerpt repeats the whole text for short versions.
        compose.onNode(hasText(versions.first()) and hasAnyAncestor(list), useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("下一处").performClick()
        awaitLine(text, text.indexOf("灯"))
    }

    @Test fun sourceNavigationWaitsForAllHistoryAndFindsMergedToolRounds() {
        val cards = List(50) { i ->
            StageCard("n$i", "n$i", i + 1, Suit.CHARACTER, "历史第 $i 条", 1, 0, false, false,
                runNodes = if (i == 3) listOf("tool") else emptyList())
        }
        jump.value = "tool"
        older.value = true
        start { if (older.value) cards.takeLast(10) else cards }
        compose.runOnIdle {
            assertTrue(jumps.isEmpty())
            pending.value = true
            older.value = false
        }
        compose.runOnIdle {
            assertTrue(jumps.isEmpty())
            pending.value = false
        }
        // Drain the main looper as well as the frame clock after the worker resolves the node.
        compose.waitUntil(8_000) { compose.runOnIdle { jumps.isNotEmpty() } }
        compose.onNodeWithText("历史第 3 条").assertIsDisplayed()
        compose.runOnIdle { jump.value = "missing" }
        compose.waitUntil(8_000) { compose.runOnIdle { jumps.size >= 2 } }
        compose.runOnIdle { assertEquals(listOf(true, false), jumps) }
    }

    @Test fun resizingTheComposerDoesNotDoubleScrollAtTheStartOfHistory() {
        val text = "天刚刚亮，山下传来第一声汽笛。".repeat(80)
        val cards = listOf(StageCard("one", "one", 1, Suit.CHARACTER, text, 1, 0, false, false))
        start { cards }
        fun top() = compose.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().positionInRoot.y
        compose.waitForIdle()
        val before = top()
        compose.runOnIdle { height.intValue = 390 }
        compose.waitForIdle()
        assertEquals(before, top(), 3f)
        compose.runOnIdle { height.intValue = 620 }
        compose.waitForIdle()
        assertEquals(before, top(), 3f)
    }
}
