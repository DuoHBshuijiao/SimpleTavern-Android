package com.simpletavern.core.model

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Per-chat switch and owner runtime are independent. Both must be on for request injection. */
data class GraphSummary(
    val enabled: Boolean,
    val roleEnabled: Boolean,
    val readOnly: Boolean,
    val entities: Int,
    val relations: Int,
)

/** Request-local positions are supplied by the context builder, never inferred from message text. */
data class GraphPreview(val context: ContextBuildResult, val messageIndex: Int?, val text: String?) {
    override fun toString() = "GraphPreview(messageIndex=$messageIndex)"
}

data class GraphSettings(
    val enabled: Boolean? = null,
    val position: String? = null,
    val depth: Int = 5,
    val role: String = "assistant",
) {
    fun applyTo(overrides: ChatOverrides) = overrides.copy(
        knowledgeGraphEnabled = enabled, knowledgeGraphInjectPosition = position,
        knowledgeGraphInjectDepth = depth, knowledgeGraphBeforeLastRole = role,
    )
}

data class GraphSnapshot(
    val panel: MvuPanelSnapshot,
    val graph: KnowledgeGraph,
    val settings: GraphSettings,
) {
    val chatId get() = panel.chatId
    val version get() = graph.version
    val enabled get() = panel.enabled && settings.enabled != false
    override fun toString() = "GraphSnapshot(enabled=$enabled, version=$version)"
}

/** Graph objects can be entity ids or literal values. A deleted id must never become a literal. */
object GraphValidation {
    val types = setOf("人物", "地点", "物品", "势力", "事件")
    private const val MAX_BYTES = 1024 * 1024

    fun settings(settings: GraphSettings) {
        if (settings.position !in setOf(null, "legacy", "before_system", "after_system", "depth", "before_last") ||
            settings.role !in setOf("user", "assistant", "system") || settings.depth !in 0..10_000)
            throw StError.Validation("请选择有效的图谱插入位置、角色及 0 至 10000 的深度")
    }

    fun key(name: String, type: String) = name.trim().lowercase() to type

    fun validate(previous: KnowledgeGraph, next: KnowledgeGraph, generated: Boolean = false) {
        if (next.chatId != previous.chatId) throw StError.Conflict("图谱与会话不匹配")
        if (next.entities.isEmpty() && next.relations.isEmpty()) return
        if (next.entities.size > 2000 || next.relations.size > 5000)
            throw StError.Validation("图谱最多 2000 个实体、5000 条关系")
        val old = previous.entities.associateBy { it.id }
        val live = mutableSetOf<String>()
        val ids = mutableSetOf<String>()
        val names = mutableSetOf<Pair<String, String>>()
        var size = 0L
        fun count(value: String) {
            size += value.length
            if (size > MAX_BYTES) throw StError.Validation("图谱内容不能超过 1 MiB")
        }
        for (e in next.entities) {
            if (e.id.isBlank() || !ids.add(e.id)) throw StError.Validation("实体 ID 缺失或重复")
            val source = old[e.id]
            if (!generated && e.deleted && source?.copy(deleted = true) != e || !e.deleted && source?.deleted == true)
                throw StError.Validation("已删除的实体不可修改或复用")
            if (!e.deleted) {
                live += e.id
                if (!names.add(key(e.name, e.type))) throw StError.Validation("同类实体名称重复，请编辑已有实体")
            }
            if (source != e && !e.deleted) {
                if (e.name.isBlank() || e.name.length > 200 || e.type !in types && e.type != source?.type)
                    throw StError.Validation("请填写 1 至 200 个字符的实体名并选择有效类型")
                if (e.properties.size > 64 || e.properties.keys.distinctBy { it.trim() }.size != e.properties.size ||
                    e.properties.any { (k, v) -> k.isBlank() || k.length > 200 || v.length > 4000 })
                    throw StError.Validation("属性最多 64 项，名称须唯一且为 1 至 200 个字符，值最多 4000 个字符")
            }
            count(e.id); count(e.name); count(e.type); count(e.firstMentionedAt.orEmpty())
            e.properties.forEach { (k, v) -> count(k); count(v) }
        }
        if (!ids.containsAll(old.keys)) throw StError.Validation("单独删除实体时须保留删除标记")
        val edges = mutableSetOf<Triple<String, String, String>>()
        for (r in next.relations) {
            if (r.subject !in live || r.`object` in ids && r.`object` !in live)
                throw StError.Validation("关系引用了已删除或不存在的实体")
            if (r.predicate.isBlank() || r.predicate.length > 200 || r.`object`.isBlank() || r.`object`.length > 4000)
                throw StError.Validation("关系名称须为 1 至 200 个字符，目标须为 1 至 4000 个字符")
            if (!r.confidence.isFinite() || r.confidence !in 0.0..1.0)
                throw StError.Validation("置信度须在 0 与 1 之间")
            if (!edges.add(Triple(r.subject, r.predicate.trim(), r.`object`)))
                throw StError.Validation("该关系已存在")
            count(r.subject); count(r.predicate); count(r.`object`); count(r.establishedAt.orEmpty())
        }
        if (Json.encodeToString(next).toByteArray().size > MAX_BYTES)
            throw StError.Validation("图谱内容不能超过 1 MiB")
    }
}
