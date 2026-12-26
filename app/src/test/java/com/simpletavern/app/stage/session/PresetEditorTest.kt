package com.simpletavern.app.stage.session

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.simpletavern.app.stage.ledger.LedgerField
import com.simpletavern.core.model.LlmProtocol
import com.simpletavern.core.model.ProviderModelInfo
import com.simpletavern.core.model.ProviderModelPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w393dp-h852dp-xhdpi")
class PresetEditorTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Before fun hideActionBar() {
        compose.activity.actionBar?.hide()
    }

    @Test fun passwordFieldsHavePasswordSemantics() {
        compose.setContent { LedgerField("备份密码", "example", {}, singleLine = true, password = true) }
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
    }

    private fun page(ids: List<String>, next: String? = null) = ProviderModelPage(
        "preset", LlmProtocol.OPENAI_COMPATIBLE, ids.map { ProviderModelInfo(it) }, "2026-01-01T00:00:00Z", next,
    )

    @Test fun pagingRetriesSameCursorAndOnlyAppliesChosenModelsToDraft() {
        val calls = mutableListOf<String?>()
        var draft: String? = null
        compose.setContent {
            ModelDirectoryContent("manual\nalpha", load = { token ->
                calls.add(token)
                when (calls.size) {
                    1 -> page(listOf("alpha", "beta"), "next")
                    2 -> error("暂时离线")
                    else -> page(listOf("beta", "gamma"))
                }
            }, onApply = { draft = it }, onDismiss = {})
        }
        compose.onNodeWithText("beta").performClick()
        compose.onNodeWithText("加载更多").performClick()
        compose.onNodeWithText("重试").performClick()
        compose.onNodeWithText("beta").assertExists()
        compose.onNode(hasSetTextAction()).performTextInput("GAM")
        compose.onNodeWithText("alpha").assertDoesNotExist()
        compose.onNodeWithText("gamma").performClick()
        compose.runOnIdle {
            assertEquals(listOf(null, "next", "next"), calls)
            assertNull(draft)
        }
        compose.onNodeWithText("应用到草稿（4）").performClick()
        compose.runOnIdle { assertEquals("manual\nalpha\nbeta\ngamma", draft) }
    }

    @Test fun dismissDiscardsChangesAndRepeatedTokenStopsPaging() {
        var dismissed = false
        compose.setContent {
            ModelDirectoryContent("", load = { token ->
                if (token == null) page(listOf("a"), "one") else page(listOf("a", "b"), "one")
            }, onApply = { error("取消后不应修改草稿") }, onDismiss = { dismissed = true })
        }
        compose.onNodeWithText("加载更多").performClick()
        compose.onNodeWithText("加载更多").assertDoesNotExist()
        compose.onNodeWithText("b").performClick()
        compose.onNodeWithText("取消").performClick()
        compose.runOnIdle { assertTrue(dismissed) }
    }
}
