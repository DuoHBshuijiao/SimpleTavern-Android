package com.simpletavern.app.stage.pages

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.lifecycle.ViewModelProvider
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.CoreDatabaseTest
import com.simpletavern.app.stage.ledger.LocalDark
import com.simpletavern.app.ui.LocalCore
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w380dp-h760dp-xhdpi")
class StateTablesEditorTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val initial = listOf(StatusTableDef("港口", listOf("风向", "天气"), listOf(
        StatusTableRow("清晨", mapOf("风向" to "东风", "天气" to "细雨")),
        StatusTableRow("傍晚", mapOf("风向" to "南风", "天气" to "晴")),
    )))
    private var saved: List<StatusTableDef>? = null
    private var closed = false

    @Before fun hideBar() { compose.activity.actionBar?.hide() }

    private fun show(scale: Float = 1f, dark: Boolean = false, source: List<StatusTableDef> = initial) {
        compose.setContent {
            CompositionLocalProvider(LocalDark provides dark, LocalDensity provides Density(LocalDensity.current.density, scale)) {
                StateTablesEditor("编辑会话状态", source, { closed = true }, { saved = it },
                    subtitle = "仅此会话 · 应用后在列表保存", draftKey = "session:harbor")
            }
        }
        compose.waitForIdle()
    }

    // A single expanded row or header can be taller than the landscape viewport.
    // Use its exact lazy index and the same actions available to accessibility services.
    private fun find(matcher: SemanticsMatcher, item: Int? = null): SemanticsNodeInteraction {
        if (item == null) return compose.onNode(matcher).performScrollTo() // ordinary character form
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(item)
        return compose.onNode(matcher)
    }

    private fun SemanticsNodeInteraction.press() = performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
    private fun row(label: String, item: Int? = null) = find(hasText(label), item).press()
    private fun tap(label: String) = compose.onNodeWithText(label).press()
    private fun input(label: String, value: String, item: Int = 1) =
        find(hasContentDescription(label) and hasSetTextAction(), item)
            .performSemanticsAction(SemanticsActions.SetText) { assertTrue(it(AnnotatedString(value))) }
    private fun shot(name: String) {
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }

    @Test fun renameBothRowsAddColumnAndEditOneValueOnlyOnApply() {
        show()
        row("表名与列", 0)
        input("表格名称", "北港", 0)
        input("第 1 列", "天气")
        tap("应用")
        compose.onNodeWithText("列名不能重复", substring = true).assertExists()
        assertNull(saved)
        input("第 1 列", "风力")
        row("添加列", 0)
        input("第 3 列", "潮汐", 3)
        row("查看数据行", 0)
        row("清晨", 1)
        input("潮汐", "涨潮")
        assertNull(saved)
        tap("应用")
        assertEquals(StatusTableDef("北港", listOf("风力", "天气", "潮汐"), listOf(
            StatusTableRow("清晨", mapOf("风力" to "东风", "天气" to "细雨", "潮汐" to "涨潮")),
            StatusTableRow("傍晚", mapOf("风力" to "南风", "天气" to "晴", "潮汐" to "")),
        )), saved?.single())
        assertEquals("东风", initial.single().rows.first().cells["风向"])
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h720dp-xhdpi")
    fun narrowLargeTypeAddsANewTableThenARowAndRetainsItsColumnOrder() {
        show(scale = 2f, dark = true, source = emptyList())
        row("新建表格", 0)
        input("表格名称", "航线", 0)
        input("第 1 列", "停靠地")
        row("查看数据行", 0)
        row("添加行", 0)
        input("行名", "下一站")
        input("停靠地", "南岸")
        find(hasContentDescription("行名") and hasSetTextAction()).assertIsDisplayed()
        shot("state-tables-compact")
        tap("应用")
        assertEquals(listOf(StatusTableDef("航线", listOf("停靠地"),
            listOf(StatusTableRow("下一站", mapOf("停靠地" to "南岸"))))), saved)
    }

    @Test @Config(qualifiers = "zh-rCN-w700dp-h320dp-land-xhdpi")
    fun shortLandscapeDeletionStaysReversibleUntilApply() {
        show(scale = 1.45f)
        row("清晨", 1)
        row("删除行", 1)
        tap("取消")
        row("删除行", 1)
        tap("确认删除")
        row("表名与列", 0)
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(1)
        compose.onAllNodesWithText("删除列")[0].press()
        tap("确认删除")
        compose.onNodeWithText("删除列").assertDoesNotExist()
        row("查看数据行", 0)
        find(hasText("傍晚"), 1).assertIsDisplayed()
        shot("state-tables-wide")
        tap("关闭")
        tap("继续编辑")
        assertFalse(closed)
        row("表名与列", 0)
        row("删除这张表", 2)
        tap("确认删除")
        tap("关闭")
        tap("不保存")
        assertTrue(closed)
        assertNull(saved)
        assertEquals(2, initial.single().rows.size)
    }

    @Test fun activityRecreationRetainsTheUnappliedRowAndItsEditor() {
        fun mount() {
            compose.activityRule.scenario.onActivity { activity ->
                activity.setContent {
                    StateTablesEditor("编辑会话状态", initial, { closed = true }, { saved = it },
                        draftKey = "session:harbor")
                }
            }
            compose.waitForIdle()
        }
        mount()
        row("傍晚", 2)
        input("天气", "风雨将至", 2)
        compose.activityRule.scenario.recreate()
        mount()
        find(hasContentDescription("天气") and hasSetTextAction(), 2).assertTextEquals("风雨将至")
        assertNull(saved)
        tap("应用")
        assertEquals("风雨将至", saved?.single()?.rows?.last()?.cells?.get("天气"))
    }

    @Test fun manyRowsAreLazyAndEditingTheLastTableNeverTouchesTheFirst() {
        val rows = (1..500).map { StatusTableRow("第 $it 站", mapOf("位置" to "东岸")) }
        show(source = initial + StatusTableDef("路线", listOf("位置"), rows))
        row("切换表格", 0)
        row("路线", 2)
        compose.onNodeWithText("第 500 站").assertDoesNotExist()
        row("第 500 站", 500)
        input("位置", "西岸", 500)
        tap("应用")
        assertEquals(initial.single(), saved?.first())
        assertEquals(rows.first(), saved?.last()?.rows?.first())
        assertEquals("西岸", saved?.last()?.rows?.last()?.cells?.get("位置"))
    }

    private fun <T> io(block: suspend () -> T) = runBlocking(Dispatchers.IO) { block() }
    private fun until(check: () -> Boolean) = compose.waitUntil(15_000) {
        shadowOf(Looper.getMainLooper()).idle()
        check()
    }

    @Test fun initialStateIsOnlyCommittedOnCardSaveAndCoexistsWithIndependentRules() {
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        val core = SimpleTavernCore.get(app)
        val at = "2026-11-02T00:00:00Z"
        val raw = StateTableDraft.read(initial).initialJson()
        val oldChat = io {
            core.onProcessStart()
            core.saveCharacter(CharacterCard("lin", "林岚", createdAt = at, updatedAt = at, initialStateTablesJson = raw))
            core.createChat("lin", "旧会话", useOpeningMessage = false)
        }
        var committed: String? = null
        var rulesOpened = false
        compose.setContent {
            CompositionLocalProvider(LocalDark provides false, LocalCore provides core) {
                CharacterPage(core, "lin", { closed = true }, onSaved = { committed = it }, onRules = { rulesOpened = true })
            }
        }
        until { compose.onAllNodesWithText("启用状态更新").fetchSemanticsNodes().isNotEmpty() }
        row("启用状态更新")
        row("指令模式")
        compose.onNode(hasText("全屏编辑") and hasAnySibling(hasText("状态更新指令")), useUnmergedTree = true)
            .performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("仅记录确切的天气变化。")
        tap("写好了")
        row("正则模式")
        row("指令模式")
        compose.onNodeWithText("仅记录确切的天气变化。").assertExists()
        val owner = compose.runOnIdle { ViewModelProvider(compose.activity)[CharacterEdits::class.java] }
        row("编辑初始状态栏")
        row("清晨", 1)
        input("天气", "雨后晴")
        tap("应用")
        assertEquals(raw, io { core.getCharacter("lin") }.initialStateTablesJson)
        row("角色正文正则")
        assertTrue(rulesOpened)
        io { core.saveCharacterContentRegexRules("lin", listOf(ContentRegexRule("nick", "称呼", pattern = "过客")), emptyList()) }
        find(hasText("启用状态更新")).assertIsOn()
        shot("state-character")
        tap("保存")
        until { committed != null }
        val stored = io { core.getCharacter("lin") }
        assertTrue(stored.mvuEnabled)
        assertEquals("directive", stored.mvuMode)
        assertEquals("仅记录确切的天气变化。", stored.mvuDirective)
        assertTrue(stored.contentRegexRulesJson.orEmpty().contains("nick"))
        assertEquals("细雨", io { core.getMvu(oldChat.id) }!!.tables.single().rows.first().cells["天气"])
        val next = io { core.createChat("lin", "新会话", useOpeningMessage = false) }
        assertEquals("雨后晴", io { core.getMvu(next.id) }!!.tables.single().rows.first().cells["天气"])
        tap("关闭")
        assertTrue(closed)
        assertFalse(owner.active)
    }
}
