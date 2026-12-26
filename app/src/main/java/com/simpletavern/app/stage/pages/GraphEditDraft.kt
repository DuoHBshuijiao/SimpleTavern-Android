package com.simpletavern.app.stage.pages

import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import com.simpletavern.core.model.GraphValidation
import com.simpletavern.core.model.KgEntity
import com.simpletavern.core.model.KgRelation
import com.simpletavern.core.model.KnowledgeGraph
import java.util.UUID

internal sealed interface GraphEdit {
    data class Entity(val id: String? = null) : GraphEdit
    data class Relation(val index: Int? = null, val subjectId: String? = null) : GraphEdit
}

internal data class GraphProperty(val key: String = "", val value: String = "", val token: String = UUID.randomUUID().toString())

internal data class GraphFields(
    val name: String = "",
    val type: String = "人物",
    val properties: List<GraphProperty> = emptyList(),
    val subject: String? = null,
    val predicate: String = "",
    val target: String? = null,
    val useText: Boolean = false,
    val text: String = "",
    val confidence: String = "1",
) {
    fun change(property: GraphProperty) = copy(properties = properties.map { if (it.token == property.token) property else it })
}

internal enum class GraphPicker { SUBJECT, OBJECT }

/** Relation indexes belong to the graph the editor opened. Never apply an index to a newer snapshot. */
internal class GraphEditDraft(val graph: KnowledgeGraph, val edit: GraphEdit) {
    val all = graph.entities.associateBy { it.id }
    val ambiguous = graph.entities.size != all.size || graph.entities.any { it.id.isBlank() }
    val available = graph.entities.filterNot { it.deleted }
    val entity = (edit as? GraphEdit.Entity)?.id?.let { all[it] }?.takeUnless { it.deleted }
    val relation = (edit as? GraphEdit.Relation)?.index?.let { graph.relations.getOrNull(it) }
    private val createdId = UUID.randomUUID().toString()
    val missing = when (edit) {
        is GraphEdit.Entity -> edit.id != null && entity == null
        is GraphEdit.Relation -> edit.index != null && relation == null
    }

    val title = when (edit) {
        is GraphEdit.Entity -> if (edit.id == null) "新建实体" else "编辑实体"
        is GraphEdit.Relation -> if (edit.index == null) "新建关系" else "编辑关系"
    }

    val affected: List<KgRelation> by lazy {
        if (entity == null) listOfNotNull(relation)
        else graph.relations.filter { it.subject == entity.id || it.`object` == entity.id }
    }

    private val initial = when (edit) {
        is GraphEdit.Entity -> GraphFields(
            name = entity?.name.orEmpty(),
            type = entity?.type ?: "人物",
            properties = entity?.properties?.map { GraphProperty(it.key, it.value) }.orEmpty(),
        )
        is GraphEdit.Relation -> {
            val target = relation?.`object`
            val literal = target != null && target !in all
            GraphFields(
                subject = relation?.subject ?: edit.subjectId?.takeIf { all[it]?.deleted == false },
                predicate = relation?.predicate.orEmpty(),
                target = target?.takeUnless { literal },
                useText = literal,
                text = target.orEmpty().takeIf { literal }.orEmpty(),
                confidence = relation?.confidence?.toString() ?: "1",
            )
        }
    }

    var fields by mutableStateOf(initial)
        private set
    val dirty get() = fields != initial
    var picker by mutableStateOf<GraphPicker?>(null)
        private set
    var query by mutableStateOf("")
    var deleting by mutableStateOf(false)
    var issue by mutableStateOf<String?>(null)
    var removeProperty by mutableStateOf<GraphProperty?>(null)

    fun update(next: GraphFields) {
        fields = next
        issue = null
    }

    fun pick(which: GraphPicker?) {
        query = ""
        picker = which
    }

    fun choose(id: String) {
        require(all[id]?.deleted == false) { "所选实体已不存在" }
        update(when (picker) {
            GraphPicker.SUBJECT -> fields.copy(subject = id)
            GraphPicker.OBJECT -> fields.copy(target = id)
            null -> return
        })
        pick(null)
    }

