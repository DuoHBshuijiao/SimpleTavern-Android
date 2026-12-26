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
import com.simpletavern.app.stage.ledger.LocalDark
import com.simpletavern.core.model.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w360dp-h430dp-xhdpi")
class GraphNetworkTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val graph = KnowledgeGraph("c", listOf(
        KgEntity("a", "林岚", "人物"), KgEntity("b", "顾遥", "人物"), KgEntity("c", "北岸灯塔", "地点"),
        KgEntity("d", "银色罗盘", "物品"), KgEntity("e", "灯塔停播", "事件"),
        KgEntity("f", "港口无线电救援队第三分队", "势力"),
    ), listOf(
        KgRelation("a", "信任", "b"), KgRelation("a", "驻守", "c"), KgRelation("a", "持有", "d"),
        KgRelation("a", "目击", "e"), KgRelation("a", "隶属", "f"), KgRelation("a", "代号", "海燕"),
        KgRelation("b", "调查", "c"), KgRelation("e", "发生于", "c"), KgRelation("b", "保护", "a"),
    ))
    private var choice by mutableStateOf<String?>("a")
    private fun mount(draw: KnowledgeGraph = graph, dark: Boolean = false, scale: Float = 1f) {
        compose.activity.actionBar?.hide()
        compose.setContent {
            CompositionLocalProvider(LocalDark provides dark,
                LocalDensity provides Density(LocalDensity.current.density, scale)) {
                GraphNetwork(draw, choice, onSelect = { choice = it })
            }
        }
        compose.waitUntil(12_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodesWithText("复位").fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
    }
    private fun entity(text: String) = compose.onNodeWithContentDescription(text, substring = true)
    private fun shot(name: String) {
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }

    @Test fun directedGraphSupportsSelectionFocusAndAccessibleLiteral() {
        mount()
        entity("林岚，人物").assertIsSelected()
        entity("海燕，文字").assertHasNoClickAction()
        shot("graph-network")
        entity("北岸灯塔，地点").performClick()
        compose.waitForIdle()
        assertEquals("c", choice)
        entity("北岸灯塔，地点").assertIsSelected()
        compose.onNodeWithText("放大").performClick()
        compose.onNodeWithText("聚焦").performClick()
        entity("北岸灯塔，地点").assertIsDisplayed()
        entity("知识图谱").performTouchInput { swipeLeft() }
        compose.onNodeWithText("复位").performClick()
        compose.waitForIdle()
        entity("林岚，人物").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h340dp-xhdpi")
    fun darkNarrowViewportKeepsControlsAndTappableEntities() {
        mount(dark = true, scale = 1.35f)
        shot("graph-network-dark")
        entity("顾遥，人物").performTouchInput { click() }
        compose.mainClock.advanceTimeBy(600)
        compose.waitForIdle()
        assertEquals("b", choice)
        compose.onNodeWithText("复位").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "zh-rCN-w324dp-h580dp-xhdpi")
    fun tallCanvasUsesItsHeightForSpacingWithoutStretchingLabels() {
        mount(graph.copy(entities = graph.entities.filterNot { it.id == "b" },
            relations = graph.relations.filterNot { it.subject == "b" || it.`object` == "b" }))
        val viewport = entity("知识图谱").fetchSemanticsNode().boundsInRoot
        val frames = listOf("林岚，人物", "北岸灯塔，地点", "银色罗盘，物品", "灯塔停播，事件", "海燕，文字")
            .map { entity(it).fetchSemanticsNode().boundsInRoot }
        val covered = frames.maxOf { it.bottom } - frames.minOf { it.top }
        assertTrue(covered > viewport.height * .72f)
        assertTrue(frames.all { it.width / it.height in 1.7f..1.95f })
        shot("graph-network-tall")
    }

    @Test fun denseGraphShowsScopeAndRebuildsForExternalFocus() {
        val large = KnowledgeGraph("c", List(130) { KgEntity("$it", "成员$it", "人物") },
            List(129) { KgRelation("0", "结识", "${it + 1}") })
        choice = "0"
        mount(large)
        compose.onNodeWithText("局部图", substring = true).assertIsDisplayed()
        shot("graph-network-local")
        compose.runOnIdle { choice = "129" }
        compose.waitUntil(12_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodesWithContentDescription("成员129，人物", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        entity("成员129，人物").assertIsSelected()
        compose.onNodeWithText("复位").performClick()
        compose.waitForIdle()
        entity("成员129，人物").assertIsDisplayed()
    }
}
