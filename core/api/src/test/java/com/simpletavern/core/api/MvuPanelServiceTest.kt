package com.simpletavern.core.api

import android.app.Application
import android.os.Looper
import android.os.ResultReceiver
import com.simpletavern.core.conversation.GroupSetup
import com.simpletavern.core.data.Jsonx
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import com.simpletavern.testing.fakes.FakeLlmServer
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

abstract class StateMaintenanceFixture {
    protected lateinit var core: SimpleTavernCore
    protected lateinit var db: AppDatabase
    protected val fake = FakeLlmServer(port = 0, charsPerSecond = 40_000.0)
    protected val at = "2026-10-10T00:00:00Z"
    protected fun tables(value: String) = listOf(StatusTableDef("day", listOf("weather"),
        listOf(StatusTableRow("port", mapOf("weather" to value)))))
    protected val card = CharacterCard("hero", "林岚", firstMessage = "打开窗", mvuEnabled = true, mvuMode = "directive",
        mvuDirective = "更新天气", initialStateTablesJson = Jsonx.encode(tables("sunny")), createdAt = at, updatedAt = at)
    protected fun io(block: suspend CoroutineScope.() -> Unit) = runBlocking(Dispatchers.IO) { withTimeout(25_000, block) }
    protected suspend fun failure(block: suspend () -> Unit): StError =
        try { block(); throw AssertionError("expected rejection") } catch (e: StError) { e }

    @Before fun open() {
        FakeAndroidKeyStore.install()
        for (type in listOf(SimpleTavernCore::class.java, AppDatabase::class.java))
            type.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        db = AppDatabase.get(app)
        io { core.onProcessStart(); core.saveCharacter(card) }
    }

    @After fun close() {
        try { io { core.scope.coroutineContext.job.cancelAndJoin() } }
        finally { db.close(); fake.stop() }
    }

    /** The Robolectric host needs to acknowledge task registration before the local server is called. */
    protected fun drive(block: suspend CoroutineScope.() -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        val job = CoroutineScope(Dispatchers.Default).async { withTimeout(25_000, block) }
        while (!job.isCompleted) {
            val intent = shadowOf(app).nextStartedService
            if (intent?.action == ForegroundTaskHost.ACTION_ENSURE_HOST) {
                core.taskHost.promoted("fixture")
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<ResultReceiver>(ForegroundTaskHost.EXTRA_READY_RECEIVER)
                    ?.send(ForegroundTaskHost.RESULT_READY, null)
            }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(2)
        }
        runBlocking { job.await() }
    }

    protected suspend fun connected(): ChatSession {
        fake.start()
        val config = """{"protocol":"openai_compatible_chat","baseUrl":"${fake.baseUrl}","model":"fake-fast"}"""
        core.savePreset(ModelPreset("fixture", "测试连接", config, at, at))
        core.setProviderCredential("fixture", FakeLlmServer.KEY)
        val chat = core.createChat(card.id)
        return chat.copy(overrides = chat.overrides.copy(presetId = "fixture")).also { core.chats.saveSession(it) }
    }

