package com.simpletavern.app.stage.pages

import android.app.Application
import com.simpletavern.core.model.CharacterCard
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class CharacterOpeningTest {
    private fun source(json: String) = CharacterCard(
        id = "alice", name = "小夏", firstMessage = "你好", extraJson = json, createdAt = "now", updatedAt = "now",
    )

    @Test fun draftsAreSavedButBecomeOpeningsOnlyWhenPromoted() {
        val base = CharacterDraft(name = "小夏", firstMessage = "你好")
        val withDraft = base.changeOpening(0, Opening("尚未写完", chip = false))
        val saved = CharacterForm.apply(null, withDraft)
        assertFalse(JSONObject(saved.extraJson!!).getJSONArray("extraFirstMessageEntries").getJSONObject(0).getBoolean("chip"))
        val reloaded = CharacterForm.draftOf(saved)
        assertTrue(reloaded.extraFirstMessages.isEmpty())
        assertEquals(listOf("尚未写完"), reloaded.openingDrafts)
        val promoted = reloaded.changeOpening(0, reloaded.openings.single().copy(text = "开门了", chip = true))
        val updated = CharacterForm.apply(saved, promoted)
        assertEquals(listOf("开门了"), CharacterForm.draftOf(updated).extraFirstMessages)
        assertTrue(CharacterForm.draftOf(updated).openingDrafts.isEmpty())
        assertEquals("你好", updated.firstMessage)
        val demoted = promoted.changeOpening(0, promoted.openings.single().copy(chip = false))
        assertEquals(listOf("开门了"), CharacterForm.draftOf(CharacterForm.apply(updated, demoted)).openingDrafts)
    }

    @Test fun deletingOneDuplicateKeepsMetadataOnTheOtherAfterPromotion() {
        val original = source("""
            {"unknown":{"value":100},"extraFirstMessageEntries":[
              {"text":"相同","id":"remove"},
              {"text":"相同","chip":false,"id":"keep","custom":[42]},
              {"text":"末尾","chip":true,"id":"last"},
              {"other":"not a greeting"}
            ]}
        """.trimIndent())
        val loaded = CharacterForm.draftOf(original)
        assertEquals(listOf("相同", "末尾"), loaded.extraFirstMessages)
        val removed = loaded.changeOpening(0, null)
        val promoted = removed.changeOpening(1, removed.openings[1].copy(text = "写好了", chip = true))
        val saved = CharacterForm.apply(original, promoted)
        val root = JSONObject(saved.extraJson!!)
        assertEquals(100, root.getJSONObject("unknown").getInt("value"))
        val entries = root.getJSONArray("extraFirstMessageEntries")
        assertEquals(3, entries.length())
        assertEquals("last", entries.getJSONObject(0).getString("id"))
        assertEquals("keep", entries.getJSONObject(1).getString("id"))
        assertTrue(entries.getJSONObject(1).getBoolean("chip"))
        assertEquals(42, entries.getJSONObject(1).getJSONArray("custom").getInt(0))
        assertEquals("not a greeting", entries.getJSONObject(2).getString("other"))
        assertEquals(listOf("末尾", "写好了"), CharacterForm.draftOf(saved).extraFirstMessages)
    }

    @Test fun cancellingKeepsTheSavedFormAndRemovingADraftDoesNotResurrectIt() {
        val original = source("""{"extraFirstMessageEntries":[{"text":"正在写","chip":false}]}""")
        val saved = CharacterForm.draftOf(original)
        val edited = saved.changeOpening(0, null)
        assertNotEquals(saved, edited)
        assertEquals(listOf("正在写"), saved.openingDrafts)
        assertEquals(original.extraJson, CharacterForm.apply(original, saved.copy(name = "夏")).extraJson)
        val removed = CharacterForm.apply(original, edited)
        assertTrue(CharacterForm.draftOf(removed).openings.isEmpty())
        val blank = edited.changeOpening(0, Opening("  ", chip = false))
        assertEquals(removed.extraJson, CharacterForm.apply(removed, blank).extraJson)
    }
}
