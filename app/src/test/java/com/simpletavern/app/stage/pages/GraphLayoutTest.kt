package com.simpletavern.app.stage.pages

import com.simpletavern.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class GraphLayoutTest {
    @Test fun liveEndpointsLiteralsSelfLoopsAndReciprocalArcsKeepIdentity() = runBlocking {
        val graph = KnowledgeGraph("c", listOf(
            KgEntity("a", "同名", "人物"), KgEntity("b", "同名", "地点"),
            KgEntity("d", "旧地", "地点", deleted = true),
        ), listOf(
            KgRelation("a", "位于", "b"), KgRelation("b", "属于", "a"), KgRelation("a", "建立", "b"),
            KgRelation("a", "指向", "a"), KgRelation("a", "颜色", "同名"),
            KgRelation("d", "旧", "a"), KgRelation("a", "旧", "d"), KgRelation("未找到", "旧", "a"),
        ))
        val layout = networkLayout(graph, "a", false)
        assertEquals(2, layout.entities)
        assertEquals(5, layout.relations)
        assertEquals(1, layout.vertices.count { it.id == null && it.type == "文字" })
        assertEquals(2, layout.links.count { it.reverse })
        assertEquals(2, layout.links.single { it.label == "位于" }.count)
        assertEquals(1, layout.links.count { it.from == it.to })
        assertFalse(layout.limited)
    }

    @Test fun everySlotHasRoomForItsLabelIncludingDisconnectedComponents() = runBlocking {
        for (size in 1..25) for (wide in listOf(false, true)) {
            val graph = KnowledgeGraph("c", List(size) { KgEntity("$it", "$it", "人物") })
            val layout = networkLayout(graph, null, wide)
            assertEquals(size, layout.entities)
            layout.vertices.forEachIndexed { index, a ->
                for (b in layout.vertices.take(index)) {
                    assertTrue(kotlin.math.abs(a.x - b.x) * 131 > 86 || kotlin.math.abs(a.y - b.y) * 97 > 48)
                }
            }
        }
    }

    @Test fun boundedNeighbourhoodRetainsSelectionAndPointsToVisibleVertices() = runBlocking {
        val graph = KnowledgeGraph("c", List(10_000) { KgEntity("$it", "$it", "人物") },
            List(9999) { KgRelation("0", "关联", "${it + 1}") })
        val layout = networkLayout(graph, "9999", false)
        assertTrue(layout.limited)
        assertEquals(10_000, layout.totalEntities)
        assertEquals(9999, layout.totalRelations)
        assertEquals("9999", layout.vertices.first().id)
        assertEquals("0", layout.vertices[1].id)
        assertTrue(layout.vertices.size <= 25 && layout.links.size <= 36)
        assertTrue(layout.links.all { it.from in layout.vertices.indices && it.to in layout.vertices.indices })
        assertTrue(layout.links.any { it.from == 1 && it.to == 0 })
    }
}
