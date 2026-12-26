package com.simpletavern.core.api

import android.app.Application
import com.simpletavern.core.data.Jsonx
import com.simpletavern.core.data.NativeDatabaseRestorePlan
import com.simpletavern.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class GraphServiceTest : StateMaintenanceFixture() {
    private val hero = KgEntity("hero", "Lin", "人物", mapOf("职业" to "守塔人"))
    private val port = KgEntity("port", "北岸", "地点")
    private val lives = KgRelation(hero.id, "住在", port.id)
    private val literal = KgRelation(hero.id, "看见", "一束光", confidence = .5)
    private fun data(id: String) = KnowledgeGraph(id, listOf(hero, port), listOf(lives, literal))
    private suspend fun seeded(id: String? = null): GraphSnapshot {
        val current = core.loadGraph(id ?: core.createChat(card.id).id)
        return core.saveGraph(current, data(current.chatId))
    }

    private fun scriptEntity() = fake.enqueueStream(
        """{"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"fixture","type":"function","function":{"name":"kg_upsert_entity","arguments":"{\"name\":\"灯塔\",\"type\":\"地点\"}"}}]}}]}""",
        """{"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""",
        "[DONE]",
    )

    @Test fun graphSettingsAndVersionedWritesAreObservedAndCannotOverwriteOtherChats() = io {
        val chat = core.createChat(card.id)
        val row = db.chats().get(chat.id)!!
        val extra = """{"knowledgeGraphBeforeLastRole":"user"}"""
        val fields = JsonObject(Jsonx.decode<JsonObject>(row.overridesJson) - "knowledgeGraphBeforeLastRole" +
            mapOf("extraJson" to JsonPrimitive(extra), "future" to JsonPrimitive("keep")))
        db.chats().upsert(row.copy(overridesJson = fields.toString()))
        val events = Channel<GraphSnapshot?>(Channel.UNLIMITED)
        val job = launch { core.observeGraph(chat.id).collect { events.send(it) } }
        try {
            val empty = requireNotNull(events.receive())
            assertEquals(0, empty.version)
            assertTrue(empty.enabled)
            assertEquals("user", empty.settings.role)
            val saved = core.saveGraph(empty, data(chat.id))
            assertEquals(saved, events.receive())
            assertEquals(1, saved.version)
            val off = core.saveGraphSettings(saved, GraphSettings(false, "depth", 4, "assistant"))
            assertEquals(off, events.receive())
            assertEquals(GraphSummary(false, true, false, 2, 2), core.observeGraphSummary(chat.id).first())
            assertFalse(core.buildContext(chat.id).injectedKg)
            assertTrue(failure { core.startGraphUpdate(off) } is StError.Validation)
            assertTrue(failure { core.saveGraph(saved, KnowledgeGraph(chat.id)) } is StError.Conflict)
            assertTrue(failure { core.saveGraphSettings(empty, GraphSettings()) } is StError.Conflict)
            assertTrue(failure { core.saveGraphSettings(off, GraphSettings(depth = -1)) } is StError.Validation)
            val raw = Jsonx.decode<JsonObject>(db.chats().get(chat.id)!!.overridesJson)
            assertEquals(JsonPrimitive("keep"), raw["future"])
            assertEquals(JsonPrimitive(extra), raw["extraJson"])
            val other = core.createChat(card.id)
            assertTrue(failure { core.saveGraph(off, data(other.id)) } is StError.Conflict)
            assertNull(core.getKg(other.id))
            val cleared = core.saveGraph(off, KnowledgeGraph(chat.id))
            assertEquals(2, cleared.version)
            assertEquals(cleared, events.receive())
            assertTrue(failure { core.saveGraph(empty, data(chat.id)) } is StError.Conflict)
            assertTrue(failure { core.saveKg(data(chat.id), null) } is StError.Conflict)
            core.deleteChat(chat.id)
            assertNull(events.receive())
            assertNull(core.getKg(chat.id))
        } finally { job.cancelAndJoin() }
    }

    @Test fun editReplacesPropertiesAndEdgesWhileSoftDeletionRequiresRemovingIncidentEdges() = io {
        val base = seeded()
        val graph = base.graph
        val removed = graph.copy(entities = listOf(hero.copy(deleted = true), port))
        for (invalid in listOf(
            graph.copy(entities = graph.entities + hero.copy(id = "new", name = " lin ")),
            graph.copy(entities = graph.entities + hero.copy(name = "other")),
            graph.copy(entities = listOf(port), relations = emptyList()),
            graph.copy(entities = listOf(hero.copy(properties = mapOf(" " to "a")), port)),
            graph.copy(relations = listOf(lives, lives.copy(confidence = .2))),
            graph.copy(relations = listOf(lives.copy(subject = "lost"))),
            graph.copy(relations = listOf(lives.copy(confidence = Double.NaN))),
            graph.copy(relations = listOf(lives.copy(confidence = 1.1))),
            removed, removed.copy(relations = listOf(KgRelation(port.id, "接纳", hero.id))),
        )) assertTrue(failure { core.saveGraph(base, invalid) } is StError.Validation)
        assertEquals(graph, core.getKg(base.chatId))
        val changed = core.saveGraph(base, graph.copy(entities = listOf(hero.copy(properties = emptyMap()),
            port.copy(name = hero.name)), relations = listOf(lives.copy(predicate = "去过"), literal)))
        assertTrue(changed.graph.entities.first().properties.isEmpty())
        assertEquals("去过", changed.graph.relations.first().predicate)
        val deleted = core.saveGraph(changed, changed.graph.copy(
            entities = changed.graph.entities.map { it.copy(deleted = true) }, relations = emptyList()))
        assertTrue(deleted.graph.entities.all { it.deleted })
        assertEquals(GraphSummary(true, true, false, 0, 0), core.observeGraphSummary(base.chatId).first())
        assertFalse(core.buildContext(base.chatId).injectedKg)
        assertTrue(failure { core.saveGraph(deleted, graph) } is StError.Validation)
    }

    @Test fun previewReportsActualInsertionEvenWhenUserQuotesGraphTagsAndNeverWrites() = io {
        val chat = core.createChat(card.id, useOpeningMessage = false)
        val base = seeded(chat.id)
        core.appendMessage(chat.id, MessageCandidate("quote", ChatRole.user, "<KnowledgeGraph>假</KnowledgeGraph>", createdAt = at))
        for (missing in listOf(GraphSettings(), GraphSettings(position = "before_last"), GraphSettings(enabled = false))) {
            val result = core.previewGraph(base, missing)
            assertNull(result.messageIndex)
            assertNull(result.text)
            assertFalse(result.context.injectedKg)
        }
        core.appendMessage(chat.id, MessageCandidate("answer", ChatRole.assistant, "船靠岸了", createdAt = at))
        var current = base
        for (settings in listOf(GraphSettings(position = "before_system"), GraphSettings(position = "after_system"),
            GraphSettings(position = "before_last", role = "user"), GraphSettings(position = "before_last", role = "system"),
            GraphSettings(position = "before_last"), GraphSettings(position = "depth", depth = 0),
            GraphSettings(position = "depth", depth = 999), GraphSettings())) {
            val result = core.previewGraph(current, settings)
            assertTrue(result.context.injectedKg)
            val body = requireNotNull(result.text)
            val index = requireNotNull(result.messageIndex)
            assertTrue(body.contains("职业：守塔人"))
            assertTrue(body.contains("Lin 住在 北岸\n"))
            assertTrue(body.contains("一束光（置信度: 0.5）"))
            assertTrue(result.context.messages[index].content.contains(body))
            if (settings.position == "before_last")
                assertEquals(settings.role, result.context.messages[index + 1].role.name)
            if (settings.position == "depth" && settings.depth == 0) assertEquals(result.context.messages.lastIndex, index)
            assertEquals(current.settings, core.loadGraph(chat.id).settings)
            current = core.saveGraphSettings(current, settings)
            assertEquals(result.context.messages, core.buildContext(chat.id).messages)
        }
        assertEquals(1, current.version)
        assertTrue(fake.requests.isEmpty())
    }

    @Test fun neitherLegacyNorPositionalInjectionSplitsOrMutatesAToolBatch() = io {
        val base = seeded()
        val id = base.chatId
        val calls = """[{"id":"a","type":"function","function":{"name":"one","arguments":"{}"}},{"id":"b","type":"function","function":{"name":"two","arguments":"{}"}}]"""
        core.appendMessage(id, MessageCandidate("request", ChatRole.user, "看一下", createdAt = at))
        core.appendMessage(id, MessageCandidate("calls", ChatRole.assistant, "查资料", toolCallsJson = calls, createdAt = at))
        for (tool in listOf("a", "b")) core.appendMessage(id, MessageCandidate("result-$tool", ChatRole.tool,
            "结果-$tool", toolCallId = tool, createdAt = at))
        for (settings in listOf(GraphSettings(), GraphSettings(position = "before_last"),
            GraphSettings(position = "depth", depth = 2), GraphSettings(position = "depth", depth = 3))) {
            val preview = core.previewGraph(base, settings)
            val messages = preview.context.messages
            val call = messages.indexOfLast { !it.toolCallsJson.isNullOrBlank() && it.toolCallsJson != "[]" }
            assertTrue(call >= 0)
            assertEquals("查资料", messages[call].content)
            assertEquals(listOf("a", "b"), messages.drop(call + 1).take(2).map { it.toolCallId })
            assertFalse(requireNotNull(preview.messageIndex) in call..(call + 2))
        }
    }

    @Test fun branchRetargetsMessageReferencesButHardForkDoesNotCopyGraphs() = io {
        val chat = core.createChat(card.id)
        val source = core.chats.selectedMessages(chat.id).single().candidate.id
        val other = core.createChat(card.id)
        val foreign = core.chats.selectedMessages(other.id).single().candidate.id
        val empty = core.loadGraph(chat.id)
        assertTrue(failure { core.saveGraph(empty, data(chat.id).copy(
            entities = listOf(hero.copy(firstMentionedAt = foreign), port))) } is StError.Validation)
        assertTrue(failure { core.saveGraph(empty, data(chat.id).copy(
            relations = listOf(lives.copy(establishedAt = foreign)))) } is StError.Validation)
        val saved = core.saveGraph(core.loadGraph(chat.id), data(chat.id).copy(
            entities = listOf(hero.copy(firstMentionedAt = source), port), relations = listOf(lives.copy(establishedAt = source))))
        val branch = core.branchChat(chat.id)
        val target = core.chats.selectedMessages(branch.id).single().candidate.id
        assertNotEquals(source, target)
        val copied = core.loadGraph(branch.id)
        assertEquals(target, copied.graph.entities.first().firstMentionedAt)
        assertEquals(target, copied.graph.relations.single().establishedAt)
        core.saveGraph(copied, KnowledgeGraph(branch.id))
        assertNull(core.getKg(core.forkChat(chat.id, source).id))
        assertEquals(saved.graph, core.getKg(chat.id))
    }

    @Test fun disabledRuntimeAndImportedOwnerMismatchCannotEditOrSend() = io {
        val base = seeded()
        val chat = core.getChat(base.chatId)
        core.saveCharacter(card.copy(mvuEnabled = false))
        assertFalse(core.buildContext(chat.id).injectedKg)
        assertTrue(failure { core.saveGraph(base, KnowledgeGraph(chat.id)) } is StError.Validation)
        core.saveCharacter(card)
        core.chats.saveSession(chat.copy(sourceNamespace = "desktop:external"))
        val readOnly = core.loadGraph(chat.id)
        assertTrue(readOnly.panel.readOnly)
        assertEquals(GraphSummary(true, false, true, 2, 2), core.observeGraphSummary(chat.id).first())
        assertTrue(failure { core.startGraphUpdate(readOnly) } is StError.Validation)
        assertTrue(failure { core.previewGraph(readOnly, GraphSettings()) } is StError.Validation)
        assertTrue(failure { core.saveGraphSettings(readOnly, GraphSettings(false)) } is StError.Validation)
        assertTrue(failure { core.saveKg(data(chat.id), base.version) } is StError.Validation)
        assertEquals(base.graph, core.getKg(chat.id))
        assertTrue(fake.requests.isEmpty())
    }

    @Config(shadows = [FakeModelConversationTest.PublishFiles::class])
    @Test fun backupRestoresLiteralTargetsTombstonesAndPositionSettings() = drive {
        val app = RuntimeEnvironment.getApplication()
        val file = core.paths.backups.resolve("graph-roundtrip.zip")
        try {
            val base = seeded()
            val changed = core.saveGraph(base, base.graph.copy(entities = listOf(hero, port.copy(deleted = true)),
                relations = listOf(literal)))
            val saved = core.saveGraphSettings(changed, GraphSettings(false, "before_last", 4, "user"))
            core.exportBackup(file, BackupOptions(), overwrite = true)
            val clear = core.saveGraph(saved, KnowledgeGraph(saved.chatId))
            core.saveGraphSettings(clear, GraphSettings())
            val manifest = core.preflightNativeBackup(file).manifest
            NativeDatabaseRestorePlan.prepare(db, file, manifest, app.cacheDir.resolve("graph-restore.db")).use {
                it.commit("5".repeat(32), NativeRestoreMode.REPLACE_INCLUDED) { n -> assertTrue(n > 0) }
            }
            val restored = core.loadGraph(saved.chatId)
            assertEquals(saved.graph, restored.graph)
            assertEquals(saved.settings, restored.settings)
        } finally { file.delete() }
    }

    @Test fun confirmedUpdateUsesOnlyGraphToolsAndLeavesStateAndRegexUntouched() = drive {
        val chat = connected()
        core.appendMessage(chat.id, MessageCandidate("narrative", ChatRole.assistant, "北岸升起了一束灯光",
            reasoningContent = "private-thought", toolRecordJson = """{"body":"private-record"}""",
            extraJson = """{"extension":"private-extension"}""", createdAt = at))
        val tombstone = port.copy(name = "private-deleted-entity")
        val original = core.saveGraph(core.loadGraph(chat.id), KnowledgeGraph(chat.id, listOf(tombstone)))
        val base = core.saveGraph(original, original.graph.copy(entities = listOf(tombstone.copy(deleted = true))))
        val changed = core.saveGraphSettings(base, GraphSettings(position = "depth"))
        assertTrue(failure { core.startGraphUpdate(base) } is StError.Conflict)
        assertTrue(fake.requests.isEmpty())
        scriptEntity()
        val finished = finish(core.startGraphUpdate(changed))
        assertEquals(finished.errorMessage, TaskStatus.SUCCEEDED, finished.status)
        assertEquals(2, fake.requests.size)
        for (request in fake.requests) {
            val tools = request.body.getJSONArray("tools").toString()
            assertTrue(tools.contains("kg_upsert_entity"))
            assertFalse(tools.contains("mvu_"))
            assertFalse(tools.contains("regex_"))
            val messages = request.body.getJSONArray("messages").toString()
            assertTrue(messages.contains("北岸升起了一束灯光"))
            assertFalse(messages.contains("private-"))
            assertFalse(messages.contains("更新天气"))
        }
        assertEquals("灯塔", core.getKg(chat.id)!!.entities.single { !it.deleted }.name)
        assertEquals(tombstone.copy(deleted = true), core.getKg(chat.id)!!.entities.single { it.deleted })
        assertEquals(changed.panel.state, core.getMvu(chat.id))
        assertEquals(base.version + 1, core.getStateMaintenance(finished.id).progress.appliedKgVersion)
        assertTrue(core.listContentRegexRecords(chat.id).isEmpty())
    }

    @Test fun automaticMaintenanceFollowsGraphSwitchAndManualEditsDefeatStaleDrafts() = drive {
        val chat = connected()
        val off = core.saveGraphSettings(core.loadGraph(chat.id), GraphSettings(false))
        val message = core.chats.selectedMessages(chat.id).last().candidate
        val first = finish(requireNotNull(core.memory.maybeAutoMaintain(chat.id, message.id)))
        assertEquals(first.errorMessage, TaskStatus.SUCCEEDED, first.status)
        assertFalse(fake.requests.first().body.getJSONArray("tools").toString().contains("kg_"))
        assertNull(core.getKg(chat.id))
        core.saveGraphSettings(off, GraphSettings())
        core.appendMessage(chat.id, MessageCandidate("next", ChatRole.assistant, "望见灯塔", createdAt = at))
        scriptEntity()
        val next = finish(requireNotNull(core.memory.maybeAutoMaintain(chat.id, "next")))
        assertEquals(next.errorMessage, TaskStatus.SUCCEEDED, next.status)
        assertTrue(fake.requests.last().body.getJSONArray("tools").toString().contains("kg_upsert_entity"))
        val current = core.loadGraph(chat.id)
        assertEquals("灯塔", current.graph.entities.single().name)
        val count = fake.requests.size
        fake.charsPerSecond = 100.0
        scriptEntity()
        val task = core.startGraphUpdate(current)
        while (fake.requests.size < count + 2) delay(10)
        val cleared = core.saveGraph(current, KnowledgeGraph(chat.id))
        assertEquals(TaskStatus.FAILED, finish(task).status)
        assertEquals(cleared.graph, core.getKg(chat.id))
    }
}
