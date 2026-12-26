package com.simpletavern.app.stage.pages

import com.simpletavern.core.model.KnowledgeGraph
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class NetworkVertex(val id: String?, val name: String, val type: String, val x: Float, val y: Float)
internal data class NetworkLink(val from: Int, val to: Int, val label: String, val count: Int, val reverse: Boolean)
internal data class NetworkLayout(
    val vertices: List<NetworkVertex>, val links: List<NetworkLink>, val totalEntities: Int, val totalRelations: Int,
) {
    val entities = vertices.count { it.id != null }
    val relations = links.sumOf { it.count }
    val limited = entities < totalEntities || relations < totalRelations
}

private const val MAX_VERTICES = 25
private const val MAX_LINKS = 36

/**
 * Stable, concentric slots in units of one column and row. The inner ring leaves room for
 * predicates on phones. Larger neighbourhoods extend outside it and can be panned into view.
 */
private fun slots(size: Int, wide: Boolean): List<Pair<Float, Float>> {
    val center = 0f to 0f
    if (size <= 1) return listOf(center)
    if (size == 2) return if (wide) listOf(-.7f to 0f, .7f to 0f) else listOf(0f to -.76f, 0f to .76f)
    if (size == 3) return listOf(0f to -.78f, -.75f to .78f, .75f to .78f)
    if (size == 4) return listOf(center, 0f to -1f, 1f to .9f, -1f to .9f)
    if (size == 5) return listOf(center, -.93f to -.93f, .93f to -.93f, .93f to .93f, -.93f to .93f)
    // Five neighbours: leave the radial lane opposite the upper hub free. Its incoming edges
    // can then pass to either side of the selected entity without crossing its label.
    if (size == 6) return listOf(center, 0f to -1.15f, 1f to -.37f, 1f to 1.12f,
        -1f to -.37f, -1f to 1.12f)
    if (size == 7) return listOf(center, 0f to -1.17f, 1f to -.56f, 1f to .56f, 0f to 1.17f,
        -1f to .56f, -1f to -.56f)
    return buildList {
        add(center)
        for (r in 1..2) {
            val d = r.toFloat()
            for (i in -r until r) add(i.toFloat() to -d)
            for (i in -r until r) add(d to i.toFloat())
            for (i in r downTo 1-r) add(i.toFloat() to d)
            for (i in r downTo 1-r) add(-d to i.toFloat())
        }
    }
}

/** IDs are never manufactured from labels. A literal gets its own vertex, even when its
 * spelling matches an entity name. Deleted references and dangling subjects are not edges. */
internal suspend fun networkLayout(graph: KnowledgeGraph, focus: String?, wide: Boolean): NetworkLayout {
    val context = currentCoroutineContext()
    val all = graph.entities.associateBy { it.id }
    val active = all.filterValues { !it.deleted }
    if (active.isEmpty()) return NetworkLayout(emptyList(), emptyList(), 0, 0)
    val neighbours = mutableMapOf<String, MutableList<Int>>()
    var valid = 0
    graph.relations.forEachIndexed { index, link ->
        if (index % 256 == 0) context.ensureActive()
        if (link.subject !in active || link.`object`.isBlank() || all[link.`object`]?.deleted == true) return@forEachIndexed
        valid++
        neighbours.getOrPut(link.subject) { mutableListOf() }.add(index)
        if (link.`object` in active && link.`object` != link.subject)
            neighbours.getOrPut(link.`object`) { mutableListOf() }.add(index)
    }
    val root = focus?.takeIf { it in active } ?: active.keys.maxBy { neighbours[it]?.size ?: 0 }
    val points = mutableListOf<NetworkVertex>()
    val ids = mutableMapOf<String, Int>()
    val literals = mutableMapOf<Int, Int>()
    fun add(id: String) {
        if (id in ids || points.size >= MAX_VERTICES) return
        val entity = active.getValue(id)
        ids[id] = points.size
        points += NetworkVertex(id, entity.name, entity.type, 0f, 0f)
    }
    add(root)
    var cursor = 0
    val remaining = active.keys.iterator()
    while (points.size < MAX_VERTICES) {
        if (cursor >= points.size) {
            if (!remaining.hasNext()) break
            add(remaining.next())
            continue
        }
        val id = points[cursor++].id ?: continue
        for (i in neighbours[id].orEmpty()) {
            if (points.size >= MAX_VERTICES) break
            val link = graph.relations[i]
            val other = if (link.subject == id) link.`object` else link.subject
            if (other in active) add(other) else {
                literals[i] = points.size
                points += NetworkVertex(null, other, "文字", 0f, 0f)
            }
        }
    }
    val edges = linkedMapOf<Pair<Int, Int>, NetworkLink>()
    for ((id, from) in ids) {
        for (i in neighbours[id].orEmpty()) {
            if (i % 256 == 0) context.ensureActive()
            val link = graph.relations[i]
            if (link.subject != id) continue
            val to = ids[link.`object`] ?: literals[i] ?: continue
            val key = from to to
            val previous = edges[key]
            if (previous != null) edges[key] = previous.copy(count = previous.count + 1)
            else edges[key] = NetworkLink(from, to, link.predicate, 1, false)
        }
    }
    val links = edges.values.sortedBy { it.from != 0 && it.to != 0 }.take(MAX_LINKS).map {
        it.copy(reverse = it.from != it.to && edges.containsKey(it.to to it.from))
    }
    val slots = slots(points.size, wide)
    return NetworkLayout(points.mapIndexed { i, point ->
        point.copy(x = slots[i].first, y = slots[i].second)
    }, links, active.size, valid)
}
