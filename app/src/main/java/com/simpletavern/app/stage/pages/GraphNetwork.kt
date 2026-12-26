package com.simpletavern.app.stage.pages

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import com.simpletavern.app.stage.ledger.Ledger
import com.simpletavern.core.model.KnowledgeGraph
import kotlinx.coroutines.*
import kotlin.math.*

private class DiagramKey(val graph: KnowledgeGraph) {
    override fun hashCode() = System.identityHashCode(graph)
    override fun equals(other: Any?) = other is DiagramKey && other.graph === graph
}

@Composable
internal fun GraphNetwork(
    graph: KnowledgeGraph, selectedId: String?, onSelect: (String) -> Unit, modifier: Modifier = Modifier,
) {
    var size by remember { mutableStateOf(IntSize.Zero) }
    val wide = size.width > size.height * 1.3f
    val key = DiagramKey(graph)
    var layout by remember(key, wide) { mutableStateOf<NetworkLayout?>(null) }
    LaunchedEffect(key, wide, selectedId) {
        if (layout?.limited == false) return@LaunchedEffect
        layout = withContext(Dispatchers.Default) { networkLayout(graph, selectedId, wide) }
    }
    Box(modifier.fillMaxSize().onSizeChanged { size = it }.background(Ledger.field), contentAlignment = Alignment.Center) {
        val map = layout
        when {
            map == null -> BasicText("正在整理关系…", style = Ledger.note)
            map.vertices.isEmpty() -> BasicText("添加实体后可查看关系图", style = Ledger.note)
            else -> Diagram(map, selectedId, onSelect)
        }
    }
}

private data class Camera(val zoom: Float, val pan: Offset = Offset.Zero)
private data class LabelledNode(
    val data: NetworkVertex, val center: Offset, val color: Color,
    val title: TextLayoutResult, val type: TextLayoutResult,
)
private data class LabelledEdge(val data: NetworkLink, val text: TextLayoutResult)
private data class Inks(val paper: Color, val base: Color, val ink: Color, val muted: Color, val accent: Color,
    val selected: Color, val onSelected: Color)

private fun nodeColor(kind: String, dark: Boolean, colors: Inks, red: Color) = when (kind) {
    "人物" -> colors.accent
    "地点" -> if (dark) Color(0xFF82D7BB) else Color(0xFF186853)
    "势力" -> red
    "物品" -> if (dark) Color(0xFFE3BE7C) else Color(0xFF805812)
    else -> colors.muted
}

