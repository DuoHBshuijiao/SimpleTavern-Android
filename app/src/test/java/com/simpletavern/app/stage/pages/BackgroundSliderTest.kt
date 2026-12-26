package com.simpletavern.app.stage.pages

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.stage.ledger.Ledger
import com.simpletavern.app.stage.ledger.LocalDark
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w320dp-h720dp-xhdpi")
class BackgroundSliderTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val value = mutableIntStateOf(50)
    private val enabled = mutableStateOf(true)
    private val scroll = ScrollState(0)
    private val changes = mutableListOf<Int>()
    private val adjustment = mutableListOf<Boolean>()
    private val track get() = compose.onNodeWithContentDescription("不透明度")

    @Before fun hideTestBar() {
        compose.activity.actionBar?.hide()
    }

    private fun show(rtl: Boolean = false) {
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                Box(Modifier.fillMaxSize().clickable {}) {
                    Column(Modifier.fillMaxWidth().height(240.dp).verticalScroll(scroll).padding(horizontal = 18.dp)) {
                        BackgroundSlider("不透明度", value.intValue, 100, "%", enabled.value, {
                            changes += it
                            value.intValue = it
                        }, { adjustment += it })
                        Spacer(Modifier.height(800.dp))
                    }
                }
            }
        }
    }

    private fun checkValue(expected: Int) {
        track.assert(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo,
            ProgressBarRangeInfo(expected.toFloat(), 0f..100f, 99)))
        track.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "$expected%"))
    }

    @Test fun tapsStepsAndAccessibilityUseIntegerValuesWithHardEndpoints() {
        show()
        track.performScrollTo().performTouchInput { click(centerLeft) }
        checkValue(0)
        compose.onNodeWithContentDescription("减小不透明度").assertIsNotEnabled()
        compose.onNodeWithContentDescription("增大不透明度").performClick()
        checkValue(1)
        track.performTouchInput { click(center) }
        checkValue(50)
        track.performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(50.6f)) }
        checkValue(51)
        track.performSemanticsAction(SemanticsActions.SetProgress) { assertFalse(it(Float.NaN)) }
        track.performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(500f)) }
        checkValue(100)
        compose.onNodeWithContentDescription("增大不透明度").assertIsNotEnabled()
        compose.onNodeWithContentDescription("减小不透明度").performClick()
        checkValue(99)
        assertTrue(adjustment.isEmpty())
    }

    @Test fun horizontalDragTracksWithoutDuplicateEmissionsAndVerticalSwipeOnlyScrolls() {
        show()
        track.performTouchInput { swipe(center, centerRight, durationMillis = 320) }
        checkValue(100)
        assertEquals(listOf(true, false), adjustment)
        assertTrue(changes.size > 2)
        assertTrue(changes.zipWithNext().all { (before, after) -> before < after })
        assertEquals(0, scroll.value)
        val count = changes.size
        track.performTouchInput { swipe(center, center + Offset(9f, -260f), durationMillis = 240) }
        compose.waitForIdle()
        assertTrue(scroll.value > 0)
        assertEquals(count, changes.size)
        assertEquals(listOf(true, false), adjustment)
    }

    @Test fun disablingMidDragEndsPreviewAndRejectsFurtherInput() {
        show()
        track.performTouchInput {
            down(center)
            moveBy(Offset(width / 4f, 0f))
        }
        compose.runOnIdle {
            assertEquals(listOf(true), adjustment)
            enabled.value = false
        }
        track.assertIsNotEnabled()
        track.performTouchInput { up() }
        val committed = value.intValue
        track.performTouchInput { click(centerLeft) }
        track.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.SetProgress))
        compose.onNodeWithContentDescription("减小不透明度").assertIsNotEnabled()
        compose.onNodeWithContentDescription("增大不透明度").assertIsNotEnabled()
        checkValue(committed)
        assertEquals(listOf(true, false), adjustment)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun rightToLeftMirrorsPointerAndHorizontalKeysOnly() {
        show(rtl = true)
        track.performTouchInput { click(centerRight) }
        checkValue(0)
        track.performTouchInput { swipe(centerRight, centerLeft, durationMillis = 200) }
        checkValue(100)
        track.performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        track.assertIsFocused().performKeyInput { pressKey(Key.DirectionRight) }
        checkValue(99)
        track.performKeyInput { pressKey(Key.DirectionUp) }
        checkValue(100)
        track.performKeyInput { pressKey(Key.MoveHome) }
        checkValue(0)
        track.performKeyInput { pressKey(Key.PageUp) }
        checkValue(10)
        track.performKeyInput { pressKey(Key.MoveEnd) }
        checkValue(100)
    }

    @Test fun narrowLargeTypePreservesTouchTargetsAndPixelUnitsInBothThemes() {
        val dark = mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalDark provides dark.value,
                LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                Column(Modifier.fillMaxWidth().testTag("controls").background(Ledger.paper).padding(18.dp)) {
                    BackgroundSlider("背景不透明度", 100, 100, "%", true, {})
                    BackgroundSlider("背景模糊", value.intValue, 64, " px", true, { value.intValue = it })
                    BackgroundSlider("禁用状态", 0, 64, " px", false, {})
                }
            }
        }
        val blur = compose.onNodeWithContentDescription("背景模糊")
        blur.performSemanticsAction(SemanticsActions.SetProgress) { it(47f) }
        blur.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "47 像素"))
        blur.assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(150.dp)
        compose.onNodeWithContentDescription("增大背景模糊").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        val sheet = compose.onNodeWithTag("controls")
        sheet.captureRoboImage("build/outputs/roborazzi/background-controls-large-dark.png")
        compose.runOnIdle { dark.value = false }
        compose.waitForIdle()
        sheet.captureRoboImage("build/outputs/roborazzi/background-controls-large-light.png")
    }
}
