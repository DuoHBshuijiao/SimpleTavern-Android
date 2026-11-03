package com.simpletavern.app.stage.pages

import android.app.Application
import android.os.Looper
import com.simpletavern.app.stage.ledger.FullEditorSearch
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.model.CharacterCard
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

/** What the M1a ledger pages write, without their screens: the character form, Persona switching, search. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PagesTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val at = "2026-11-02T00:00:00Z"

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

    @Test fun theCharacterFormKeepsWhatItDoesNotShow() {
        val extra = JSONObject()
            .put("mvuSomething", "kept")
            .put("extraFirstMessageEntries", org.json.JSONArray()
                .put(JSONObject().put("text", "第二种开场").put("chip", true))
                .put(JSONObject().put("text", "桌面上的草稿").put("chip", false)))
        val card = CharacterCard("c1", "老陈", personality = "话少", attachedWorldBookIds = listOf("book"), extraJson = extra.toString(), createdAt = at, updatedAt = at)
        val draft = CharacterForm.draftOf(card)
        assertEquals(listOf("第二种开场"), draft.extraFirstMessages)

        val saved = CharacterForm.apply(card, draft.copy(name = " 老陈 ", extraFirstMessages = listOf("第二种开场", "  ", "第三种")), now = "later")
        assertEquals("老陈", saved.name)
        assertEquals(listOf("book"), saved.attachedWorldBookIds)
        assertEquals("later", saved.updatedAt)
        val out = JSONObject(saved.extraJson!!)
        assertEquals("kept", out.getString("mvuSomething"))
        val entries = out.getJSONArray("extraFirstMessageEntries")
        assertEquals(listOf("第二种开场" to true, "第三种" to true, "桌面上的草稿" to false),
            (0 until entries.length()).map { entries.getJSONObject(it).let { e -> e.getString("text") to e.getBoolean("chip") } })
    }

    @Test fun aNewCharacterOpensWithItsAlternateGreetings() = onCore { core ->
        val card = CharacterForm.apply(null, CharacterDraft(name = "新人", firstMessage = "你好", extraFirstMessages = listOf("另一种")))
        core.saveCharacter(card)
        assertEquals(listOf("你好", "另一种"), core.characterOpeningMessages(card.id))
    }

    @Test fun switchingPersonaInASessionOrStartingANewOne() = onCore { core ->
        core.saveCharacter(CharacterCard("c1", "老陈", firstMessage = "来了？", createdAt = at, updatedAt = at))
        val a = PersonaActions.save(core, null, "阿青", "学徒")
        val b = PersonaActions.save(core, null, "小满", "")
        PersonaActions.setDefault(core, a.id)
        val chat = core.createChat("c1")
        assertEquals(a.id, core.getSettings().selectedPersonaId)

        PersonaActions.bind(core, chat.id, b.id)
        assertEquals(b.id, core.getChat(chat.id).userPersonaId)
        assertEquals("the switch becomes the default too", b.id, core.getSettings().selectedPersonaId)

        val fresh = PersonaActions.newSession(core, "c1", a.id, "老陈（新建会话）")
        assertEquals(a.id, core.getChat(fresh).userPersonaId)
        assertEquals("老陈（新建会话）", core.getChat(fresh).title)
        assertEquals(b.id, core.getChat(chat.id).userPersonaId)
    }

    @Test fun searchFindsEveryMatchAndWrapsAround() {
        val text = "雨还在下。雨停了。又下雨"
        val m = FullEditorSearch.matches(text, "雨")
        assertEquals(listOf(0, 5, 11), m)
        assertTrue(FullEditorSearch.matches(text, "").isEmpty())
        assertEquals("first after the cursor", 5, FullEditorSearch.next(m, cursor = 3, at = -1, step = 1))
        assertEquals("last before the cursor", 0, FullEditorSearch.next(m, cursor = 3, at = -1, step = -1))
        assertEquals("wraps forward", 0, FullEditorSearch.next(m, cursor = 11, at = 2, step = 1))
        assertEquals("wraps back", 11, FullEditorSearch.next(m, cursor = 0, at = 0, step = -1))
        assertEquals(listOf(0, 4), FullEditorSearch.matches("AbcdABC", "ab").let { listOf(it[0], it[1]) })
    }
}
