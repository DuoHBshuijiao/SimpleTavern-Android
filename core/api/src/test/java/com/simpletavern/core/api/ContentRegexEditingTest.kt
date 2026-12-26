package com.simpletavern.core.api

import android.app.Application
import com.simpletavern.core.data.Jsonx
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.model.*
import com.simpletavern.core.model.ContentRegexScope.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class ContentRegexEditingTest {
    private lateinit var core: SimpleTavernCore
    private lateinit var db: AppDatabase
    private val at = "2026-10-01T00:00:00Z"
    private val local = ContentRegexRule("card", pattern = "b", action = "replace", replacement = "c", order = 2)
    private val global = local.copy(id = "shared", pattern = "a", replacement = "b", order = 1)
    private val card = CharacterCard("hero", createdAt = at, updatedAt = at,
        contentRegexRulesJson = Jsonx.encode(listOf(local)))
    private val chat = ChatSession("one", card.id, createdAt = at, updatedAt = at)
    private fun io(block: suspend CoroutineScope.() -> Unit) = runBlocking(Dispatchers.IO) { withTimeout(20_000, block) }
    private suspend fun session(id: String = chat.id) = core.loadContentRegex(SESSION, id)
    private suspend fun failure(block: suspend () -> Unit) =
        try { block(); throw AssertionError("expected validation or conflict") } catch (e: StError) { e }

    @Before fun open() {
        FakeAndroidKeyStore.install()
        for (type in listOf(SimpleTavernCore::class.java, AppDatabase::class.java))
            type.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        db = AppDatabase.get(app)
        io {
            core.onProcessStart()
            core.content.saveCharacter(card)
            core.chats.saveSession(chat)
            core.chats.saveSession(chat.copy(id = "other"))
        }
    }
    @After fun close() {
        io { core.scope.coroutineContext.job.cancelAndJoin() }
        db.close()
    }

    @Test fun perChatSwitchesOrderingAndExplicitEmptyCanBeUndoneWithoutEditingGlobalOrCard() = io {
        core.saveContentRegex(core.loadContentRegex(GLOBAL), ContentRegexEdit(listOf(global)))
        val initial = session()
        assertEquals("character", initial.inheritedFrom)
        assertTrue(initial.edit.inherit)
        assertEquals(listOf(global, local), initial.effectiveRules)
        assertEquals(listOf(local), core.loadContentRegex(CHARACTER, card.id).effectiveRules)
        val draft = initial.edit.copy(depth = 3, orderByRuleId = mapOf("card" to 0))
        assertEquals("b", core.previewContentRegexEdit(initial, draft, "a").persistedText)
        assertEquals("c", core.previewContentRegex(chat.id, "a").persistedText)
        val saved = core.saveContentRegex(initial, draft)
        assertEquals(draft, session().edit)
        assertEquals(saved.effectiveRules, core.effectiveContentRegexRules(chat.id))
        assertEquals("b", core.previewContentRegex(chat.id, "a").persistedText)
        val disabled = core.saveContentRegex(saved, draft.copy(enabledByRuleId = mapOf("shared" to false)))
        assertEquals("a", core.previewContentRegex(chat.id, "a").persistedText)
        assertEquals("c", core.previewContentRegex("other", "a").persistedText)
        val empty = core.saveContentRegex(disabled, ContentRegexEdit())
        assertEquals("[]", core.chats.getSession(chat.id)!!.overrides.contentRegexRulesJson)
        assertEquals(listOf(global), empty.effectiveRules)
        val shadow = global.copy(pattern = "a", replacement = "shadow")
        val isolated = core.saveContentRegex(empty, ContentRegexEdit(listOf(shadow)))
        assertEquals(listOf(global), isolated.effectiveRules)
        val restored = core.saveContentRegex(isolated, ContentRegexEdit(inherit = true))
        assertNull(core.chats.getSession(chat.id)!!.overrides.contentRegexRulesJson)
        assertEquals(initial.effectiveRules, restored.effectiveRules)
        assertEquals(listOf(global), core.loadContentRegex(GLOBAL).effectiveRules)
        assertEquals(listOf(local), core.characterContentRegexRules(card.id))
    }

    @Test fun compareAndSetAcrossInputsAndAtomicRejectionLeaveOtherSettingsIntact() = io {
        val old = session()
        val globalState = core.loadContentRegex(GLOBAL)
        core.saveSettingsJson("""{"keep":{"nested":true}}""")
        val savedGlobal = core.saveContentRegex(globalState, ContentRegexEdit(listOf(global)))
        assertTrue(Jsonx.decode<JsonObject>(core.getSettingsJson()!!).containsKey("keep"))
        assertTrue(failure { core.saveContentRegex(old, old.edit.copy(depth = 9)) } is StError.Conflict)
        assertTrue(failure { core.saveContentRegex(globalState, ContentRegexEdit()) } is StError.Conflict)
        val beforeCardChange = session()
        val originalCard = core.loadContentRegex(CHARACTER, card.id)
        core.content.saveCharacter(card.copy(name = "New name"))
        core.saveContentRegex(originalCard, ContentRegexEdit(listOf(local.copy(replacement = "changed"))))
        assertEquals("New name", core.content.getCharacter(card.id)!!.name)
        assertTrue(failure { core.saveContentRegex(beforeCardChange, ContentRegexEdit()) } is StError.Conflict)
        assertTrue(failure { core.saveContentRegex(originalCard, ContentRegexEdit()) } is StError.Conflict)
        val fresh = session()
        core.chats.saveSession(chat.copy(title = "New title", overrides = ChatOverrides(prompt = "keep")))
        val results = listOf(21, 44).map { depth -> async {
            try { core.saveContentRegex(fresh, fresh.edit.copy(depth = depth)); true }
            catch (_: StError.Conflict) { false }
        } }.awaitAll()
        assertEquals(1, results.count { it })
        val committed = session()
        assertTrue(committed.edit.depth in setOf(21, 44))
        assertEquals("New title", core.chats.getSession(chat.id)!!.title)
        assertEquals("keep", core.chats.getSession(chat.id)!!.overrides.prompt)
        for (invalid in listOf(
            committed.edit.copy(depth = 0), committed.edit.copy(depth = 501),
            committed.edit.copy(orderByRuleId = mapOf("missing" to 1)),
            ContentRegexEdit(listOf(local, local)),
            ContentRegexEdit(List(100) { local.copy(id = "new-$it") }),
            ContentRegexEdit(listOf(local.copy(pattern = ""))),
            ContentRegexEdit(listOf(local.copy(action = "extract", extractSource = "capture_group", extractGroupIndex = 2))),
            ContentRegexEdit(listOf(local.copy(pattern = "(")), depth = 27, enabledByRuleId = mapOf("shared" to false)),
        )) {
            failure { core.saveContentRegex(committed, invalid) }
            assertEquals(committed.revision, session().revision)
        }
        assertTrue(failure { core.saveContentRegex(savedGlobal, savedGlobal.edit.copy(depth = 1)) } is StError.Validation)
        assertEquals(savedGlobal.revision, core.loadContentRegex(GLOBAL).revision)
    }

    @Test fun unsupportedImportedPatternsCanBeDisabledWithoutExposingTheSourceOnReadErrors() = io {
        val raw = """[{"id":"opaque","pattern":"(","unknown":true}]"""
        core.content.saveCharacter(card.copy(contentRegexRulesJson = raw))
        val source = core.loadContentRegex(CHARACTER, card.id)
        val disabled = core.saveContentRegex(source, ContentRegexEdit(source.edit.rules.map { it.copy(enabled = false) }))
        assertFalse(disabled.effectiveRules.single().enabled)
        assertTrue(core.content.getCharacter(card.id)!!.contentRegexRulesJson!!.contains("unknown"))
        failure { core.saveContentRegex(disabled, source.edit) }
        assertFalse(core.contentRegexProjector(chat.id).active)
        core.content.saveSettingsJson("""{"private":"never-print-this","contentRegexRuleLibrary":""", at)
        val error = failure { core.loadContentRegex(GLOBAL) }
        assertTrue(error is StError.Validation)
        assertFalse(error.message.contains("never-print-this"))
    }

    @Test fun importedRulesRetainMetadataAndUseOnlyTheExactSourceOrBoundAssistant() = io {
        val source = "desktop:fixture"
        val imported = card.copy(id = "import", sourceNamespace = source, sourceId = "hero",
            contentRegexRulesJson = """[{"id":"imported","pattern":"b","future":{"value":42},"enabled":"TRUE"}]""")
        val settings = """{"contentRegexRuleLibrary":[{"id":"origin","pattern":"a"}]}"""
        core.saveContentRegex(core.loadContentRegex(GLOBAL), ContentRegexEdit(listOf(global)))
        core.content.saveCharacter(imported)
        core.content.saveAssistant(AssistantConfig("origin-settings", settings, at, source))
        val origin = chat.copy(id = "origin", sourceNamespace = source, characterId = imported.id)
        core.chats.saveSession(origin)
        val inherited = session(origin.id)
        assertEquals(source, inherited.sourceNamespace)
        assertEquals(setOf("origin", "imported"), inherited.effectiveRules.map { it.id }.toSet())
        val own = core.saveContentRegex(inherited, ContentRegexEdit(inherited.inheritedRules.map { it.copy(name = "Mine") }))
        assertFalse(own.edit.inherit)
        val raw = core.chats.getSession(origin.id)!!.overrides.contentRegexRulesJson!!
        assertEquals("42", Jsonx.decode<JsonArray>(raw).first().jsonObject["future"]!!.jsonObject["value"].toString())
        assertEquals(imported.contentRegexRulesJson, core.content.getCharacter(imported.id)!!.contentRegexRulesJson)
        assertEquals(settings, core.content.getAssistant("origin-settings")!!.settingsJson)
        val assistant = AssistantConfig("bound", """{"contentRegexRules":[{"id":"only","pattern":"d"}]}""", at, source)
        core.content.saveAssistant(assistant)
        val bound = origin.copy(id = "bound-chat", overrides = ChatOverrides(assistant = AssistantChatBinding(assistant.id)))
        core.chats.saveSession(bound)
        val original = session(bound.id)
        assertEquals("assistant", original.inheritedFrom)
        assertEquals("only", original.effectiveRules.single().id)
        val explicit = core.saveContentRegex(original, ContentRegexEdit())
        assertTrue(explicit.effectiveRules.isEmpty())
        assertEquals(original.effectiveRules, core.saveContentRegex(explicit, original.edit).effectiveRules)
        core.content.saveAssistant(assistant.copy(sourceNamespace = "wrong"))
        assertTrue(failure { session(bound.id) } is StError.Conflict)
        core.chats.saveSession(chat.copy(characterId = imported.id))
        assertTrue(failure { session() } is StError.Conflict)
    }

    @Test fun archivedChatWithNativeCardKeepsItsOwnLibraryAndDoesNotImportLocalRules() = io {
        val namespace = "desktop:old"
        core.saveContentRegex(core.loadContentRegex(GLOBAL), ContentRegexEdit(listOf(global)))
        core.content.saveCharacter(card.copy(contentRegexRulesJson = """[{"id":"native","pattern":"b"}]"""))
        core.content.saveAssistant(AssistantConfig("archive", """{"contentRegexRuleLibrary":[{"id":"archive","pattern":"a"}]}""",
            at, namespace))
        core.chats.saveSession(chat.copy(sourceNamespace = namespace))
        val before = session()
        assertEquals("none", before.inheritedFrom)
        assertEquals("archive", before.effectiveRules.single().id)
        val saved = core.saveContentRegex(before, before.edit.copy(enabledByRuleId = mapOf("archive" to false)))
        assertFalse(saved.effectiveRules.single().enabled)
        assertEquals("native", core.characterContentRegexRules(card.id).single().id)
        assertEquals(global, core.loadContentRegex(GLOBAL).effectiveRules.single())
    }

    @Test fun rikkaDatabaseOnlyReadsCardEvenWhenAnotherAssistantContainsAnUnrelatedLibrary() = io {
        val namespace = "rikka_hub:no-settings"
        val imported = card.copy(sourceNamespace = namespace, sourceId = "1")
        core.content.saveCharacter(imported)
        core.chats.saveSession(chat.copy(sourceNamespace = namespace))
        val settings = """{"contentRegexRuleLibrary":[{"id":"other","pattern":"x"}]}"""
        core.content.saveAssistant(AssistantConfig("a", settings, at, namespace))
        assertEquals(listOf(local), session().effectiveRules)
        core.content.saveAssistant(AssistantConfig("b", settings, at, namespace))
        assertEquals(listOf(local), core.effectiveContentRegexRules(chat.id))
        assertEquals(listOf(local), session().effectiveRules)
    }

    @Test fun characterFormKeepsIndependentRulesAndRejectsSimultaneousDifferentEdits() = io {
        val state = core.loadContentRegex(CHARACTER, card.id)
        val rule = local.copy(replacement = "editor")
        core.saveContentRegex(state, ContentRegexEdit(listOf(rule)))
        val settings = CharacterSettings()
        assertTrue(failure {
            core.saveCharacterForm(card.copy(sourceNamespace = "other"), card, settings, settings)
        } is StError.Conflict)
        val competing = card.copy(name = "rejected", contentRegexRulesJson = "[]")
        assertTrue(failure { core.saveCharacterForm(competing, card, settings, settings) } is StError.Conflict)
        assertEquals(card.name, core.content.getCharacter(card.id)!!.name)
        val merged = core.saveCharacterForm(card.copy(name = "renamed"), card, settings, settings)
        assertEquals("renamed", merged.first.name)
        assertEquals(listOf(rule), Jsonx.decode<List<ContentRegexRule>>(merged.first.contentRegexRulesJson!!))
        assertEquals(listOf(rule), session().effectiveRules)
    }

    @Test fun legacyOverrideOrderIsMigratedOnceAndUnknownFieldsArePreserved() = io {
        val row = db.chats().get(chat.id)!!
        val source = """{"contentRegexOrderByRuleId":{"card":9}}"""
        val raw = buildJsonObject { put("extraJson", source); put("futureKey", true) }
        db.chats().upsert(row.copy(overridesJson = raw.toString()))
        val state = session()
        assertEquals(9, state.effectiveRules.single().order)
        core.saveContentRegex(state, state.edit.copy(orderByRuleId = emptyMap()))
        assertEquals(local.order, session().effectiveRules.single().order)
        val kept = Jsonx.decode<JsonObject>(db.chats().get(chat.id)!!.overridesJson)
        assertEquals(JsonPrimitive(true), kept["futureKey"])
        assertEquals(source, kept["extraJson"]!!.jsonPrimitive.content)
    }

    @Test fun groupUsesPersistentOwnerAndRequestProjectionNeverMutatesTheStoredHistory() = io {
        val speaker = card.copy(id = "speaker", contentRegexRulesJson = Jsonx.encode(listOf(local.copy(replacement = "wrong"))))
        core.content.saveCharacter(speaker)
        val group = chat.copy(isGroup = true, memberIds = listOf(card.id, speaker.id))
        core.chats.saveSession(group)
        val initial = session()
        assertEquals("group", initial.inheritedFrom)
        core.saveContentRegex(initial, initial.edit.copy(depth = 1))
        val user = MessageCandidate("old", ChatRole.user, "b", createdAt = at)
        val latest = user.copy(id = "latest", role = ChatRole.assistant)
        val tool = user.copy(id = "tool", role = ChatRole.tool)
        val rows = listOf(user, latest, tool)
        rows.forEach { core.chats.appendNode(group.id, it) }
        val projected = core.memory.projectRegexContent(group.copy(characterId = speaker.id), rows)
        assertEquals(listOf("b", "c", "b"), projected.map { it.content })
        val old = core.previewMessageContentRegex(group.id, user.id)
        assertEquals("b", old.content)
        assertEquals("c", old.displayContent)
        assertEquals("c", core.previewMessageContentRegex(group.id, latest.id).content)
        assertEquals("b", core.chats.getCandidate(group.id, latest.id)!!.content)
        val before = session()
        core.chats.saveSession(group.copy(characterId = speaker.id, overrides = ChatOverrides(contentRegexScanDepthDefault = 1)))
        assertTrue(failure { core.saveContentRegex(before, before.edit.copy(depth = 10)) } is StError.Conflict)
    }

    @Test fun extractionCountsCompletedBodiesAcrossToolPagesAndHonoursTheHistorySwitch() = io {
        val rule = local.copy(action = "extract", replacement = null)
        val state = core.saveContentRegex(session(), ContentRegexEdit(listOf(rule), depth = 1))
        val first = MessageCandidate("first", ChatRole.user, "b", createdAt = at)
        core.chats.transaction {
            core.chats.appendNode(chat.id, first)
            core.chats.appendNode(chat.id, first.copy(id = "latest"))
            repeat(34) { core.chats.appendNode(chat.id, first.copy(id = "tool-$it", role = ChatRole.tool)) }
            core.chats.appendNode(chat.id, first.copy(id = "summary", extraJson = """{"historyCheckpoint":true}"""))
            core.chats.appendNode(chat.id, first.copy(id = "partial", role = ChatRole.assistant,
                generationMetadataJson = Jsonx.encode(GenerationMetadata(requestId = "r", status = "stopped"))))
        }
        assertEquals(listOf("latest"), core.scanContentRegex(chat.id).map { it.messageId })
        val history = core.saveContentRegex(state, state.edit.copy(rules = listOf(rule.copy(scanAllHistory = true))))
        assertTrue(core.pendingContentRegex(chat.id).isEmpty())
        assertEquals(listOf("first", "latest"), core.scanContentRegex(chat.id).map { it.messageId })
        assertEquals(2, core.pendingContentRegex(chat.id).size)
        core.saveContentRegex(history, history.edit.copy(enabledByRuleId = mapOf(rule.id to false)))
        assertTrue(core.scanContentRegex(chat.id).isEmpty())
        assertTrue(core.pendingContentRegex(chat.id).isEmpty())
    }

    @Test fun draftPreviewAndAwaitingToolsRespectOpeningAndReasoningWithoutQueueWrites() = io {
        val rule = local.copy(applyToReasoning = true)
        val draft = core.previewContentRegexRule(rule, "bb", opening = true)
        assertEquals("bb", draft.persistedText)
        assertEquals("cc", draft.displayText)
        assertEquals(2, core.previewContentRegexRule(rule, "bb", reasoning = true).matchCounts["card"])
        assertTrue(failure { core.validateContentRegexRule(rule.copy(pattern = "(", enabled = false)) } is StError.Validation)
        core.saveContentRegex(session(), ContentRegexEdit(listOf(rule)))
        val first = MessageCandidate("greeting", ChatRole.assistant, "b", createdAt = at)
        core.chats.appendNode(chat.id, first)
        val toolCall = first.copy(id = "call", content = "", reasoningContent = "b",
            generationMetadataJson = Jsonx.encode(GenerationMetadata(requestId = "test", status = "awaiting_tools")))
        core.chats.appendNode(chat.id, toolCall)
        assertEquals("b", core.previewMessageContentRegex(chat.id, first.id).content)
        assertEquals("c", core.previewMessageContentRegex(chat.id, toolCall.id).reasoningContent)
        assertEquals("b", core.chats.getCandidate(chat.id, toolCall.id)!!.reasoningContent)
        assertTrue(core.listContentRegexRecords(chat.id).isEmpty())
    }
}