@Composable
private fun Diagram(layout: NetworkLayout, selectedId: String?, onSelect: (String) -> Unit) {
    val density = LocalDensity.current
    val px = density.density * density.fontScale.coerceIn(1f, 1.5f)
    val colors = Inks(Ledger.bubble, Ledger.field, Ledger.ink, Ledger.muted, Ledger.accent, Ledger.actionFill, Ledger.onAction)
    val red = Ledger.red
    val dark = Ledger.dark
    val measure = rememberTextMeasurer(cacheSize = 90)
    val selected = layout.vertices.indexOfFirst { it.id != null && it.id == selectedId }
    var view by remember { mutableStateOf(IntSize.Zero) }
    // Stretch the distances, not the text or touch targets. Use the actual drawable bounds,
    // since the parent can put the detail panel below the graph or beside it.
    val aspect = view.height.toFloat() / view.width.coerceAtLeast(1)
    val rowScale = (1f + (aspect - 1.1f) * 1.85f).coerceIn(1f, 2.25f)
    val titleStyle = Ledger.body.copy(lineHeight = TextUnit.Unspecified, fontWeight = FontWeight.Medium)
    val nodes = remember(layout, density, colors, dark, red, measure, rowScale) {
        fun label(raw: String, size: Float, max: Int) = measure.measure(
            raw.take(120).replace('\n', ' ').replace('\r', ' '),
            style = titleStyle.copy(fontSize = (size * px / density.density / density.fontScale).sp),
            constraints = Constraints(maxWidth = (max * px).roundToInt()), maxLines = 1,
            overflow = TextOverflow.Ellipsis, softWrap = false,
        )
        val points = layout.vertices.map {
            LabelledNode(it, Offset(it.x * 131f, it.y * 97f * rowScale) * px, nodeColor(it.type, dark, colors, red),
                label(it.name, 14f, 76), label(it.type, 10.5f, 60))
        }
        val edges = layout.links.map {
            val predicate = if (it.count > 1) it.label.take(3) + " +${it.count - 1}" else it.label
            LabelledEdge(it, label(predicate, 11.5f, 66))
        }
        points to edges
    }
    val points = nodes.first
    val edges = nodes.second
    val geometry = remember(nodes, selected, colors, px) { buildGeometry(points, edges, selected, colors, px) }
    val pick by rememberUpdatedState(onSelect)
    val origin = Offset(view.width / 2f, view.height / 2f)
    val extent = remember(points) {
        Offset(points.maxOf { abs(it.center.x) } + 54f * px, points.maxOf { abs(it.center.y) } + 36f * px)
    }
    val bounds = Offset(min(extent.x, 185f * px), min(extent.y, (114f * rowScale + 36f) * px))
    fun fit(area: Offset) = min(origin.x / area.x, origin.y / area.y).coerceIn(.25f, 1.4f)
    val minimum = min(.6f, fit(extent))
    val initial = Camera(fit(bounds))
    var camera by remember(layout, view, density) { mutableStateOf(initial) }
    val scope = rememberCoroutineScope()
    var moving by remember { mutableStateOf<Job?>(null) }

    fun adjust(focus: Offset, delta: Offset, factor: Float): Camera {
        val zoom = (camera.zoom * factor).coerceIn(minimum, 3.2f)
        val relative = focus - origin
        val offset = relative + delta + (camera.pan - relative) * (zoom / camera.zoom)
        val limit = Offset(max(0f, extent.x - 48f * px), max(0f, extent.y - 34f * px)) * zoom
        return Camera(zoom, Offset(offset.x.coerceIn(-limit.x, limit.x), offset.y.coerceIn(-limit.y, limit.y)))
    }
    fun go(next: Camera) {
        moving?.cancel()
        val previous = camera
        moving = scope.launch {
            animate(0f, 1f, animationSpec = tween(180)) { t, _ ->
                camera = Camera(previous.zoom + (next.zoom - previous.zoom) * t,
                    previous.pan + (next.pan - previous.pan) * t)
            }
        }
    }
    fun focus() {
        val item = points.getOrNull(selected) ?: return
        val zoom = max(1f, initial.zoom)
        go(Camera(zoom, item.center * -zoom))
    }
    LaunchedEffect(selectedId, layout, view, density) {
        moving?.cancel()
        val target = points.getOrNull(selected) ?: return@LaunchedEffect
        val at = target.center * camera.zoom + camera.pan
        if (abs(at.x) + 46 * px * camera.zoom > origin.x || abs(at.y) + 26 * px * camera.zoom > origin.y) focus()
    }

    Column(Modifier.fillMaxSize()) {
        if (layout.limited) BasicText(
            "局部图 · 实体 ${layout.entities}/${layout.totalEntities} · 关系 ${layout.relations}/${layout.totalRelations}",
            style = Ledger.note, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
        )
        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds().onSizeChanged { view = it }
            .semantics { isTraversalGroup = true }
            .pointerInput(points, view, density) {
                // Waiting for a potential second tap would delay every entity selection.
                var blankTap: Offset? = null
                var last = 0L
                detectTapGestures { tap ->
                    val position = (tap - origin - camera.pan) / camera.zoom
                    val point = points.minByOrNull { (it.center - position).getDistanceSquared() }
                    if (point != null && abs(point.center.x - position.x) <= 46 * px &&
                        abs(point.center.y - position.y) <= 28 * px) {
                        blankTap = null
                        point.data.id?.let(pick)
                    } else {
                        val now = android.os.SystemClock.uptimeMillis()
                        val previous = blankTap
                        if (previous != null && now - last <= viewConfiguration.doubleTapTimeoutMillis &&
                            (previous - tap).getDistance() < 28 * px) {
                            go(adjust(tap, Offset.Zero, if (camera.zoom > initial.zoom * 1.6f) .5f else 1.8f))
                            blankTap = null
                        } else {
                            last = now
                            blankTap = tap
                        }
                    }
                }
            }
            .pointerInput(points, view, density) {
                detectTransformGestures { center, pan, zoom, _ ->
                    moving?.cancel()
                    camera = adjust(center, pan, zoom)
                }
            }) {
            Canvas(Modifier.fillMaxSize().semantics { contentDescription = "知识图谱，可拖动和双指缩放" }) {
                val center = origin + camera.pan
                val viewport = Rect((Offset.Zero - center) / camera.zoom,
                    (Offset(size.width, size.height) - center) / camera.zoom)
                withTransform({
                    translate(center.x, center.y)
                    scale(camera.zoom, camera.zoom, Offset.Zero)
                }) {
                    renderNetwork(points, geometry, selected, colors, px, viewport)
                }
            }
            // Accessibility targets follow the painted nodes without competing for pointer input.
            points.forEachIndexed { i, node ->
                val at = origin + camera.pan + node.center * camera.zoom
                val half = Offset(44f, 24f) * (px * camera.zoom)
                if (at.x in 0f..view.width.toFloat() && at.y in 0f..view.height.toFloat()) {
                    val description = remember(node, edges) {
                        buildString {
                            append(node.data.name.take(100)).append("，").append(node.data.type.take(20))
                            edges.filter { it.data.from == i }.take(5).forEach {
                                append("，").append(it.data.label.take(48)).append("，")
                                append(points[it.data.to].data.name.take(60))
                            }
                        }
                    }
                    Box(Modifier.offset { IntOffset((at.x - half.x).roundToInt(), (at.y - half.y).roundToInt()) }
                        .size((2 * half.x / density.density).dp, (2 * half.y / density.density).dp)
                        .semantics {
                            contentDescription = description
                            node.data.id?.let { id ->
                                role = Role.Button
                                this.selected = selected == i
                                onClick("选中实体") { pick(id); true }
                            }
                        })
                }
            }
        }
        Row(Modifier.fillMaxWidth().background(Ledger.panel), verticalAlignment = Alignment.CenterVertically) {
            GraphControl("缩小", camera.zoom > minimum) { go(adjust(origin, Offset.Zero, .75f)) }
            BasicText("${(camera.zoom * 100).roundToInt()}%", style = Ledger.note)
            GraphControl("放大", camera.zoom < 3.2f) { go(adjust(origin, Offset.Zero, 1.33f)) }
            GraphControl("聚焦", selected >= 0) { focus() }
            GraphControl("复位") { go(Camera(fit(extent))) }
        }
    }
}

