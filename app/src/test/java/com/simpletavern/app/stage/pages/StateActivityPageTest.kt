package com.simpletavern.app.stage.pages

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.stage.ledger.LocalDark
import com.simpletavern.core.model.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w360dp-h780dp-xhdpi")
class StateActivityPageTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val at = "2026-11-02T00:00:00Z"
    private val secret = "sk-test-secret-DO-NOT-PRINT"
    private val snapshot = MvuPanelSnapshot(
        "c", true, null, "regex", null, null, null, "regex", null, "a", "林岚", "a",
        "林岚", null, null, false, null, "港口电台", "gemini-flash", false, "r1", "p",
    )
    private val record = ContentRegexRecord("m", "c", "n", 31, 1, secret, secret,
        ContentRegexOutput(secret, secret, listOf(
            RegexExtraction("r", "位置", "extract", "北侧码头", secret, 1, 5),
            RegexExtraction("s", "凭据", "extract", "Bearer $secret", secret, 8, 9),
        )), "pending", updatedAt = at)
    private fun example(id: String, status: TaskStatus, together: Boolean = false, chat: String = "c") =
        StateMaintenanceResult(
            TaskSnapshot(id, TaskKind.MVU_UPDATE, status, chatId = chat, errorMessage = secret, createdAt = at, updatedAt = at),
            StateMaintenanceProgress(
                id, chat, true, together, sourceMessageIds = listOf("n", "m"), partialText = secret, regexRecords = listOf(record),
                toolRecords = listOf(StateToolRecord("1", "mvu_set_cell", secret, """{"ok":true,"value":"$secret"}""")),
                updatedAt = at,
            ),
        )

    private inner class Device : StateActivitySource {
        override val chatId = "c"
        val now = MutableStateFlow(snapshot)
        val running = MutableStateFlow<List<TaskSnapshot>>(emptyList())
        val messages = MutableStateFlow(listOf(
            MvuWorkLog("1", chatId, at, "failed", secret, """{"taskId":"failed","token":"$secret"}"""),
            MvuWorkLog("2", chatId, at, "manual", "手动保存状态，第 2 版"),
            MvuWorkLog("3", chatId, at, "succeeded", secret, """{"toolCount":3,"taskId":"ok"}"""),
            MvuWorkLog("4", chatId, at, "queued", "state task ok queued"),
            MvuWorkLog("5", "other", at, "auto_signal_failed", secret),
        ))
        @Volatile var calls = 0
        @Volatile var scans = 0
        @Volatile var rows = listOf(record, record.copy(chatId = "other", orderIndex = 99))
        @Volatile var stopped: String? = null
        @Volatile var startsWith: MvuPanelSnapshot? = null
        @Volatile var stale = false
        @Volatile var items = listOf(
            example("failed", TaskStatus.FAILED), example("ok", TaskStatus.SUCCEEDED),
            example("both", TaskStatus.FAILED, together = true), example("x", TaskStatus.INTERRUPTED, chat = "other"),
        )
        override fun panel() = now
        override fun logs() = messages
        override fun active() = running
        override suspend fun tasks() = items
        override suspend fun task(id: String) = items.first { it.task.id == id }
        override suspend fun records() = rows
        override suspend fun rules() = ContentRegexSnapshot(ContentRegexScope.SESSION, chatId, null,
            ContentRegexEdit(listOf(ContentRegexRule("r", action = "extract", scanDepthOverride = 36)), depth = 12),
            emptyList(), emptyList(), "", "rules")
        override suspend fun scan(panel: MvuPanelSnapshot, rules: ContentRegexSnapshot): ContentRegexScan {
            check(panel == now.value && rules.revision == "rules" && running.value.isEmpty())
            scans++
            rows = listOf(record.copy(messageId = "used", orderIndex = 32, queueStatus = "consumed"),
                record, record.copy(messageId = "empty", orderIndex = 30, queueStatus = "empty",
                    output = ContentRegexOutput(secret, secret)))
            return ContentRegexScan(rows, setOf("m", "empty"))
        }
        override suspend fun current(messageId: String) = if (stale) null else record
        override suspend fun models(panel: MvuPanelSnapshot) = listOf("gemini-flash", "deepseek-flash", secret)
        override suspend fun save(panel: MvuPanelSnapshot, model: String?): MvuPanelSnapshot {
            check(panel == now.value)
            return panel.copy(model = model ?: "gemini-flash", modelOverride = model, revision = panel.revision + "x")
                .also { now.value = it }
        }
        override suspend fun start(panel: MvuPanelSnapshot): TaskSnapshot {
            check(panel == now.value)
            startsWith = panel
            calls++
            val run = example("started", TaskStatus.RUNNING)
            items = listOf(run) + items
            running.value = listOf(run.task)
            now.value = panel.copy(running = true)
            return run.task
        }
        override suspend fun stop(id: String) {
            stopped = id
            items = listOf(example(id, TaskStatus.STOPPED)) + items.filter { it.task.id != id }
            running.value = emptyList()
            now.value = now.value.copy(running = false)
        }
    }

    private val device = Device()
    private fun mount(direct: Boolean = false, scale: Float = 1f, dark: Boolean = false) {
        compose.activity.actionBar?.hide()
        compose.setContent {
            CompositionLocalProvider(LocalDark provides dark,
                LocalDensity provides Density(LocalDensity.current.density, scale)) {
                StateActivityContent(device, direct) {}
            }
        }
    }
    private fun waitFor(text: String) {
        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
        }
    }
    private fun tap(text: String) {
        waitFor(text)
        compose.onNodeWithText(text).performClick()
    }
    private fun row(text: String) {
        waitFor(text)
        compose.onNodeWithText(text).performScrollTo().performClick()
    }
    private fun shot(name: String) {
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }
    private fun absent(text: String) = compose.onNodeWithText(text, substring = true).assertDoesNotExist()

    @Test fun workLogDetailsRetryAndStopRequireExplicitConfirmation() {
        mount()
        waitFor("维护完成")
        absent(secret)
        absent("自动维护未能加入队列")
        shot("state-work-log")
        tap("失败")
        waitFor("写入单元格")
        absent(secret)
        assertEquals(0, device.calls)
        row("重试")
        waitFor("旧草稿")
        assertEquals(0, device.calls)
        row("确认更新")
        waitFor("进行中")
        assertEquals(snapshot, device.startsWith)
        assertEquals(1, device.calls)
        row("停止更新")
        assertNull(device.stopped)
        row("确认停止")
        waitFor("已停止")
        assertEquals("started", device.stopped)
        assertEquals(1, device.calls)
        absent(secret)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h680dp-xhdpi")
    fun narrowConfirmationLosesPermissionOnRevisionChange() {
        mount(direct = true, scale = 1.35f, dark = true)
        waitFor("确认更新")
        shot("state-confirm-narrow")
        device.now.value = snapshot.copy(revision = "other")
        waitFor("设置已变化")
        compose.onNodeWithText("确认更新").assertIsNotEnabled()
        assertEquals(0, device.calls)
    }

    @Test fun localModelPickerPreservesScopeAndRestoresFallback() {
        mount()
        tap("选择模型")
        waitFor("deepseek-flash")
        absent(secret)
        tap("deepseek-flash")
        tap("保存")
        waitFor("本机指定")
        assertEquals("deepseek-flash", device.now.value.modelOverride)
        tap("选择模型")
        tap("跟随默认")
        tap("保存")
        waitFor("选择模型")
        assertNull(device.now.value.modelOverride)
        assertEquals(0, device.calls)
        device.now.value = snapshot.copy(sourceNamespace = "realm", enabled = false)
        waitFor("已关闭状态更新")
        absent("选择模型")
        absent("更新状态")
        tap("更新任务")
        waitFor("手动更新状态与图谱")
        tap("手动更新状态与图谱 · 失败")
        waitFor("只能查看")
        absent("重试")
        absent("停止更新")
    }

    @Test fun extractionRechecksValidityWithoutRevealingInputsOrCredentials() {
        mount()
        waitFor("正则提取模式")
        tap("正则提取")
        waitFor("消息 #31")
        absent("#99")
        tap("消息 #31 · 待处理")
        waitFor("北侧码头")
        waitFor("已隐藏敏感内容")
        absent(secret)
        tap("关闭")
        device.stale = true
        tap("消息 #31 · 待处理")
        waitFor("记录已过期")
        absent("北侧码头")
        absent(secret)
    }

    @Test @Config(qualifiers = "zh-rCN-w780dp-h360dp-land-xhdpi")
    fun activityAndLogsStayReadOnlyAcrossSources() {
        device.now.value = snapshot.copy(sourceNamespace = "source", enabled = false, readOnly = true)
        mount()
        waitFor("角色与会话来源不同")
        absent("更新状态")
        absent("选择模型")
        // The panel arrives independently of the log flow. Await its first emission before
        // asking LazyColumn to scroll, since on short screens the log is initially off screen.
        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodesWithText("正在读取…", substring = true).fetchSemanticsNodes().isEmpty()
        }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("失败"))
        tap("失败")
        waitFor("写入单元格")
        absent("重试")
        absent(secret)
        shot("state-task-landscape")
        assertEquals(0, device.calls)
    }

    @Test fun scanConfirmsDepthAndReportsOnlyFreshMatchesWithoutSending() {
        device.rows = emptyList()
        device.now.value = snapshot.copy(model = null)
        mount()
        waitFor("若仍没有可用连接")
        compose.onNodeWithText("选择模型").assertIsEnabled()
        tap("正则提取")
        waitFor("还没有提取记录")
        tap("扫描消息")
        waitFor("最近 36 条")
        waitFor("默认深度 12 条")
        assertEquals(0, device.scans)
        tap("确认扫描")
        waitFor("新增 2 项提取 · 1 条消息入队")
        shot("state-scan")
        assertEquals(1, device.scans)
        assertEquals(0, device.calls)
        tap("消息 #31 · 新命中")
        waitFor("北侧码头")
        absent(secret)
        tap("关闭")
        waitFor("消息 #32 · 已使用")
        tap("关闭")
        waitFor("消息 #30 · 无提取")
    }

    @Test fun activeGenerationPreventsScanningIncludingAfterOpeningConfirmation() {
        mount()
        tap("正则提取")
        tap("扫描消息")
        waitFor("确认扫描")
        device.running.value = listOf(TaskSnapshot("g", TaskKind.GROUP_GENERATION, TaskStatus.RUNNING,
            chatId = "c", createdAt = at, updatedAt = at))
        waitFor("请等待本次回复")
        compose.onNodeWithText("确认扫描").assertIsNotEnabled()
        tap("取消")
        waitFor("扫描消息")
        compose.onNodeWithText("扫描消息").assertIsNotEnabled()
        assertEquals(0, device.scans)
    }

    @Test fun onlyMatchingStandaloneTasksMayBeStopped() = runBlocking {
        val task = example("run", TaskStatus.RUNNING)
        for (foreign in listOf(
            task.copy(task = task.task.copy(chatId = "other")),
            task.copy(task = task.task.copy(kind = TaskKind.KG_UPDATE)),
            task.copy(progress = task.progress.copy(chatId = "other")),
            task.copy(progress = task.progress.copy(taskId = "other")),
            task.copy(progress = task.progress.copy(maintainKg = true)),
            task.copy(progress = task.progress.copy(historyRebuild = true)),
            task.copy(task = task.task.copy(status = TaskStatus.QUEUED), progress = task.progress.copy(automatic = true)),
        )) {
            device.items = listOf(foreign)
            assertTrue(runCatching { device.stopSingle("run") }.exceptionOrNull() is StError.Conflict)
            assertNull(device.stopped)
        }
    }
}
