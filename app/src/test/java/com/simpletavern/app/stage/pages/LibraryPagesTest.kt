package com.simpletavern.app.stage.pages

import android.app.Application
import android.os.Looper
import com.simpletavern.app.stage.scene.CardPrint.Suit
import com.simpletavern.app.stage.session.CatalogPick
import com.simpletavern.app.stage.session.ModelSettings
import com.simpletavern.app.stage.session.StageCard
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.model.CharacterCard
import com.simpletavern.core.model.ChatOverrides
import com.simpletavern.core.model.ModelPreset
import com.simpletavern.core.model.WorldBook
import com.simpletavern.core.model.WorldBookAttachment
import com.simpletavern.core.model.WorldBookEntry
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** What the M1b pages work out and write: world books per session, search hits, presets, memory. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class LibraryPagesTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val at = "2026-11-03T00:00:00Z"

    @Before fun open() {
        FakeAndroidKeyStore.install()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        listOf(SimpleTavernCore::class.java, AppDatabase::class.java).forEach {
            it.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        }
    }

    private fun <T> onCore(block: suspend (SimpleTavernCore) -> T): T {
        val core = SimpleTavernCore.get(app)
        val job = CoroutineScope(Dispatchers.Default).async { withTimeout(20_000) { core.onProcessStart(); block(core) } }
        while (!job.isCompleted) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(2) }
        return runBlocking { job.await() }
    }

    private fun book(id: String, global: Boolean = false) =
        WorldBook(id, "书$id", listOf(WorldBookEntry("e", "条目", content = "内容")), globalActive = global, createdAt = at, updatedAt = at)

    @Test fun aSessionFollowsItsCharacterUntilABookIsTakenOff() {
        val hero = CharacterCard("c", "老陈", attachedWorldBookIds = listOf("a", "b"), createdAt = at, updatedAt = at)
        val o = ChatOverrides()
        assertTrue(SessionBooks.following(o))

        val off = SessionBooks.unmount(o, hero, "a", global = false)
        assertEquals("session", off.worldBookSelectionMode)
        assertEquals("the session keeps the character's other book as its own", listOf("b"), off.worldBookAttachments.map { it.worldBookId })
        assertFalse(SessionBooks.following(off))

        val on = SessionBooks.mount(off, hero, "c")
        assertEquals(listOf("b", "c"), on.worldBookAttachments.map { it.worldBookId })
        // Changing the character later does not reach a session that keeps its own list.
        assertEquals(on, SessionBooks.mount(on, hero.copy(attachedWorldBookIds = listOf("z")), "c"))

        assertEquals(ChatOverrides(), SessionBooks.follow(on).copy(worldBookGlobalExclusions = emptyList()))
    }

    @Test fun mountingOnAFollowingSessionKeepsTheCharactersBooks() {
        val hero = CharacterCard("c", "老陈", attachedWorldBookIds = listOf("a"), createdAt = at, updatedAt = at)
        val on = SessionBooks.mount(ChatOverrides(worldBookAttachments = listOf(WorldBookAttachment("x", insertDepth = 7))), hero, "n")
        assertEquals("session", on.worldBookSelectionMode)
        assertEquals(listOf("x", "a", "n"), on.worldBookAttachments.map { it.worldBookId })
        assertEquals("its own attachment keeps its settings", 7, on.worldBookAttachments.first().insertDepth)
    }

    @Test fun aGlobalBookIsExcludedAndLetBackIn() {
        val out = SessionBooks.unmount(ChatOverrides(), null, "g", global = true)
        assertEquals(listOf("g"), out.worldBookGlobalExclusions)
        assertEquals("merge", out.worldBookSelectionMode)
        assertTrue(SessionBooks.mount(out, null, "g").worldBookGlobalExclusions.isEmpty())
    }

    @Test fun theSessionsBooksSayWhereTheyComeFrom() = onCore { core ->
        listOf(book("a"), book("b"), book("g", global = true)).forEach { core.saveWorldBook(it) }
        core.saveCharacter(CharacterCard("c", "老陈", firstMessage = "来了？", attachedWorldBookIds = listOf("a"), createdAt = at, updatedAt = at))
        val chat = core.createChat("c")
        val first = SessionBooks.mounted(core.getChat(chat.id), core.getCharacter("c"), core.activeWorldBooks(chat.id))
        assertEquals(mapOf("a" to SessionBooks.From.CHARACTER, "g" to SessionBooks.From.GLOBAL), first.associate { it.book.id to it.from })

        val fresh = core.getChat(chat.id)
        core.saveChat(fresh.copy(overrides = SessionBooks.mount(fresh.overrides, core.getCharacter("c"), "b")))
        val now = core.getChat(chat.id)
        val second = SessionBooks.mounted(now, core.getCharacter("c"), core.activeWorldBooks(chat.id)).associate { it.book.id to it.from }
        assertEquals(mapOf("a" to SessionBooks.From.SESSION, "b" to SessionBooks.From.SESSION, "g" to SessionBooks.From.GLOBAL), second)
    }

    @Test fun searchShowsTheWordsAroundTheMatchAndFindsItsCard() {
        val text = "一".repeat(60) + "老陈把伞斜过来" + "二".repeat(60)
        val s = SessionSearch.snippet(text, "伞", around = 5)
        assertEquals("…一一老陈把伞斜过来二二…", s)
        assertEquals("no match: the start", "短句", SessionSearch.snippet("短句", "无"))
        val cards = listOf(
            StageCard("n1", "n1", 1, Suit.CHARACTER, "开场", 1, 0, false, false, candidateIds = listOf("x")),
            StageCard("n2", "n2", 2, Suit.CHARACTER, "回复", 2, 1, false, false, candidateIds = listOf("y", "z")),
        )
        assertEquals(1 to 0, SessionSearch.locate(cards, "y"))
        assertEquals(1 to 1, SessionSearch.locate(cards, "z"))
        assertNull(SessionSearch.locate(cards, "tool"))
    }

    @Test fun aCopiedPresetHasItsOwnIdAndTheKey() = onCore { core ->
        val config = JSONObject().put("protocol", "openai_compatible_chat").put("baseUrl", "https://api.deepseek.com").put("model", "deepseek-chat").put("temperature", 0.7)
        core.savePreset(ModelPreset("p1", "深度求索", config.toString(), at, at))
        core.setProviderCredential("p1", "sk-test-only")
        val original = ModelSettings.presets(core).single { it.id == "p1" }
        val id = ModelSettings.copy(core, original)
        assertNotEquals("p1", id)
        val copy = core.getPreset(id)
        assertEquals("深度求索（副本）", copy.name)
        assertEquals("every setting goes with it", 0.7, JSONObject(copy.configJson).getDouble("temperature"), 0.0)
        assertEquals("sk-test-only", core.getProviderCredential(id))
    }

    @Test fun aCatalogProviderFillsAPresetWithoutGuessingItsAddress() = onCore { core ->
        val providers = core.getProviderCatalog().providers
        val deepseek = providers.first { it.id.contains("deepseek") && it.baseUrlTemplate?.contains('{') == false }
        val pick = CatalogPick.of(deepseek)
        assertEquals(deepseek.baseUrlTemplate!!.trimEnd('/'), pick.baseUrl)
        assertFalse(pick.vertex)
        providers.firstOrNull { it.baseUrlTemplate?.contains('{') == true }?.let { assertNull("a template is not an address", CatalogPick.of(it).baseUrl) }
        providers.firstOrNull { it.authStyle == "google_service_account" }?.let { v ->
            assertTrue(CatalogPick.of(v).vertex)
            assertEquals("gemini_generate_content", CatalogPick.of(v).protocol)
        }
        Unit
    }

    @Test fun memoryIsReadAndEditedByVersion() = onCore { core ->
        core.saveCharacter(CharacterCard("c", "老陈", firstMessage = "来了？", createdAt = at, updatedAt = at))
        val chat = core.createChat("c")
        assertNull(core.getMemory(chat.id))
        val first = core.editMemory(chat.id, "老陈住在巷口。", null)
        val second = core.editMemory(chat.id, "老陈住在巷口，开包子铺。", first.version)
        assertEquals("老陈住在巷口，开包子铺。", core.getMemory(chat.id)!!.content)
        assertTrue(second.version > first.version)
        assertTrue("an edit from an old version is refused", runCatching { core.editMemory(chat.id, "旧的", first.version) }.isFailure)
    }

    @Test fun filesAreTypedByTheirNames() {
        assertEquals("image/png", Attachments.mimeOf("a.PNG"))
        assertEquals("text/plain", Attachments.mimeOf("设定.txt"))
        assertEquals("application/octet-stream", Attachments.mimeOf("无后缀"))
    }

    @Test fun anImportReportIsCounted() {
        val r = com.simpletavern.core.model.ImportReport("b", "desktop", listOf(
            com.simpletavern.core.model.ImportReportItem("character", "1", "1", "converted"),
            com.simpletavern.core.model.ImportReportItem("chat", "2", "2", "converted"),
            com.simpletavern.core.model.ImportReportItem("chat", "3", null, "failed"),
        ), success = true)
        assertEquals("导入完成：角色 1 · 会话 1；1 项失败", DataWords.importLine(r))
    }
}