@Composable
private fun RowScope.GraphControl(text: String, enabled: Boolean = true, action: () -> Unit) {
    Box(Modifier.weight(1f).heightIn(min = 48.dp).clickable(enabled = enabled, role = Role.Button, onClick = action),
        contentAlignment = Alignment.Center) {
        BasicText(text, style = Ledger.action.copy(color = if (enabled) Ledger.accent else Ledger.muted))
    }
}

private fun DrawScope.caption(text: TextLayoutResult, color: Color, center: Offset) {
    drawText(text, color = color, topLeft = center - Offset(text.size.width / 2f, text.size.height / 2f))
}

private data class Caption(val edge: LabelledEdge, val center: Offset, val highlighted: Boolean, val bounds: Rect)

private class Wire(val edge: NetworkLink, val path: Path, val arrow: Path, val color: Color, val style: Stroke)
private class Geometry(val wires: List<Wire>, val captions: List<Caption>)

// Routing, collision checks and text shaping are independent of camera motion.
private fun buildGeometry(
    nodes: List<LabelledNode>, links: List<LabelledEdge>, selected: Int, inks: Inks, px: Float,
): Geometry {
    val wires = mutableListOf<Wire>()
    val half = Offset(43f, 24f) * px
    val obstacles = nodes.map { Rect(it.center - half, it.center + half) }.toMutableList()
    val captions = mutableListOf<Caption>()
    // Selected edges get first choice of label positions. Names take precedence over predicates.
    val ordered = links.sortedBy { it.data.from != selected && it.data.to != selected }
    for (edge in ordered) {
        val from = nodes[edge.data.from].center
        val to = nodes[edge.data.to].center
        val highlighted = edge.data.from == selected || edge.data.to == selected
        val color = if (highlighted) inks.accent else inks.muted.copy(alpha = if (selected < 0) .76f else .56f)
        val stroke = if (highlighted) 1.9f * px else 1.35f * px
        val midpoint: Offset
        val normal: Offset
        val tip: Offset
        val direction: Offset
        val path = Path()
        if (from == to) {
            val start = from + Offset(-19f, -24f) * px
            tip = from + Offset(19f, -25f) * px
            direction = Offset(-.25f, .97f)
            normal = Offset(0f, -1f)
            midpoint = from + normal * (47f * px)
            path.moveTo(start.x, start.y)
            path.cubicTo(start.x - 12 * px, start.y - 31 * px, tip.x + 12 * px, tip.y - 31 * px, tip.x, tip.y)
        } else {
            val vector = to - from
            val unit = vector / vector.getDistance()
            normal = Offset(-unit.y, unit.x)
            val middle = (from + to) * .5f
            val blocked = nodes.any { other ->
                if (other.center == from || other.center == to) false else {
                    val v = other.center - from
                    val t = (v.x * unit.x + v.y * unit.y).coerceIn(0f, vector.getDistance())
                    val dist = v - unit * t
                    abs(dist.x) < half.x && abs(dist.y) < half.y
                }
            }
            val bend = when {
                blocked -> 110f
                edge.data.reverse -> 43f
                else -> 0f
            }
            val control = middle + normal * (px * bend)
            fun exit(center: Offset): Offset {
                val v = control - center
                return center + v * min((half.x + px) / abs(v.x), (half.y + px) / abs(v.y))
            }
            val start = exit(from)
            tip = exit(to)
            direction = (to - control) / (to - control).getDistance()
            midpoint = (start + tip) * .25f + control * .5f
            path.moveTo(start.x, start.y)
            path.quadraticTo(control.x, control.y, tip.x, tip.y)
        }
        val cross = Offset(-direction.y, direction.x) * (3.8f * px)
        val foot = tip - direction * (7.6f * px)
        val arrow = Path().apply {
            moveTo(tip.x, tip.y)
            lineTo(foot.x + cross.x, foot.y + cross.y)
            lineTo(foot.x - cross.x, foot.y - cross.y)
            close()
        }
        wires.add(Wire(edge.data, path, arrow, color, Stroke(stroke, cap = StrokeCap.Round)))
        val extent = Offset(edge.text.size.width / 2f + 3f * px, edge.text.size.height / 2f + 1.5f * px)
        val ends = Rect(tip - Offset(1f, 1f) * px, tip + Offset(1f, 1f) * px)
        val head = Rect(foot - Offset(2f, 2f) * px, foot + Offset(2f, 2f) * px)
        val positions = buildList {
            add(midpoint)
            // Slide along a long edge before detaching a caption from the line.
            val axis = to - from
            if (axis.getDistance() > 145f * px) {
                for (step in 1..6) {
                    val delta = axis * (step * .04f)
                    add(midpoint - delta)
                    add(midpoint + delta)
                }
            }
            for (shift in listOf(12f, -12f, 23f, -23f)) add(midpoint + normal * (shift * px))
        }
        for (position in positions) {
            val rect = Rect(position - extent, position + extent)
            if (rect.overlaps(ends) || rect.overlaps(head) || obstacles.any { it.overlaps(rect) }) continue
            captions.add(Caption(edge, position, highlighted, rect))
            obstacles.add(rect)
            break
        }
    }
    return Geometry(wires, captions)
}

