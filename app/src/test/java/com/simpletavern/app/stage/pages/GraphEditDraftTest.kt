package com.simpletavern.app.stage.pages

import com.simpletavern.core.model.*
import org.junit.Assert.*
import org.junit.Test

class GraphEditDraftTest {
    private val captain = KgEntity("p", "青岚", "人物", mapOf("职务" to "船长", "国籍" to "未知"), "m1")
    private val island = KgEntity("i", "青岚", "地点")
    private val ship = KgEntity("s", "白帆号", "物品")
    private val retired = KgEntity("x", "旧港", "地点", deleted = true)
    private val graph = KnowledgeGraph("chat", listOf(captain, island, ship, retired), listOf(
        KgRelation("p", "出生于", "i", "m3", .7),
        KgRelation("s", "归属", "p", "m4"),
        KgRelation("s", "停靠", "i", "m5"),
        KgRelation("s", "题字", "青岚", "m6"),
        KgRelation("p", "自称", "p", "m7"),
    ), version = 9, updatedAt = "before")

    @Test fun editUsesStableIdsAndRemovesDroppedKeysWithoutChangingMentionOrEdges() {
        val draft = GraphEditDraft(graph, GraphEdit.Entity("p"))
        val role = draft.fields.properties.first()
        draft.update(draft.fields.copy(name = " 小岚 ", properties = listOf(
            role.copy(value = "领航员"),
            GraphProperty(" 记录 ", "12:30\n出港"),
        )))
        val (changed, target) = draft.change()
        assertEquals("p", target)
        assertEquals(captain.copy(name = "小岚", properties = mapOf("职务" to "领航员", "记录" to "12:30\n出港")),
            changed.entities.first())
        assertEquals(graph.entities.drop(1), changed.entities.drop(1))
        assertEquals(graph.relations, changed.relations)
        assertEquals(9, changed.version)
        assertEquals("未知", graph.entities.first().properties["国籍"])
    }

    @Test fun duplicateNameOnlyConflictsInTheSameTypeAndNewEntityGetsAnIdOnce() {
        val draft = GraphEditDraft(graph, GraphEdit.Entity())
        draft.update(draft.fields.copy(name = " 青岚 "))
        assertThrows(StError.Validation::class.java) { draft.change() }
        draft.update(draft.fields.copy(type = "事件"))
        val (next, id) = draft.change()
        assertEquals(id, draft.change().second)
        assertEquals("事件", next.entities.last().type)
        assertNull(next.entities.last().firstMentionedAt)
        assertNotNull(id)
        assertTrue(graph.entities.none { it.id == id })
        draft.update(draft.fields.copy(properties = listOf(GraphProperty("名", "甲"), GraphProperty(" 名", "乙"))))
        assertThrows(IllegalArgumentException::class.java) { draft.change() }
    }

    @Test fun deletionUsesOriginalEntityAndPreviewsIncomingOutgoingAndSelfLoopsExactlyOnce() {
        val draft = GraphEditDraft(graph, GraphEdit.Entity("p"))
        draft.update(draft.fields.copy(name = "临时内容"))
        assertEquals(3, draft.affected.size)
        val (next, target) = draft.change(delete = true)
        assertNull(target)
        assertEquals(captain.copy(deleted = true), next.entities.first())
        assertEquals(listOf(graph.relations[2], graph.relations[3]), next.relations)
        assertEquals("青岚", next.relations.last().`object`)
        assertThrows(IllegalArgumentException::class.java) { GraphEditDraft(next, GraphEdit.Entity("p")).change() }
        assertThrows(IllegalArgumentException::class.java) { GraphEditDraft(next, GraphEdit.Entity("missing")).change(true) }
    }

    @Test fun editingOneTripleReplacesItInPlaceAndKeepsTheOriginalMessage() {
        val draft = GraphEditDraft(graph, GraphEdit.Relation(0))
        draft.pick(GraphPicker.SUBJECT)
        draft.choose("i")
        draft.pick(GraphPicker.OBJECT)
        draft.choose("s")
        draft.update(draft.fields.copy(predicate = " 接纳 ", confidence = "0,35"))
        val (next, id) = draft.change()
        assertEquals("i", id)
        assertEquals(KgRelation("i", "接纳", "s", "m3", .35), next.relations.first())
        assertEquals(graph.relations.drop(1), next.relations.drop(1))
        assertFalse(next.relations.contains(graph.relations.first()))
        val (deleted, selection) = draft.change(delete = true)
        assertEquals("p", selection)
        assertEquals(graph.relations.drop(1), deleted.relations)
        assertThrows(IllegalArgumentException::class.java) { GraphEditDraft(graph, GraphEdit.Relation(-1)).change(true) }
    }

    @Test fun literalsNeverResolveToIdsAndConfidenceMustBeFiniteAndBounded() {
        val draft = GraphEditDraft(graph, GraphEdit.Relation(subjectId = "p"))
        assertTrue(draft.available.none { it.deleted })
        draft.update(draft.fields.copy(predicate = "喜欢", useText = true))
        for (bad in listOf("", " p ", "x")) {
            draft.update(draft.fields.copy(text = bad))
            assertThrows(IllegalArgumentException::class.java) { draft.change() }
        }
        for (bad in listOf("NaN", "Infinity", "1.1", "-1", "")) {
            draft.update(draft.fields.copy(text = "青岚", confidence = bad))
            assertThrows(IllegalArgumentException::class.java) { draft.change() }
        }
        draft.update(draft.fields.copy(confidence = "0"))
        val (next, id) = draft.change()
        assertEquals("p", id)
        assertEquals(KgRelation("p", "喜欢", "青岚", confidence = 0.0), next.relations.last())
        assertTrue(GraphEditDraft(next, GraphEdit.Relation(next.relations.lastIndex)).fields.useText)
        draft.update(draft.fields.copy(predicate = "出生于", useText = false, target = "i"))
        assertThrows(StError.Validation::class.java) { draft.change() }
        draft.update(draft.fields.copy(target = "x"))
        assertThrows(IllegalArgumentException::class.java) { draft.change() }
    }

    @Test fun rotatingDoesNotRebaseAnIndexAcrossAConcurrentChangeOrShareItWithAnotherChat() {
        val sessions = GraphEditSessions()
        val edit = GraphEdit.Relation(1)
        val draft = sessions.open(graph, edit)
        draft.update(draft.fields.copy(predicate = "临时谓语"))
        val later = graph.copy(relations = graph.relations.drop(1), version = 10)
        val restored = sessions.open(later, edit)
        assertSame(draft, restored)
        assertEquals(9, restored.graph.version)
        assertEquals("临时谓语", restored.fields.predicate)
        val foreign = sessions.open(later.copy(chatId = "other"), edit)
        assertFalse(foreign.dirty)
        sessions.release(draft)
        assertSame(foreign, sessions.open(foreign.graph, edit))
        sessions.release(foreign)
        assertNotSame(foreign, sessions.open(foreign.graph, edit))
    }
}
