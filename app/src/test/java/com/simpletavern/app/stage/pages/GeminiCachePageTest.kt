package com.simpletavern.app.stage.pages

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
import com.simpletavern.app.ui.LocalCore
import com.simpletavern.core.api.*
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.*
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w360dp-h780dp-xhdpi")
class GeminiCachePageTest : CoreDatabaseTest() {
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
    private lateinit var source: TestCaches
    private val at = "2026-11-02T00:00:00Z"
    private fun <T> io(block: suspend () -> T): T = runBlocking(Dispatchers.IO) { block() }
    private fun row(text: String) = compose.onNodeWithText(text).performScrollTo().performClick()
    private fun lazy(text: String) {
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text))
        tap(text)
    }

    @Before fun start() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        io {
            core.onProcessStart()
            val json = """{"protocol":"gemini_generate_content","baseUrl":"https://generativelanguage.googleapis.com","model":"gemini-2.5-flash"}"""
            core.savePreset(ModelPreset("pilot", "灯塔观测", json, at, at))
            core.setProviderCredential("pilot", "sk-fake-only-secret")
            core.saveCharacter(CharacterCard("hero", "林岚", firstMessage = "private-first", createdAt = at, updatedAt = at))
            core.saveCharacterSettings("hero", CharacterSettings(localTools = listOf("ask_user")))
            val chat = core.createChat("hero", "港口电台")
            core.saveChat(chat.copy(overrides = chat.overrides.copy(presetId = "pilot")))
            id = chat.id
            core.appendManualMessage(chat.id, ChatRole.user, "private-last", null)
            val device = DeviceCacheSource(core, id)
            source = TestCaches(device, device.load(null))
        }
    }

    // Drive the real local prefix builder. No remote operation escapes this fixture.
    private inner class TestCaches(device: DeviceCacheSource, val initial: CachePanel) : CacheSessionSource by device {
        val owner = checkNotNull(initial.owner)
        val calls = CopyOnWriteArrayList<CacheCommand>()
        val loads = CopyOnWriteArrayList<String>()
        var blocked: CompletableDeferred<Unit>? = null
        var conflict = false
        var resume = false
        var stopped = false
        var binding: String? = null
        var actors = listOf(CacheMember(null, "港口电台"))
        fun entry(name: String, expired: Boolean = false): GeminiCacheEntry {
            val date = if (expired) "2020-01-01T00:00:00Z" else "2099-01-01T00:00:00Z"
            val meta = GeminiCacheMetadata("cachedContents/$name", "models/gemini-2.5-flash", date, 8320L)
            val state = GeminiCacheResourceState(owner, meta.name, if (expired) "expired" else "available",
                meta, "read-$name", listOf("read-$name"), at)
            return GeminiCacheEntry(state, "read-$name", "create-$name", true, false, false, false, true)
        }
        var records = listOf(entry("north"), entry("pier", true))
        override suspend fun members() = actors
        override suspend fun load(member: String?): CachePanel {
            loads.add(member.orEmpty())
            val rows = records.map { it.copy(selected = binding != null && it.bindingTaskId == binding) }
            return initial.copy(inspection = initial.inspection.copy(entries = rows,
                pending = if (!resume) emptyList() else listOf(GeminiCacheTaskProgress(
                    "old", owner, GeminiCacheAction.GET, at, at, "prior","queued")),
                selection = binding?.let { GeminiCacheGenerationSelection(it) }))
        }
        override suspend fun select(member: String?, binding: String?) { this.binding = binding }
        override suspend fun start(command: CacheCommand): String {
            calls.add(command)
            if (conflict) throw StError.Conflict("private-key")
            return calls.size.toString()
        }
        override suspend fun stop(id: String) { stopped = true; blocked?.complete(Unit) }
        override suspend fun await(id: String): GeminiCacheTaskProgress {
            blocked?.await()
            if (id == "old") {
                resume = false
                return GeminiCacheTaskProgress(id, owner, GeminiCacheAction.GET, at, at, "prior", "completed",
                    endedAt = at, remoteCompleted = true)
            }
            val cmd = calls[id.toInt() - 1]
            val action = when (cmd) {
                is CacheCommand.Create -> GeminiCacheAction.CREATE
                is CacheCommand.ListAccount -> GeminiCacheAction.LIST
                is CacheCommand.Inspect -> GeminiCacheAction.GET
                is CacheCommand.Renew -> GeminiCacheAction.UPDATE_TTL
                is CacheCommand.Delete -> GeminiCacheAction.DELETE
            }
            val meta = entry("north").state.metadata!!
            val page = if (cmd is CacheCommand.ListAccount)
                GeminiCacheListing(listOf(meta.copy(name = "cachedContents/public$id")), cmd.previous == null) else null
            return GeminiCacheTaskProgress(id, owner, action, at, at, "epoch", phase = if (stopped) "stopped" else "completed",
                remoteCompleted = !stopped, endedAt = at, resourceName = meta.name, resource = meta, listing = page)
        }
        override suspend fun storage(id: String) = GeminiCacheStorageView(owner, "cachedContents/north", at,
            "partial", "create-north", listOf(id), emptyList(),
            listOf(GeminiCacheStorageTotal("USD", "elapsed", "0.002", "0.003", 1)), 0, emptyList(), emptyList())
    }

    private fun show(dark: Boolean = false, scale: Float = 1f) {
        compose.setContent {
            CompositionLocalProvider(LocalCore provides core, LocalDark provides dark,
                LocalDensity provides Density(LocalDensity.current.density, scale)) {
                CachePage(source, {}, {})
            }
        }
        waitFor("新建缓存")
    }

    @Test fun sessionSettingsOpensCacheManagement() {
        var route: SessionGo? = null
        compose.setContent {
            CompositionLocalProvider(LocalCore provides core, LocalDark provides false) {
                SessionPage(core, id, { route = it }, {})
            }
        }
        waitFor("提示缓存")
        row("提示缓存")
        compose.waitForIdle()
        assertEquals(SessionGo.PromptCache, route)
    }

    @Test fun historyIsOptionalAndCreatingRequiresAnExplicitConfirmation() {
        show()
        shot("cache-overview")
        tap("新建缓存")
        waitFor("历史消息 0 条")
        compose.onNode(hasSetTextAction()).performTextReplacement("604801")
        compose.onNodeWithText("创建缓存").assertDoesNotExist()
        tap("1 小时")
        row("附带历史消息")
        waitFor("历史消息 1 条")
        compose.onNodeWithText("private-", substring = true).assertDoesNotExist()
        compose.onNodeWithText("sk-fake", substring = true).assertDoesNotExist()
        shot("cache-create")
        row("创建缓存")
        tap("取消")
        assertTrue(source.calls.isEmpty())
        row("创建缓存")
        tap("确认创建")
        waitFor("选择使用")
        assertTrue((source.calls.single() as CacheCommand.Create).preview.historyTail)
        waitFor("USD")
        shot("cache-resource")
        row("选择使用")
        waitFor("已为当前会话选择")
        compose.onNodeWithText("删除缓存").assertIsNotEnabled()
        assertEquals("create-north", source.binding)
        row("取消选择")
        waitFor("选择使用")
        assertNull(source.binding)
        assertEquals(1, source.calls.size)
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h640dp-xhdpi")
    fun cloudListIsOptInReadOnlyAndContinuesOnlyOnce() {
        show(true, 1.25f)
        lazy("云端列表")
        waitFor("查询云端")
        assertTrue(source.calls.isEmpty())
        tap("查询云端")
        waitFor("public1")
        shot("cache-cloud")
        compose.onNodeWithText("删除缓存").assertDoesNotExist()
        compose.onNodeWithText("选择使用").assertDoesNotExist()
        lazy("查询下一页")
        waitFor("public2")
        compose.onNodeWithText("查询下一页").assertDoesNotExist()
        assertEquals(listOf(null, "1"), source.calls.map { (it as CacheCommand.ListAccount).previous })
        tap("关闭")
        lazy("云端列表")
        waitFor("查询云端")
        compose.onNodeWithText("public2").assertDoesNotExist()
        assertEquals(2, source.calls.size)
    }

    @Test fun renewalAndDeletionAreSeparateDecisions() {
        show(true)
        lazy("north")
        row("核对云端")
        tap("查询状态")
        waitFor("已核对云端状态")
        row("更改有效期")
        row("1 天")
        row("确认时长")
        assertEquals(1, source.calls.size)
        tap("确认更改")
        waitFor("已更新有效期")
        assertEquals(86400L, (source.calls.last() as CacheCommand.Renew).seconds)
        row("删除缓存")
        tap("取消")
        assertEquals(2, source.calls.size)
        row("删除缓存")
        tap("确认删除")
        waitFor("已删除云端缓存")
        assertTrue(source.calls.last() is CacheCommand.Delete)
    }

    private fun cleanup() {
        source.records = source.records + source.entry("jetty", true) +
            source.entry("reef", true).copy(busy = true) + source.entry("archive", true).copy(confirmed = false)
        show(true)
        lazy("清理已过期缓存")
        tap("全选")
        waitFor("已选 2 / 2")
        shot("cache-cleanup")
        tap("删除所选")
        assertTrue(source.calls.isEmpty())
        tap("确认清理")
    }

    @Test fun cleanupStopsAtFirstConflictAndRedactsErrors() {
        source.conflict = true
        cleanup()
        waitFor("已清理 0 / 2")
        compose.onNodeWithText("private-key", substring = true).assertDoesNotExist()
        assertEquals("cachedContents/pier", (source.calls.single() as CacheCommand.Delete).entry.state.name)
    }

    @Test fun cancellationDoesNotSubmitRemainingDeletes() {
        source.blocked = CompletableDeferred()
        cleanup()
        waitFor("离开后")
        tap("停止")
        waitFor("已清理 0 / 2")
        assertTrue(source.stopped)
        assertEquals(1, source.calls.size)
    }

    @Test fun aMemberSwitchReloadsLocalRecordsWithoutContactingTheAccount() {
        source.actors = listOf(CacheMember("one", "林岚"), CacheMember("two", "洛舟"))
        show()
        tap("发言成员")
        tap("洛舟")
        waitFor("洛舟 · 点按切换")
        assertEquals("two", source.loads.last())
        assertTrue(source.calls.isEmpty())
    }

    @Test fun reopeningObservesPendingWorkWithoutReplayingOrStoppingIt() {
        source.blocked = CompletableDeferred()
        source.resume = true
        show()
        waitFor("正在等待之前")
        compose.onNodeWithText("停止").assertDoesNotExist()
        source.blocked!!.complete(Unit)
        waitFor("已核对云端状态")
        assertTrue(source.calls.isEmpty())
        assertFalse(source.stopped)
    }

    @Test @Config(qualifiers = "zh-rCN-w640dp-h320dp-land-xhdpi")
    fun largeTypeInLandscapeStillAllowsInspectingEachCleanupCandidate() {
        source.records = source.records + source.entry("dock", true).copy(busy = true)
        show(true, 1.4f)
        compose.onNode(hasScrollToIndexAction()).performScrollToKey("cleanup")
        tap("清理已过期缓存")
        compose.onNode(hasScrollToIndexAction()).performScrollToKey("cachedContents/dock")
        compose.onNodeWithText("dock").assertIsDisplayed()
        shot("cache-landscape")
        assertTrue(source.calls.isEmpty())
    }

    @Test fun archivedResourcesRequireInspectionBeforeMutationAndCannotBeBound() {
        source.records = listOf(source.entry("north").copy(confirmed = false, bindingTaskId = null))
        show()
        lazy("north")
        waitFor("请先核对云端状态")
        compose.onNodeWithText("核对云端").assertIsEnabled()
        compose.onNodeWithText("删除缓存").assertIsNotEnabled()
        compose.onNodeWithText("选择使用").assertDoesNotExist()
        assertTrue(source.calls.isEmpty())
    }
}