    protected suspend fun finish(task: TaskSnapshot): TaskSnapshot {
        while (true) {
            val latest = core.getTask(task.id)
            if (latest.status.isTerminal) return latest
            delay(10)
        }
    }

}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class MvuPanelServiceTest : StateMaintenanceFixture() {
    private fun scriptCell() = fake.enqueueStream(
        """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"fixture","type":"function","function":{"name":"mvu_set_cell","arguments":"{\"table_name\":\"day\",\"field\":\"port\",\"column\":\"weather\",\"value\":\"rain\"}"}}]}}]}""",
        """{"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
        "[DONE]",
    )

    @Test fun cardDraftValidationDoesNotRewriteEarlierChatsOrUntouchedImports() = io {
        val chat = core.createChat(card.id)
        val base = core.loadMvuPanel(chat.id)
        assertEquals(tables("sunny"), base.tables)
        assertEquals("chat_assistant", base.state!!.source)
        val settings = CharacterSettings()
        val initial = tables("new").single()
        for (bad in listOf("{}", "not json", Jsonx.encode(listOf(initial, initial)),
            Jsonx.encode(listOf(initial.copy(columns = listOf("a", " a ")))),
            Jsonx.encode(listOf(initial.copy(rows = initial.rows + initial.rows))),
            Jsonx.encode(listOf(initial.copy(columns = listOf("unknown")))),
            Jsonx.encode(tables("x".repeat(12_001))))) {
            assertTrue(failure { core.saveCharacterForm(card.copy(initialStateTablesJson = bad), card, settings, settings) }
                is StError.Validation)
        }
        assertEquals(card, core.getCharacter(card.id))
        val next = card.copy(initialStateTablesJson = Jsonx.encode(tables("new")))
        core.saveCharacterForm(next, card, settings, settings)
        assertTrue(failure { core.saveCharacterForm(card, card, settings, settings) } is StError.Conflict)
        assertEquals(base.state, core.getMvu(chat.id))
        assertEquals(tables("new"), core.getMvu(core.createChat(card.id).id)!!.tables)
        val imported = card.copy(id = "old", initialStateTablesJson = "unknown-format")
        core.content.saveCharacter(imported)
        core.saveCharacterForm(imported.copy(name = "renamed"), imported, settings, settings)
        assertEquals(imported.initialStateTablesJson, core.getCharacter(imported.id).initialStateTablesJson)
        assertTrue(failure { core.createChat(imported.id) } is StError.Validation)
        assertTrue(core.chats.listSessions().none { it.characterId == imported.id })
    }

    @Test fun observerFollowsConfigAndStateWhileIgnoringStreamingTouchesAndUnrelatedChats() = io {
        val one = core.createChat(card.id)
        val two = core.createChat(card.id)
        val events = Channel<MvuPanelSnapshot?>(Channel.UNLIMITED)
        val job = launch { core.observeMvuPanel(one.id).collect { events.send(it) } }
        try {
            val first = requireNotNull(events.receive())
            assertTrue(first.enabled)
            assertEquals("directive", first.mode)
            val other = core.loadMvuPanel(two.id)
            core.saveMvuTables(other, tables("away"))
            val original = core.chats.selectedMessages(one.id).single().candidate
            val last = original.copy(content = "updated")
            core.chats.updateCandidate(one.id, original, last)
            assertNull(withTimeoutOrNull(480) { events.receive() })
            val changed = core.saveMvuOverrides(first, "regex", "   ")
            assertEquals("regex", requireNotNull(events.receive()).mode)
            assertNull(changed.directiveOverride)
            assertEquals("更新天气", changed.directive)
            core.saveMvuTables(changed, tables("rain"))
            val saved = requireNotNull(events.receive())
            assertEquals("user", saved.state?.source)
            assertEquals(2, saved.version)
            assertEquals(tables("rain"), saved.tables)
            assertEquals(one.id, core.observeMvuLogs(one.id).first().single().chatId)
            core.saveCharacter(card.copy(mvuEnabled = false))
            val disabled = requireNotNull(events.receive())
            assertFalse(disabled.enabled)
            assertEquals(saved.state, disabled.state)
            assertFalse(core.buildContext(one.id).injectedMvu)
            assertNull(core.memory.maybeAutoMaintain(one.id, last.id))
            assertTrue(failure { core.startMvuOnly(disabled) } is StError.Validation)
            core.saveCharacter(card)
            assertTrue(requireNotNull(events.receive()).enabled)
            assertTrue(core.buildContext(one.id).injectedMvu)
            assertEquals(tables("away"), core.getMvu(two.id)!!.tables)
            core.deleteChat(one.id)
            assertNull(events.receive())
        } finally { job.cancelAndJoin() }
    }

    @Test fun sessionOverridesAreVersionedAndKeepUnknownFieldsAndScenarioMemorySeparate() = io {
        val one = core.createChat(card.id)
        val row = db.chats().get(one.id)!!
        db.chats().upsert(row.copy(overridesJson = JsonObject(Jsonx.decode<JsonObject>(row.overridesJson) +
            ("future" to JsonPrimitive(true))).toString()))
        val before = core.loadMvuPanel(one.id)
        val custom = core.saveMvuOverrides(before, "regex", "  仅更新风向  ")
        assertEquals("仅更新风向", custom.directive)
        assertEquals(JsonPrimitive(true), Jsonx.decode<JsonObject>(db.chats().get(one.id)!!.overridesJson)["future"])
        assertTrue(failure { core.saveMvuOverrides(before, null, null) } is StError.Conflict)
        assertTrue(failure { core.saveMvuOverrides(custom, "invalid", null) } is StError.Validation)
        val followed = core.saveMvuOverrides(custom, null, null)
        assertEquals("directive", followed.mode)
        assertEquals("更新天气", followed.directive)
        val story = core.createScenario(card.id, "北岸", "memo")
        core.mountScenario(one.id, story.id)
        val edited = core.saveMvuTables(followed, tables("storm"))
        assertTrue(failure { core.saveMvuTables(followed, tables("late")) } is StError.Conflict)
        assertTrue(failure { core.saveMvu(edited.state!!, null) } is StError.Conflict)
        assertEquals(story, core.getScenario(story.id))
        core.mountScenario(one.id, null)
        assertEquals(edited.state, core.getMvu(one.id))
        val fork = core.forkChat(one.id, core.chats.selectedMessages(one.id).last().candidate.id)
        assertTrue(core.loadMvuPanel(fork.id).branched)
        assertNull(core.getMvu(fork.id))
        core.saveMvuTables(core.loadMvuPanel(fork.id), tables("fork"))
        val branch = core.branchChat(one.id)
        assertTrue(core.loadMvuPanel(branch.id).branched)
        assertEquals(edited.tables, core.getMvu(branch.id)!!.tables)
        core.saveMvuTables(core.loadMvuPanel(branch.id), tables("branch"))
        assertEquals(tables("fork"), core.getMvu(fork.id)!!.tables)
        assertEquals(tables("storm"), core.getMvu(one.id)!!.tables)
    }

    @Test fun groupSwitchUsesItsOwnTemplateRegardlessOfCurrentSpeaker() = io {
        core.saveCharacter(card.copy(mvuEnabled = false))
        val anchor = card.copy(id = "anchor", name = "锚点", initialStateTablesJson = Jsonx.encode(tables("anchor")))
        val template = card.copy(id = "template", name = "模板", mvuDirective = "模板指令", mvuMode = "regex")
        core.saveCharacter(anchor)
        core.saveCharacter(template)
        val group = core.createChat(card.id, isGroup = true, memberIds = listOf(card.id, anchor.id, template.id),
            groupMvuPreset = "fork_session", groupMvuPresetCharacterId = anchor.id)
        val current = group.copy(overrides = group.overrides.copy(groupMvuTemplateCharacterId = template.id,
            mvuDirective = null, mvuMode = null))
        core.chats.saveSession(current)
        val panel = core.loadMvuPanel(group.id)
        assertTrue(panel.enabled)
        assertEquals(anchor.id, panel.anchorId)
        assertEquals(template.id, panel.templateId)
        assertEquals("模板指令", panel.directive)
        assertEquals("regex", panel.mode)
        assertEquals(tables("anchor"), panel.tables)
        assertTrue(core.buildContext(group.id, card.id).injectedMvu)
        assertTrue(core.buildContext(group.id, template.id).injectedMvu)
        core.chats.saveSession(current.copy(overrides = current.overrides.copy(groupMvuEnabled = false)))
        assertFalse(core.buildContext(group.id, anchor.id).injectedMvu)
        assertTrue(failure { core.saveMvuTables(panel, tables("late")) } is StError.Conflict)
        assertEquals(panel.tables, core.getMvu(group.id)!!.tables)
        core.chats.saveSession(current.copy(overrides = current.overrides.copy(groupMvuTemplateCharacterId = "other")))
        assertTrue(failure { core.loadMvuPanel(group.id) } is StError.Conflict)
    }

    @Test fun mixedSourceGroupsAllowSpeakersButNeverCopyForeignTemplates() = io {
        val guest = card.copy(id = "guest", name = "访客", sourceNamespace = "desktop:guest",
            initialStateTablesJson = Jsonx.encode(tables("foreign")))
        core.content.saveCharacter(guest)
        val ids = listOf(card.id, guest.id)
        assertTrue(failure {
            core.createChat(card.id, isGroup = true, memberIds = ids, groupMvuPreset = "fork_session",
                groupMvuPresetCharacterId = guest.id)
        } is StError.Validation)
        assertTrue(core.chats.listSessions().isEmpty())
        val setup = GroupSetup("访客", ids, anchorId = guest.id, templateId = guest.id)
        val off = core.saveGroup(setup)
        assertFalse(core.buildContext(off.id, guest.id).injectedMvu)
        assertNull(core.getMvu(off.id))
        assertTrue(failure { core.saveGroup(setup.copy(mvu = true, templateId = card.id), off) } is StError.Validation)
        assertTrue(failure { core.saveGroup(setup.copy(mvu = true, anchorId = card.id), off) } is StError.Validation)
        val active = core.saveGroup(setup.copy(mvu = true, anchorId = card.id, templateId = card.id))
        val context = core.buildContext(active.id, guest.id)
        assertTrue(context.injectedMvu)
        assertTrue(context.messages.any { "sunny" in it.content })
        assertTrue(context.messages.none { "foreign" in it.content })
    }

    @Test fun modelChoiceFollowsLocalGlobalAndNeverChangesAnImportedSource() = io {
        val chat = connected()
        core.saveSettingsJson("""{"keep":true,"llm":{"defaultModel":"fake-think"}}""")
        val first = core.loadMvuPanel(chat.id)
        assertEquals("测试连接", first.presetName)
        assertEquals("fake-think", first.model)
        val changed = core.saveMvuProvider(first, " fake-fast ")
        assertEquals("fake-fast", changed.model)
        assertEquals("fake-fast", changed.modelOverride)
        assertTrue(failure { core.saveMvuProvider(first, null) } is StError.Conflict)
        assertTrue(failure { core.startMvuOnly(first) } is StError.Conflict)
        assertTrue(failure { core.saveMvuProvider(changed, "model\nbad") } is StError.Validation)
        val cleared = core.saveMvuProvider(changed, null)
        assertNull(cleared.modelOverride)
        assertEquals("fake-think", cleared.model)
        val settings = core.getSettingsJson()
        assertEquals(JsonPrimitive(true), Jsonx.decode<JsonObject>(settings!!)["keep"])
        val imported = card.copy(id = "imported", sourceNamespace = "desktop:demo")
        core.content.saveCharacter(imported)
        val origin = chat.copy(id = "source", characterId = imported.id, sourceNamespace = imported.sourceNamespace)
        core.chats.saveSession(origin)
        val remote = core.loadMvuPanel(origin.id)
        assertTrue(failure { core.saveMvuProvider(remote, "other") } is StError.Validation)
        assertEquals(settings, core.getSettingsJson())
        assertTrue(fake.requests.isEmpty())
    }

    @Test fun importedChatsLinkedToNativeCardsCanReadButNeverInheritOrUpdate() = io {
        val one = core.createChat(card.id)
        val imported = one.copy(sourceNamespace = "desktop:example")
        core.chats.saveSession(imported)
        val view = core.loadMvuPanel(one.id)
        assertTrue(view.readOnly)
        assertFalse(view.enabled)
        assertEquals(tables("sunny"), view.tables)
        assertNull(view.inheritedDirective)
        assertNull(view.directive)
        assertNull(core.observeMvuStrip(one.id).first())
        assertFalse(core.buildContext(one.id).injectedMvu)
        assertNull(core.memory.maybeAutoMaintain(one.id, core.chats.selectedMessages(one.id).last().candidate.id))
        assertTrue(failure { core.saveMvuTables(view, tables("changed")) } is StError.Validation)
        assertTrue(failure { core.saveMvuOverrides(view, "directive", "changed") } is StError.Validation)
        assertTrue(failure { core.saveMvu(view.state!!, view.version) } is StError.Validation)
        core.content.saveCharacter(card.copy(sourceNamespace = "desktop:other"))
        assertTrue(failure { core.loadMvuPanel(one.id) } is StError.Conflict)
        assertEquals(view.state, core.getMvu(one.id))
    }

    @Test fun stripFollowsTheFirstTableAndSwitchWithoutResolvingAProvider() = io {
        val chat = core.createChat(card.id)
        val events = Channel<MvuStripSnapshot?>(Channel.UNLIMITED)
        val job = launch { core.observeMvuStrip(chat.id).collect { events.send(it) } }
        try {
            val initial = requireNotNull(events.receive())
            assertEquals(1, initial.version)
            core.saveMvuTables(core.loadMvuPanel(chat.id), tables("first") + tables("second").single().copy(name = "other"))
            assertEquals(tables("first"), requireNotNull(events.receive()).tables)
            core.saveCharacter(card.copy(mvuEnabled = false))
            assertNull(events.receive())
            core.saveCharacter(card)
            assertEquals(2, requireNotNull(events.receive()).version)
        } finally { job.cancelAndJoin() }
    }

    @Test fun confirmedUpdateOffersOnlyStateToolsAndNeverTouchesGraph() = drive {
        val chat = connected()
        val graph = core.saveKg(KnowledgeGraph(chat.id), 0)
        scriptCell()
        val task = finish(core.startMvuOnly(core.loadMvuPanel(chat.id)))
        assertEquals(task.errorMessage, TaskStatus.SUCCEEDED, task.status)
        assertEquals(2, fake.requests.size)
        for (request in fake.requests) {
            val tools = request.body.getJSONArray("tools").toString()
            assertTrue(tools.contains("mvu_set_cell"))
            assertFalse(tools.contains("kg_"))
        }
        assertEquals(graph, core.getKg(chat.id))
        assertEquals(tables("rain"), core.getMvu(chat.id)!!.tables)
        val progress = core.getStateMaintenance(task.id).progress
        assertFalse(progress.maintainKg)
        assertNull(progress.appliedKgVersion)
        assertTrue(core.listMvuLogs(chat.id).any { it.eventType == "succeeded" })
    }

    @Test fun concurrentEditRejectsDraftAndStopKeepsOriginalState() = drive {
        val chat = connected()
        val before = core.loadMvuPanel(chat.id)
        fake.charsPerSecond = 100.0
        scriptCell()
        val update = core.startMvuOnly(before)
        while (fake.requests.size < 2) delay(10)
        val manual = core.saveMvuTables(before, tables("manual"))
        assertEquals(TaskStatus.FAILED, finish(update).status)
        assertNull(core.getStateMaintenance(update.id).progress.appliedMvuVersion)
        assertEquals(manual.state, core.getMvu(chat.id))
        val slow = core.saveMvuProvider(manual, "fake-hang")
        val next = core.startMvuOnly(slow)
        while (fake.requests.size < 3) delay(10)
        assertTrue(core.loadMvuPanel(chat.id).running)
        core.stopTask(next.id)
        assertEquals(TaskStatus.STOPPED, finish(next).status)
        assertEquals(manual.state, core.getMvu(chat.id))
        assertFalse(core.loadMvuPanel(chat.id).running)
    }

    @Test fun confirmedScanRejectsWrongOrChangedInputsAndDistinguishesReusedResults() = io {
        val chat = core.createChat(card.id)
        val other = core.createChat(card.id)
        val before = core.loadMvuPanel(chat.id)
        val panel = core.saveMvuOverrides(before, "regex", null)
        val initial = core.loadContentRegex(ContentRegexScope.SESSION, chat.id)
        val wrong = core.loadContentRegex(ContentRegexScope.SESSION, other.id)
        val draft = ContentRegexRule("sample", pattern = "打开窗", action = "extract", skipOpeningMessage = false)
        val rules = core.saveContentRegex(initial, ContentRegexEdit(listOf(draft)))
        assertTrue(failure { core.scanContentRegex(panel, wrong) } is StError.Conflict)
        assertTrue(failure { core.scanContentRegex(before, rules) } is StError.Conflict)
        assertTrue(failure { core.scanContentRegex(panel, initial) } is StError.Conflict)
        assertTrue(core.listContentRegexRecords(chat.id).isEmpty())
        val scanned = core.scanContentRegex(panel, rules)
        assertEquals(setOf(scanned.records.single().messageId), scanned.writtenIds)
        val repeated = core.scanContentRegex(panel, rules)
        assertEquals(scanned.records, repeated.records)
        assertTrue(repeated.writtenIds.isEmpty())
        assertEquals(1, core.pendingContentRegex(chat.id).size)
        assertTrue(core.pendingContentRegex(other.id).isEmpty())
    }

    @Test fun explicitHistoryCoversAnOpeningWhenTheRuleAllowsIt() = drive {
        val chat = connected()
        core.saveSessionContentRegexRules(chat.id, listOf(ContentRegexRule("weather", pattern = "打开窗",
            action = "extract", skipOpeningMessage = false)), emptyList())
        core.saveMvuOverrides(core.loadMvuPanel(chat.id), "regex", null)
        core.scanContentRegex(chat.id)
        assertEquals(1, core.pendingContentRegex(chat.id).size)
        scriptCell()
        val task = finish(core.startStateHistoryRebuild(chat.id, includeKg = false))
        assertEquals(task.errorMessage, TaskStatus.SUCCEEDED, task.status)
        assertEquals(tables("rain"), core.getMvu(chat.id)!!.tables)
        assertTrue(core.pendingContentRegex(chat.id).isEmpty())
        assertNull(core.getKg(chat.id))
        assertEquals(1, core.getStateMaintenance(task.id).progress.historyExtractionCount)
    }
}
