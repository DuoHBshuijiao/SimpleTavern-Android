package com.simpletavern.core.api

import androidx.room.InvalidationTracker
import com.simpletavern.core.data.ChatRepository
import com.simpletavern.core.data.ContentRepository
import com.simpletavern.core.data.Jsonx
import com.simpletavern.core.data.MemoryStore
import com.simpletavern.core.data.Mappers
import com.simpletavern.core.memory.ContextBuilder
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.memory.MemoryService
import com.simpletavern.core.model.*
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

/** Chat-scoped state, local-only global model choice and explicit versioned writes. */
internal class MvuPanelService(
    private val db: AppDatabase,
    private val chats: ChatRepository,
    private val content: ContentRepository,
    private val store: MemoryStore,
    private val memory: MemoryService,
    private val providers: ProviderResolver,
) {
    private val dao get() = db.mvu()

    private fun updates(first: String, vararg rest: String) = callbackFlow {
        val observer = object : InvalidationTracker.Observer(first, *rest) {
            override fun onInvalidated(tables: Set<String>) { trySend(false) }
        }
        db.invalidationTracker.addObserver(observer)
        trySend(true)
        awaitClose { db.invalidationTracker.removeObserver(observer) }
    }.conflate()

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun chatChanges(chatId: String): Flow<Long?> {
        // Chat order is touched at streaming checkpoints. Coalesce those events before any SQL
        // and ignore touches of the same row. Config edits replace it, message checkpoints don't.
        return updates("chats").mapLatest { initial ->
            if (!initial) delay(275)
            dao.chatRowId(chatId)
        }.distinctUntilChanged()
    }

    fun observeStrip(chatId: String): Flow<MvuStripSnapshot?> =
        combine(chatChanges(chatId), updates("characters", "mvu_states", "mvu_work_logs")) { _, _ ->
            chats.transaction {
                val flags = dao.stripFlags(chatId) ?: return@transaction null
                if (flags.sourceNamespace != flags.ownerNamespace || !flags.isGroup && !flags.mvuEnabled)
                    return@transaction null
                val chat = panelChat(chatId) ?: return@transaction null
                if (!chat.mvuEnabledFor(flags.mvuEnabled)) return@transaction null
                if (chat.isGroup) {
                    val ids = listOfNotNull(chat.mvuProfileId(), chat.overrides.groupMvuAnchorCharacterId).distinct()
                    val members = dao.panelCharacters(ids)
                    if (members.size != ids.size || members.any { it.sourceNamespace != chat.sourceNamespace })
                        return@transaction null
                }
                val state = store.getMvu(chatId)
                MvuStripSnapshot(chatId, state?.version ?: 0, state?.tables.orEmpty().take(1), dao.maintenanceRunning(chatId))
            }
        }.distinctUntilChanged().flowOn(Dispatchers.IO)

    fun observe(chatId: String): Flow<MvuPanelSnapshot?> {
        // Maintenance enqueues and finishes write a log in the task transaction. Listening to
        // tasks or message_candidates here would wake this flow for every generation checkpoint.
        val changes = updates("mvu_states", "mvu_work_logs", "characters", "model_presets",
            "app_settings", "assistants", "id_maps")
        return combine(chatChanges(chatId), changes) { _, _ -> chats.transaction { read(chatId) } }
            .distinctUntilChanged().flowOn(Dispatchers.IO)
    }

    fun logs(chatId: String, limit: Int): Flow<List<MvuWorkLog>> {
        require(limit in 1..500)
        return dao.observeLogs(chatId, limit).distinctUntilChanged().map { rows ->
            rows.map { MvuWorkLog(it.id, it.chatId, it.timestamp, it.eventType, it.summary, it.detailJson) }
        }.flowOn(Dispatchers.IO)
    }

    suspend fun load(chatId: String) = chats.transaction {
        read(chatId) ?: throw StError.NotFound("会话不存在或不支持角色状态")
    }

    private suspend fun settings(namespace: String?): JsonObject {
        val raw = if (namespace == null) content.getSettingsJson() else content.getSourceSettingsJson(namespace)
        return if (raw == null) JsonObject(emptyMap()) else Jsonx.decodeOrNull<JsonObject>(raw)
            ?: throw StError.Validation("无法读取状态模型设置，原设置未修改")
    }

    private suspend fun <T> optional(block: suspend () -> T): T? = try { block() }
    catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { null } // A missing connection never blocks local state or log inspection.

    private suspend fun panelChat(chatId: String): ChatSession? {
        val row = dao.panelChat(chatId) ?: return null
        val raw = Jsonx.decodeOrNull<JsonObject>(row.overridesJson) ?: throw StError.Validation("无法读取会话状态设置")
        val overrides = Jsonx.decodeOrNull<ChatOverrides>(Mappers.normalizeOverrides(raw).toString())
            ?: throw StError.Validation("无法读取会话状态设置")
        if (overrides.assistant != null) return null
        return ChatSession(chatId, row.characterId, isGroup = row.isGroup, forkedFromChatId = row.forkedFromChatId,
            memberIds = Jsonx.decode(row.memberIdsJson), overrides = overrides,
            sourceNamespace = row.sourceNamespace, sourceId = row.sourceId,
            createdAt = row.createdAt, updatedAt = row.createdAt)
    }

    private suspend fun read(chatId: String): MvuPanelSnapshot? {
        val chat = panelChat(chatId) ?: return null
        val overrides = chat.overrides
        val templateId = chat.mvuProfileId()
        val anchorId = overrides.groupMvuAnchorCharacterId?.takeIf { chat.isGroup }
        val actors = dao.panelCharacters(listOfNotNull(chat.characterId, templateId, anchorId).distinct()).associateBy { it.id }
        val owner = actors[chat.characterId] ?: return null
        val template = actors[templateId] ?: return null
        val readOnly = owner.sourceNamespace == null && chat.sourceNamespace != null
        if (actors.values.any { it.sourceNamespace != owner.sourceNamespace } ||
            owner.sourceNamespace != chat.sourceNamespace && !readOnly ||
            anchorId != null && anchorId !in actors)
            throw StError.Conflict("会话与角色卡的来源已变化")
        val enabled = !readOnly && chat.mvuEnabledFor(owner.mvuEnabled)
        val modelOverride = if (readOnly) null else optional { settings(chat.sourceNamespace) }?.get("mvuModel")
            ?.let { it as? JsonPrimitive }?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
        val preset = if (readOnly) null else overrides.presetId?.let { content.getPreset(it) }
        val route = if (readOnly) null else optional { providers.previewMaintenance(chat) }
        val directive = overrides.mvuDirective?.takeIf { it.isNotBlank() }
        val inherited = template.mvuDirective?.takeIf { !readOnly && it.isNotBlank() }
        val inheritedMode = if (readOnly) "regex" else template.mvuMode
        // Compare only state settings, route and identity. A renamed session, touched timestamp
        // or new scenario is not a reason to overwrite or invalidate a state edit.
        val identity = buildJsonArray {
            add(chat.id); add(chat.createdAt); add(chat.sourceNamespace); add(chat.sourceId)
            add(chat.isGroup); add(enabled); add(overrides.groupMvuEnabled)
            add(anchorId); add(templateId); add(owner.id)
            for (actor in actors.values.sortedBy { it.id }) {
                add(actor.id); add(actor.createdAt); add(actor.sourceNamespace); add(actor.sourceId)
            }
            add(inheritedMode); add(inherited); add(overrides.mvuMode); add(directive)
            add(overrides.presetId); add(preset?.updatedAt); add(overrides.paramsJson)
            add(route?.credentialId); add(route?.baseUrl); add(route?.protocol?.name); add(route?.model)
            add(modelOverride)
        }.toString()
        val revision = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray()).joinToString("") {
            (it.toInt() and 255).toString(16).padStart(2, '0')
        }
        return MvuPanelSnapshot(chat.id, enabled, store.getMvu(chat.id),
            overrides.mvuMode ?: inheritedMode, directive ?: inherited,
            overrides.mvuMode, directive, inheritedMode, inherited,
            owner.id, if (readOnly) "本机角色" else owner.name, templateId, if (readOnly) "未继承" else template.name,
            anchorId, if (readOnly) null else actors[anchorId]?.name,
            chat.isGroup, chat.sourceNamespace, preset?.name, route?.model,
            dao.maintenanceRunning(chat.id), revision, overrides.presetId, modelOverride, readOnly, chat.forkedFromChatId != null)
    }

    private suspend fun checked(expected: MvuPanelSnapshot, compareState: Boolean = false): MvuPanelSnapshot {
        val current = read(expected.chatId) ?: throw StError.NotFound("会话已不存在")
        if (current.readOnly) throw StError.Validation("角色来源与会话不同，仅能查看已保存的状态")
        if (current.revision != expected.revision || compareState && current.state != expected.state)
            throw StError.Conflict("状态或设置已在别处变更，请重新载入后核对")
        return current
    }

    suspend fun saveOverrides(expected: MvuPanelSnapshot, mode: String?, directive: String?) = chats.transaction {
        val current = checked(expected)
        val text = directive?.trim()?.takeIf { it.isNotEmpty() }
        MvuValidation.config(mode, text)
        if (current.modeOverride == mode && current.directiveOverride == text) return@transaction current
        chats.saveMvuOverrides(current.chatId, mode, text, Instant.now().toString())
        load(current.chatId)
    }

    suspend fun saveTables(expected: MvuPanelSnapshot, tables: List<StatusTableDef>) = chats.transaction {
        val current = checked(expected, compareState = true)
        MvuValidation.tables(tables)
        if (current.tables == tables) return@transaction current
        val now = Instant.now().toString()
        val saved = store.saveMvu(MvuState(current.chatId, updatedAt = now, source = "user", tables = tables), current.version)
        store.appendMvuLog(UUID.randomUUID().toString(), current.chatId, now, "manual",
            "手动保存状态，第 ${saved.version} 版", null)
        load(current.chatId)
    }

    suspend fun saveProvider(expected: MvuPanelSnapshot, model: String?) = chats.transaction {
        val current = checked(expected)
        if (current.sourceNamespace != null) throw StError.Validation("导入会话不可修改本机状态模型")
        val value = model?.trim()?.takeIf { it.isNotEmpty() }
        if (value != null && (value.length > 512 || value.any(Char::isISOControl)))
            throw StError.Validation("模型名最多 512 个字符，不能包含控制字符")
        val root = settings(null).toMutableMap()
        if (value == null) root.remove("mvuModel") else root["mvuModel"] = JsonPrimitive(value)
        content.saveSettingsJson(JsonObject(root).toString(), Instant.now().toString())
        load(current.chatId)
    }

    suspend fun scan(expected: MvuPanelSnapshot, rules: ContentRegexSnapshot): ContentRegexScan =
        memory.scanConfirmedContentRegex(expected.chatId) {
            val current = checked(expected, compareState = true)
            if (!current.enabled) throw StError.Validation("请先启用角色状态")
            if (current.running || dao.generationRunning(current.chatId)) throw StError.Conflict("请等待本次回复或状态维护结束")
            if (rules.scope != ContentRegexScope.SESSION || rules.id != current.chatId ||
                memory.loadContentRegex(ContentRegexScope.SESSION, current.chatId).revision != rules.revision)
                throw StError.Conflict("正文规则已变化，请重新确认")
        }

    @kotlinx.serialization.Serializable private data class NodeRef(val id: String, val deleted: Boolean = false)
    @kotlinx.serialization.Serializable private data class EdgeRef(val subject: String, val `object`: String)

    /** Settings rows need neither the MVU tables nor a model/credential resolution. Even large
     * imported graphs are counted without materializing entity properties or relationship text. */
    fun observeGraphSummary(chatId: String): Flow<GraphSummary?> =
        combine(chatChanges(chatId), updates("knowledge_graphs", "characters")) { _, _ ->
            chats.transaction {
                val flags = dao.stripFlags(chatId) ?: return@transaction null
                val chat = panelChat(chatId) ?: return@transaction null
                val readOnly = flags.sourceNamespace != null && flags.ownerNamespace == null
                if (!readOnly && flags.sourceNamespace != flags.ownerNamespace) return@transaction null
                if (chat.isGroup) {
                    val ids = listOfNotNull(chat.mvuProfileId(), chat.overrides.groupMvuAnchorCharacterId).distinct()
                    val members = dao.panelCharacters(ids)
                    if (members.size != ids.size || members.any { it.sourceNamespace != flags.ownerNamespace })
                        return@transaction null
                }
                val graph = dao.getKg(chatId)
                val nodes = graph?.let { Jsonx.decode<List<NodeRef>>(it.entitiesJson) }.orEmpty().associateBy { it.id }
                val edges = graph?.let { Jsonx.decode<List<EdgeRef>>(it.relationsJson) }.orEmpty()
                GraphSummary(chat.overrides.knowledgeGraphEnabled != false, !readOnly && chat.mvuEnabledFor(flags.mvuEnabled),
                    readOnly, nodes.values.count { !it.deleted },
                    edges.count { nodes[it.subject]?.deleted == false && nodes[it.`object`]?.deleted != true })
            }
        }.distinctUntilChanged().flowOn(Dispatchers.IO)

    fun observeGraph(chatId: String): Flow<GraphSnapshot?> {
        val changes = updates("knowledge_graphs", "mvu_states", "mvu_work_logs", "characters",
            "model_presets", "app_settings", "assistants", "id_maps")
        return combine(chatChanges(chatId), changes) { _, _ -> chats.transaction { readGraph(chatId) } }
            .distinctUntilChanged().flowOn(Dispatchers.IO)
    }

    private suspend fun readGraph(chatId: String): GraphSnapshot? {
        val panel = read(chatId) ?: return null
        val ov = panelChat(chatId)?.overrides ?: return null
        return GraphSnapshot(panel, store.getKg(chatId) ?: KnowledgeGraph(chatId),
            GraphSettings(ov.knowledgeGraphEnabled, ov.knowledgeGraphInjectPosition,
                ov.knowledgeGraphInjectDepth, ov.knowledgeGraphBeforeLastRole))
    }

    suspend fun loadGraph(chatId: String): GraphSnapshot = chats.transaction {
        readGraph(chatId) ?: throw StError.NotFound("会话不存在或不支持知识图谱")
    }

    private suspend fun checkedGraph(expected: GraphSnapshot): GraphSnapshot {
        val current = loadGraph(expected.chatId)
        if (current.panel.readOnly || !current.panel.enabled)
            throw StError.Validation("请先启用同一来源的角色状态")
        if (current.panel.revision != expected.panel.revision || current.graph != expected.graph ||
            current.settings != expected.settings)
            throw StError.Conflict("图谱或设置已变更，请重新载入后核对")
        return current
    }

    suspend fun saveGraphSettings(expected: GraphSnapshot, settings: GraphSettings): GraphSnapshot = chats.transaction {
        val current = checkedGraph(expected)
        if (settings == current.settings) return@transaction current
        chats.saveGraphOverrides(current.chatId, settings, Instant.now().toString())
        loadGraph(current.chatId)
    }

    suspend fun saveGraph(expected: GraphSnapshot, graph: KnowledgeGraph): GraphSnapshot = chats.transaction {
        val current = checkedGraph(expected)
        memory.validateGraphEdit(current.graph, graph)
        if (graph.entities == current.graph.entities && graph.relations == current.graph.relations)
            return@transaction current
        val now = Instant.now().toString()
        val saved = store.saveKg(graph.copy(updatedAt = now, source = "user"), current.version)
        store.appendMvuLog(UUID.randomUUID().toString(), current.chatId, now, "manual",
            "手动保存图谱，第 ${saved.version} 版", null)
        current.copy(graph = saved)
    }

    suspend fun previewGraph(expected: GraphSnapshot, settings: GraphSettings, builder: ContextBuilder): GraphPreview {
        GraphValidation.settings(settings)
        val session = chats.transaction {
            checkedGraph(expected)
            chats.getSession(expected.chatId) ?: throw StError.NotFound("会话不存在")
        }
        var index: Int? = null
        var text: String? = null
        val context = builder.build(session.copy(overrides = settings.applyTo(session.overrides)),
            onGraphInserted = { i, body -> index = i; text = body })
        chats.transaction { checkedGraph(expected) }
        return GraphPreview(context, index, text)
    }

    suspend fun startGraph(expected: GraphSnapshot): TaskSnapshot = memory.startKgOnly(expected.chatId) { route ->
        chats.transaction {
            val current = checkedGraph(expected)
            if (!current.enabled) throw StError.Validation("请先启用知识图谱")
            val panel = current.panel
            if (panel.model.isNullOrBlank()) throw StError.Validation("请检查状态模型和连接设置")
            if (route == null && panel.running || dao.generationRunning(current.chatId))
                throw StError.Conflict("请等待本次回复或状态维护结束")
            if (route != null && (route.model != panel.model || route.presetId != panel.presetId))
                throw StError.Conflict("状态模型或预设已变化，请重新确认")
        }
    }

    suspend fun start(expected: MvuPanelSnapshot): TaskSnapshot = memory.startMvuOnly(expected.chatId) { route ->
        chats.transaction {
            val current = checked(expected, compareState = true)
            if (!current.enabled) throw StError.Validation("请先启用角色状态")
            if (current.model.isNullOrBlank()) throw StError.Validation("请检查状态模型和连接设置")
            if (route == null && current.running || dao.generationRunning(current.chatId))
                throw StError.Conflict("请等待本次回复或状态维护结束")
            if (route != null && (route.model != current.model || route.presetId != current.presetId))
                throw StError.Conflict("状态模型或预设已变化，请重新确认")
        }
    }
}
