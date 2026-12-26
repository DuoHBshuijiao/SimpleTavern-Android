package com.simpletavern.app.stage.pages

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.stage.ledger.LocalDark
import com.simpletavern.core.model.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w380dp-h790dp-xhdpi")
class GraphEditorTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val initial = KnowledgeGraph("harbor", entities = listOf(
        KgEntity("person", "青岚", "人物", mapOf("身份" to "领航员"), "m1"),
        KgEntity("place", "青岚", "地点"),
        KgEntity("boat", "远航号", "物品"),
        KgEntity("gone", "废弃船坞", "地点", deleted = true),
    ), relations = listOf(
        KgRelation("person", "出生于", "place", "m2", .8),
        KgRelation("boat", "归属", "person", "m3"),
        KgRelation("boat", "题字", "青岚"),
    ), version = 7)
    private var graph by mutableStateOf(initial)
    private var busy by mutableStateOf(false)
    private var blocked by mutableStateOf(false)
    private var problem by mutableStateOf<String?>(null)
    private var saved: KnowledgeGraph? = null
    private var target: String? = null
    private var closed = false
    private var attempts = 0
    private var fail = false

    private fun mount(edit: GraphEdit, scale: Float = 1f, dark: Boolean = false) {
        compose.activityRule.scenario.onActivity { activity ->
            activity.actionBar?.hide()
            activity.setContent {
                CompositionLocalProvider(LocalDark provides dark, LocalDensity provides Density(LocalDensity.current.density, scale)) {
                    GraphEditor(graph, edit, busy, problem, { closed = true }, onSave = { value, id ->
                        attempts++
                        if (fail) problem = "图谱已在后台更新，草稿仍保留。"
                        else { saved = value; target = id }
                    }, blocked = blocked)
                }
            }
        }
        compose.waitForIdle()
    }

    private fun waitFor(check: () -> Boolean) = compose.waitUntil(8_000) {
        shadowOf(Looper.getMainLooper()).idle()
        check()
    }
    private fun waitForText(text: String) = waitFor {
        compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }
    private fun at(index: Int) = compose.onNode(hasScrollToIndexAction()).performScrollToIndex(index)
    private fun tap(text: String) = compose.onNodeWithText(text)
        .performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
    private fun field(name: String) = compose.onNode(hasContentDescription(name) and hasSetTextAction())
    private fun type(name: String, value: String) =
        field(name).performSemanticsAction(SemanticsActions.SetText) { assertTrue(it(AnnotatedString(value))) }
    private fun shot(name: String) {
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }

    @Test fun removingAPropertySurvivesRotationAndFailedCommitWithoutMergingOldValues() {
        val edit = GraphEdit.Entity("person")
        mount(edit)
        shot("graph-editor-entity")
        type("实体名称", "小岚")
        at(2)
        tap("移除属性 1")
        tap("取消")
        field("属性值 1").assertTextEquals("领航员")
        tap("移除属性 1")
        tap("确认移除")
        compose.activityRule.scenario.recreate()
        mount(edit)
        at(1)
        field("实体名称").assertTextEquals("小岚")
        fail = true
        tap("保存")
        waitForText("草稿仍保留")
        field("实体名称").assertTextEquals("小岚")
        assertNull(saved)
        assertFalse(closed)
        fail = false
        tap("保存")
        waitFor { saved != null }
        assertEquals("person", target)
        assertEquals(KgEntity("person", "小岚", "人物", firstMentionedAt = "m1"), saved?.entities?.first())
        assertEquals(2, attempts)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h720dp-xhdpi")
    fun largeTypeCreatesAnEntityAndKeepsMultilineProperties() {
        mount(GraphEdit.Entity(), scale = 2f, dark = true)
        type("实体名称", "归航")
        tap("事件")
        tap("添加属性")
        at(2)
        type("属性名 1", "时间")
        type("属性值 1", "周五\n19:30")
        at(2)
        compose.onNodeWithText("移除属性 1").assertIsDisplayed()
        shot("graph-editor-large")
        tap("保存")
        waitFor { saved != null }
        val entity = saved!!.entities.last()
        assertEquals(entity.id, target)
        assertEquals("事件", entity.type)
        assertEquals("归航", entity.name)
        assertEquals(mapOf("时间" to "周五\n19:30"), entity.properties)
    }

    @Test fun selectByIdInsteadOfNameAndReplaceAnExistingRelation() {
        mount(GraphEdit.Relation(0))
        tap("选择主体")
        type("搜索实体", "青岚")
        compose.onNodeWithText("青岚 · 人物").assertIsSelected()
        compose.onNodeWithText("废弃船坞 · 地点").assertDoesNotExist()
        shot("graph-editor-picker")
        tap("青岚 · 地点")
        type("谓语", "迎来")
        tap("选择客体")
        tap("青岚 · 人物")
        type("置信度", "0.95")
        shot("graph-editor-relation")
        tap("保存")
        waitFor { saved != null }
        assertEquals("place", target)
        assertEquals(KgRelation("place", "迎来", "person", "m2", .95), saved?.relations?.first())
        assertEquals(initial.relations.drop(1), saved?.relations?.drop(1))
    }

    @Test @Config(qualifiers = "zh-rCN-w700dp-h320dp-land-xhdpi")
    fun landscapeRejectsRetiredIdAndInvalidConfidenceBeforeSavingLiteral() {
        mount(GraphEdit.Relation(subjectId = "boat"), scale = 1.45f)
        type("谓语", "启航于")
        tap("文字")
        type("文字客体", "gone")
        tap("保存")
        waitForText("文字与实体 ID 相同")
        type("文字客体", "正午")
        type("置信度", "1.2")
        tap("保存")
        waitForText("置信度应为")
        assertEquals(0, attempts)
        type("置信度", "0.75")
        tap("保存")
        waitFor { saved != null }
        assertEquals(KgRelation("boat", "启航于", "正午", confidence = .75), saved?.relations?.last())
    }

    @Test fun previewBeforeDeletingBothIncomingAndOutgoingEdges() {
        mount(GraphEdit.Entity("person"))
        at(3)
        tap("删除实体")
        compose.onNodeWithText("作为主体").assertExists()
        compose.onNodeWithText("作为客体").assertExists()
        shot("graph-editor-delete")
        tap("取消")
        assertEquals(0, attempts)
        at(3)
        tap("删除实体")
        tap("确认删除")
        waitFor { saved != null }
        assertTrue(saved!!.entities.first().deleted)
        assertEquals(listOf(initial.relations.last()), saved!!.relations)
        assertNull(target)
    }

    @Test fun settingsConflictProtectsAPendingRelationDeleteAndAllowsClosing() {
        mount(GraphEdit.Relation(1))
        at(2)
        tap("删除关系")
        compose.runOnIdle { blocked = true }
        waitForText("会话或任务已变化")
        compose.onNodeWithText("确认删除").assertIsNotEnabled()
        tap("取消")
        tap("关闭")
        assertTrue(closed)
        assertEquals(0, attempts)
    }

    @Test fun versionConflictAndBusyWriterCannotApplyOldIndexes() {
        mount(GraphEdit.Relation(1))
        type("谓语", "属于")
        compose.runOnIdle { busy = true }
        compose.onNodeWithText("保存").assertIsNotEnabled()
        tap("关闭")
        assertFalse(closed)
        compose.runOnIdle { graph = initial.copy(version = 8, relations = initial.relations.reversed()); busy = false }
        waitForText("图谱已更新")
        compose.onNodeWithText("保存").assertIsNotEnabled()
        compose.onNodeWithContentDescription("谓语").assertTextContains("属于")
        compose.onAllNodes(hasContentDescription("谓语") and hasSetTextAction()).assertCountEquals(0)
        tap("关闭")
        tap("取消")
        assertFalse(closed)
        tap("关闭")
        tap("放弃草稿")
        assertTrue(closed)
        assertEquals(0, attempts)
    }
}
