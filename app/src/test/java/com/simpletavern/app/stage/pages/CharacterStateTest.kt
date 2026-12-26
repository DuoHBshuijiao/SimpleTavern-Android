package com.simpletavern.app.stage.pages

import android.app.Application
import com.simpletavern.core.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CharacterStateTest {
    private val raw = """[
        {"name":"删除","columns":["值"],"privateField":"discard"},
        {"name":"地点","columns":["昨天","今天"],"extension":{"order":[2,1]},"rows":[
          {"field":"清晨","cells":{"昨天":"出航"},"id":"remove"},
          {"field":"中午","cells":{"昨天":" 海风 ","今天":"码头"},"id":"keep","extra":true},
          {"field":"傍晚","cells":{"今天":""},"id":"sparse"}
        ]}
    ]"""
    private val original = CharacterCard(
        "role", "林岚", createdAt = "today", updatedAt = "today",
        mvuEnabled = true, mvuMode = "directive", mvuDirective = "保留航程", initialStateTablesJson = raw,
        extraJson = """{"extraFirstMessageEntries":[{"text":"你好","id":"keep"}],"newField":42}""",
    )

    @Test fun formCarriesStateAlongsideLatestRegexAndUnknownCardFields() {
        val draft = CharacterForm.draftOf(original)
        assertEquals(CharacterStateDraft(true, "directive", "保留航程", raw), draft.state)
        val later = original.copy(contentRegexRulesJson = """[{"id":"new"}]""")
        val submitted = draft.copy(state = draft.state!!.copy(enabled = false, mode = "regex"))
        val card = CharacterForm.apply(later, submitted)
        assertFalse(card.mvuEnabled)
        assertEquals("regex", card.mvuMode)
        assertEquals("保留航程", card.mvuDirective)
        assertEquals(raw, card.initialStateTablesJson)
        assertEquals(later.contentRegexRulesJson, card.contentRegexRulesJson)
        assertEquals(later.extraJson, card.extraJson)
        assertEquals(listOf("你好"), CharacterForm.draftOf(card).extraFirstMessages)
    }

    @Test fun malformedLegacyValuesAreOpaqueOnUnrelatedEdits() {
        val legacy = original.copy(mvuMode = "extension", initialStateTablesJson = """[{"other":"keep"}]""")
        val changed = CharacterForm.apply(legacy, CharacterForm.draftOf(legacy).copy(name = "夏"))
        MvuValidation.character(legacy, changed)
        assertEquals(legacy.initialStateTablesJson, changed.initialStateTablesJson)
        assertEquals("extension", changed.mvuMode)
        assertEquals("extension", CharacterForm.apply(legacy, CharacterDraft(name = "夏")).mvuMode)
        assertThrows(StError.Validation::class.java) { MvuValidation.initial(changed.initialStateTablesJson) }
        assertNull(CharacterStateDraft(original).withDirective("  ").directive)
    }

    @Test fun swappingColumnNamesAcrossAnInvalidIntermediateStatePreservesEveryValueAndExtra() {
        val initial = MvuValidation.initial(raw)
        val table = StateTableDraft.read(initial, raw)[1].removeRow(0)
        val clash = table.rename(0, "今天")
        assertThrows(StError.Validation::class.java) { listOf(clash).initialJson() }
        val renamed = clash.rename(1, "昨天").copy(name = "航程")
        val json = listOf(renamed).initialJson()!!
        val decoded = MvuValidation.initial(json).single()
        assertEquals("航程", decoded.name)
        assertEquals(listOf("今天", "昨天"), decoded.columns)
        assertEquals(mapOf("今天" to " 海风 ", "昨天" to "码头"), decoded.rows.first().cells)
        assertEquals(mapOf("昨天" to ""), decoded.rows.last().cells)
        val objectValue = Json.parseToJsonElement(json).jsonArray.single().jsonObject
        assertEquals("""{"order":[2,1]}""", objectValue["extension"].toString())
        assertFalse("privateField" in objectValue)
        val rows = objectValue.getValue("rows").jsonArray
        assertEquals(JsonPrimitive("keep"), rows.first().jsonObject["id"])
        assertEquals(JsonPrimitive(true), rows.first().jsonObject["extra"])
        assertEquals(JsonPrimitive("sparse"), rows.last().jsonObject["id"])
        assertTrue(initial[1].rows.first().cells.containsKey("昨天"))
    }

    @Test fun addingAndRemovingColumnsNeverRevivesDeletedCellsOrReusesAnExistingName() {
        val table = StateTableDraft.read(MvuValidation.initial(raw), raw)[1].removeColumn(0)
        val changed = table.rename(0, "列2").addColumn().addRow()
        assertEquals(listOf("列2", "列3"), changed.columns)
        val applied = listOf(changed).definitions().single()
        assertEquals(mapOf("列3" to ""), applied.rows.first().cells)
        assertEquals(mapOf("列2" to "码头", "列3" to ""), applied.rows[1].cells)
        assertEquals(mapOf("列2" to "", "列3" to ""), applied.rows.last().cells)
        assertNull(emptyList<StateTableDraft>().initialJson())
    }

    @Test fun unsavedAndAppliedEditsSurviveRotationUntilTheOwnerCloses() {
        val cards = CharacterEdits()
        val page = cards.open(null)
        page.draft.value = CharacterDraft("夏", state = CharacterStateDraft(initialJson = raw))
        page.tablesOpen = true
        assertSame(page, cards.open(null))
        page.original.value = CharacterForm.apply(null, page.draft.value)
        assertTrue(cards.active)
        assertSame(page, cards.open(cards.characterId))
        assertTrue(cards.open(cards.characterId).tablesOpen)
        cards.close(page)
        assertFalse(cards.active)
        assertNull(cards.characterId)
        assertNotSame(page, cards.open(null))

        val owners = StateTableEdits()
        val source = MvuValidation.initial(raw)
        val current = owners.open("session:chat", source, null)
        current.replace(current.tables.first().copy(name = "尚未保存"))
        assertTrue(current.dirty)
        val rotated = owners.open("session:chat", source.toList(), null)
        assertEquals("尚未保存", rotated.tables.first().name)
        val other = owners.open("character:chat", source, raw)
        assertFalse(other.dirty)
        owners.close(current)
        assertSame(other, owners.open("character:chat", source, raw))
        owners.close(other)
        assertNotSame(other, owners.open("character:chat", source, raw))
    }
}