    fun label(id: String?) = all[id]?.takeUnless { it.deleted }?.let { "${it.name} · ${it.type}" }
    fun preview(edge: KgRelation): String {
        val subject = label(edge.subject) ?: "已删除的主体"
        val target = label(edge.`object`) ?: if (edge.`object` in all) "已删除的客体" else "「${edge.`object`}」"
        return "$subject　${edge.predicate}　$target"
    }

    fun change(delete: Boolean = false, snapshot: GraphFields = fields): Pair<KnowledgeGraph, String?> {
        require(!ambiguous) { "图谱实体 ID 缺失或重复，无法安全修改。" }
        require(!missing) { "图谱条目已不存在，请关闭后重试。" }
        val result = when (edit) {
            is GraphEdit.Entity -> changeEntity(delete, snapshot)
            is GraphEdit.Relation -> changeRelation(edit.index, delete, snapshot)
        }
        GraphValidation.validate(graph, result.first)
        return result
    }

    private fun changeEntity(delete: Boolean, fields: GraphFields): Pair<KnowledgeGraph, String?> {
        if (delete) {
            val previous = requireNotNull(entity)
            return graph.copy(
                entities = graph.entities.map { if (it.id == previous.id) it.copy(deleted = true) else it },
                relations = graph.relations.filterNot { it.subject == previous.id || it.`object` == previous.id },
            ) to null
        }
        val name = fields.name.trim()
        require(name.isNotEmpty()) { "请填写实体名称" }
        val properties = linkedMapOf<String, String>()
        for (entry in fields.properties) {
            val key = entry.key.trim()
            require(key.isNotEmpty()) { "请填写属性名，或移除空白属性" }
            require(key !in properties) { "属性名不能重复" }
            properties[key] = entry.value
        }
        val value = entity?.copy(name = name, type = fields.type, properties = properties)
            ?: KgEntity(createdId, name, fields.type, properties)
        val entities = if (entity == null) graph.entities + value else graph.entities.map { if (it.id == value.id) value else it }
        return graph.copy(entities = entities) to value.id
    }

    private fun changeRelation(index: Int?, delete: Boolean, fields: GraphFields): Pair<KnowledgeGraph, String?> {
        val relations = graph.relations.toMutableList()
        if (delete) {
            val previous = relations.removeAt(requireNotNull(index))
            return graph.copy(relations = relations) to previous.subject.takeIf { all[it]?.deleted == false }
        }
        val subject = requireNotNull(fields.subject?.takeIf { all[it]?.deleted == false }) { "请选择主体实体" }
        val predicate = fields.predicate.trim()
        require(predicate.isNotEmpty()) { "请填写谓语" }
        val target = if (fields.useText) {
            val text = fields.text.trim()
            require(text.isNotEmpty()) { "请填写文字客体" }
            require(text !in all) { "文字与实体 ID 相同，请改选实体或更换文字。" }
            text
        } else requireNotNull(fields.target?.takeIf { all[it]?.deleted == false }) { "请选择客体实体" }
        val confidence = fields.confidence.trim().replace(',', '.').toDoubleOrNull()
        require(confidence != null && confidence.isFinite() && confidence in 0.0..1.0) { "置信度应为 0 到 1 之间的数字" }
        val value = KgRelation(subject, predicate, target, establishedAt = relation?.establishedAt, confidence = confidence)
        if (index == null) relations.add(value) else relations[index] = value
        return graph.copy(relations = relations) to subject
    }
}

internal class GraphEditSessions : ViewModel() {
    private var active: GraphEditDraft? = null
    fun open(graph: KnowledgeGraph, edit: GraphEdit): GraphEditDraft {
        active?.takeIf { it.graph.chatId == graph.chatId && it.edit == edit }?.let { return it }
        return GraphEditDraft(graph, edit).also { active = it }
    }

    fun release(draft: GraphEditDraft) {
        if (active === draft) active = null
    }
}