private fun DrawScope.renderNetwork(
    nodes: List<LabelledNode>, geometry: Geometry, selected: Int, inks: Inks, px: Float, visible: Rect,
) {
    val half = Offset(43f, 24f) * px
    fun connected(edge: NetworkLink) =
        visible.contains(nodes[edge.from].center) && visible.contains(nodes[edge.to].center)
    for (wire in geometry.wires) {
        val alpha = if (connected(wire.edge)) 1f else .20f
        drawPath(wire.path, wire.color, alpha = alpha, style = wire.style)
        drawPath(wire.arrow, wire.color, alpha = alpha)
    }
    for (item in geometry.captions) {
        if (!connected(item.edge.data)) continue
        drawRoundRect(inks.base, item.bounds.topLeft, item.bounds.size, CornerRadius(4 * px))
        caption(item.edge.text, if (item.highlighted) inks.accent else inks.muted, item.center)
    }
    val bounds = Size(half.x * 2, half.y * 2)
    val corner = CornerRadius(13 * px)
    nodes.forEachIndexed { i, node ->
        val active = i == selected
        val literal = node.data.id == null
        val fill = if (active) inks.selected else node.color.copy(alpha = if (literal) .035f else .085f).compositeOver(inks.paper)
        val line = if (active) inks.selected else node.color.copy(alpha = if (literal) .56f else .72f)
        drawRoundRect(fill, node.center - half, bounds, corner)
        drawRoundRect(line, node.center - half, bounds, corner, style = Stroke(1.2f * px,
            pathEffect = if (literal) PathEffect.dashPathEffect(floatArrayOf(4 * px, 3 * px)) else null))
        caption(node.title, if (active) inks.onSelected else inks.ink, node.center - Offset(0f, 7.5f * px))
        val secondary = if (active) inks.onSelected else node.color
        val typeCenter = node.center + Offset(if (literal) 0f else 4f, 10f) * px
        if (!literal) drawCircle(secondary, 2.25f * px, typeCenter - Offset(node.type.size.width / 2f + 6 * px, 0f))
        caption(node.type, secondary, typeCenter)
    }
}
