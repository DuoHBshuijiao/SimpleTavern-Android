package com.simpletavern.app.stage.pages

import androidx.compose.runtime.*
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Build both directions once per revision, outside composition. A literal is not an entity. */
internal class GraphIndex(val graph: KnowledgeGraph) {
    val entities = graph.entities.filterNot { it.deleted }
    val byId = entities.associateBy { it.id }
    val types = entities.map { it.type }.distinct()
    private val deleted = graph.entities.filter { it.deleted }.mapTo(HashSet()) { it.id }
    val edges = graph.relations.indices.filter {
        val row = graph.relations[it]
        row.subject in byId && row.`object` !in deleted
    }
    val outgoing = edges.groupBy { graph.relations[it].subject }
    val incoming = edges.filter { graph.relations[it].`object` in byId }.groupBy { graph.relations[it].`object` }
    fun count(id: String) = outgoing[id].orEmpty().size + incoming[id].orEmpty().count { graph.relations[it].subject != id }
    fun entityLabel(id: String) = byId[id]?.let { "${it.name} · ${it.type}" } ?: id
    val counts = "${entities.size} 个实体 · ${edges.size} 条关系"
    private val allNodes = entities.indices.toList()
    private data class Search(val term: String, val type: String?, val matches: List<Int>)
    @Volatile private var lastNodeSearch: Search? = null
    @Volatile private var lastLinkSearch: Search? = null

    // Keep one result per tab for this revision. An empty list frame after returning
    // from a detail page would otherwise clamp a deep scroll position back to zero.
    fun cached(term: String, type: String?, relations: Boolean): List<Int>? {
        if (term.isEmpty() && type == null) return if (relations) edges else allNodes
        val saved = if (relations) lastLinkSearch else lastNodeSearch
        return saved?.matches?.takeIf { saved.term == term && saved.type == type }
    }

    suspend fun search(text: String, type: String?, relations: Boolean): List<Int> = withContext(Dispatchers.Default) {
        val term = text.trim()
        val matches = if (relations) edges.filter {
            ensureActive()
            val edge = graph.relations[it]
            term.isEmpty() || edge.predicate.contains(term, true) ||
                entityLabel(edge.subject).contains(term, true) || entityLabel(edge.`object`).contains(term, true)
        } else entities.indices.filter {
            ensureActive()
            val e = entities[it]
            (type == null || e.type == type) && (term.isEmpty() || e.name.contains(term, true) ||
                e.type.contains(term, true) || e.properties.any { (k, v) -> k.contains(term, true) || v.contains(term, true) })
        }
        ensureActive()
        val found = Search(term, type, matches)
        if (relations) lastLinkSearch = found else lastNodeSearch = found
        matches
    }
}

internal enum class GraphTab(val label: String) { ENTITIES("实体"), RELATIONS("关系"), MAP("图谱") }
internal sealed interface GraphLocation {
    data class Node(val id: String) : GraphLocation
    data class Link(val edge: KgRelation) : GraphLocation
}
internal enum class GraphPageMode { BROWSE, EDIT, SETTINGS, PREVIEW, CLEAR, TASKS, CONFIRM, STOP, LOGS }

internal data class GraphRead(val result: GraphSnapshot, val index: GraphIndex) {
    val editable get() = result.panel.enabled && !result.panel.readOnly
    val status get() = when {
        result.panel.readOnly -> "只读"
        !editable -> "状态未启用"
        result.panel.running -> "维护中"
        result.settings.enabled == false -> "已关闭"
        result.settings.enabled == null -> "默认开启"
        else -> "已开启"
    }
    val subtitle get() = "$status · ${index.counts}"
}

internal class GraphDraft(
    val core: SimpleTavernCore, val chatId: String, val fromSettings: Boolean,
    private val jobs: CoroutineScope, private val changed: () -> Unit, private val closed: () -> Unit,
) {
    var generation by mutableIntStateOf(0)
        private set
    var read by mutableStateOf<GraphRead?>(null)
        private set
    var failure by mutableStateOf<String?>(null)
        private set
    var problem by mutableStateOf<String?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var mode by mutableStateOf(GraphPageMode.BROWSE)
        private set
    var tab by mutableStateOf(GraphTab.ENTITIES)
    var filter by mutableStateOf<String?>(null)
    var query by mutableStateOf("")
    var relationQuery by mutableStateOf("")
    var selection by mutableStateOf<String?>(null)
        private set
    var trail by mutableStateOf<List<GraphLocation>>(emptyList())
        private set
    var origin by mutableStateOf<GraphSnapshot?>(null)
        private set
    var edit by mutableStateOf<GraphEdit?>(null)
        private set
    var options by mutableStateOf(GraphSettings())
    var depth by mutableStateOf("5")
    var stopId by mutableStateOf<String?>(null)
        private set
    val effectiveOptions get() = options.copy(depth = depth.toIntOrNull() ?: -1)
    val validDepth get() = effectiveOptions.depth in 0..10_000
    val dirty get() = origin?.settings != effectiveOptions
    val stale get() = origin?.let { old ->
        val current = read?.result
        current == null || current.panel.revision != old.panel.revision ||
            current.graph != old.graph || current.settings != old.settings
    } == true || failure != null

    private suspend fun index(snapshot: GraphSnapshot): GraphRead {
        val old = read?.index
        return withContext(Dispatchers.Default) {
            GraphRead(snapshot, old?.takeIf { it.graph == snapshot.graph } ?: GraphIndex(snapshot.graph))
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun observe(epoch: Int) {
        core.observeGraph(chatId).mapLatest { snapshot ->
            snapshot?.takeIf { it.panel.chatId == chatId && it.graph.chatId == chatId }?.let { index(it) }
        }.catch {
            if (epoch == generation) failure = "暂时无法读取知识图谱。"
        }.collect { data ->
            if (epoch == generation) {
                failure = if (data == null) "会话已不存在或无法查看知识图谱。" else null
                if (data != null) {
                    read = data
                    if (filter !in data.index.types) filter = null
                    if (selection !in data.index.byId) selection = null
                }
            }
        }
    }

    fun retry() { if (!busy) { generation++; failure = null } }
    fun close() { if (!busy) closed() }
    fun select(id: String) { if (id in read?.index?.byId.orEmpty()) selection = id }
    fun locate(id: String) {
        select(id)
        trail = emptyList()
        tab = GraphTab.MAP
    }
    fun visit(destination: GraphLocation) {
        val index = trail.indexOf(destination)
        trail = if (index < 0) trail.takeLast(24) + destination else trail.take(index + 1)
    }
    fun back() {
        if (busy) return
        problem = null
        when (mode) {
            GraphPageMode.BROWSE -> if (trail.isEmpty()) close() else trail = trail.dropLast(1)
            GraphPageMode.PREVIEW, GraphPageMode.CLEAR -> mode = GraphPageMode.SETTINGS
            GraphPageMode.CONFIRM, GraphPageMode.STOP, GraphPageMode.LOGS -> mode = GraphPageMode.TASKS
            else -> {
                origin = null
                edit = null
                mode = GraphPageMode.BROWSE
            }
        }
    }

    fun startEdit(action: GraphEdit) {
        val data = read ?: return
        if (busy || !data.editable || failure != null) return
        edit = action
        origin = data.result
        mode = GraphPageMode.EDIT
    }

    fun settings() {
        val current = read?.result ?: return
        origin = current
        options = current.settings
        depth = options.depth.toString()
        mode = GraphPageMode.SETTINGS
    }
    fun preview() { if (validDepth && !stale && !busy) mode = GraphPageMode.PREVIEW }
    fun clear() { if (!dirty && !stale && !busy) mode = GraphPageMode.CLEAR }
    fun tasks() { if (!busy) mode = GraphPageMode.TASKS }
    fun confirm() { origin = read?.result; mode = GraphPageMode.CONFIRM }
    fun stop(id: String) { stopId = id; mode = GraphPageMode.STOP }
    fun logs() { mode = GraphPageMode.LOGS }

    private fun change(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        problem = null
        jobs.launch {
            try {
                action()
                changed()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = when (e) {
                    is StError.Conflict -> "会话、图谱或任务已变化，未覆盖现有数据。请返回并核对最新版本。"
                    is StError.Validation -> e.message?.take(180)
                    else -> "操作未完成，请检查会话和模型设置。"
                }
            } finally { busy = false }
        }
    }

    private suspend fun committed(result: GraphSnapshot) {
        val data = index(result)
        generation++
        read = data
        failure = null
        origin = null
        edit = null
        mode = GraphPageMode.BROWSE
    }

    fun saveOptions() {
        val expected = origin ?: return
        val settings = effectiveOptions
        if (mode != GraphPageMode.SETTINGS || stale || !validDepth || !dirty) return
        change { committed(core.saveGraphSettings(expected, settings)) }
    }
    fun saveGraph(next: KnowledgeGraph, focus: String?) {
        val expected = origin ?: return
        if (stale || mode != GraphPageMode.EDIT && mode != GraphPageMode.CLEAR) return
        change {
            committed(core.saveGraph(expected, next))
            selection = focus?.takeIf { it in read?.index?.byId.orEmpty() }
            trail = selection?.let { listOf(GraphLocation.Node(it)) }.orEmpty()
            if (filter !in read?.index?.types.orEmpty()) filter = null
            if (read?.index?.entities.isNullOrEmpty()) {
                query = ""
                relationQuery = ""
                tab = GraphTab.ENTITIES
            }
        }
    }
    fun update() {
        val expected = origin ?: return
        if (mode != GraphPageMode.CONFIRM || stale) return
        change {
            core.startGraphUpdate(expected)
            mode = GraphPageMode.TASKS
            generation++
        }
    }
    fun cancelTask() {
        val id = stopId ?: return
        if (mode != GraphPageMode.STOP) return
        change {
            val task = core.getStateMaintenance(id).forChat(chatId, id, graph = true)
            if (task?.canStop != true || read?.result?.panel?.readOnly != false)
                throw StError.Conflict("graph task changed")
            core.stopTask(id)
            mode = GraphPageMode.TASKS
            generation++
        }
    }
}
