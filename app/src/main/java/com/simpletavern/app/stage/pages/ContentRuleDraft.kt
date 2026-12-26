package com.simpletavern.app.stage.pages

import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.util.UUID

internal class ContentRuleSessions : ViewModel() {
    var editor by mutableStateOf<ContentRuleDraft?>(null)
        private set
    var revision by mutableIntStateOf(0)
        private set

    fun open(core: SimpleTavernCore, scope: ContentRegexScope, id: String? = null, owner: String = "") {
        if (editor != null) return
        editor = ContentRuleDraft(core, viewModelScope, scope, id, owner) { saved ->
            if (saved) revision++
            editor = null
        }.also { it.load() }
    }
}

internal val ContentRegexRule.extracts get() = action == "extract" || action == "extract_and_replace"
internal val ContentRegexRule.replaces get() = action == "replace" || action == "extract_and_replace"

internal data class RuleFields(
    val rule: ContentRegexRule,
    val depth: String = rule.scanDepthOverride?.toString().orEmpty(),
    val group: String = rule.extractGroupIndex?.toString() ?: "1",
) {
    fun validated(): ContentRegexRule {
        if (rule.name.orEmpty().length > 200) throw StError.Validation("名称最多 200 个字符")
        if (rule.engine != "kotlin" && rule.pattern.isBlank()) throw StError.Validation("请填写匹配表达式")
        if (rule.pattern.length > 4000) throw StError.Validation("表达式最多 4000 个字符")
        if (rule.replaces && rule.replacement.orEmpty().length > 12000) throw StError.Validation("替换内容最多 12000 个字符")
        if (rule.roles.isEmpty()) throw StError.Validation("至少选择一种消息来源")
        val index = if (rule.extracts && rule.extractSource == "capture_group") {
            group.toIntOrNull()?.takeIf { it >= 0 } ?: throw StError.Validation("分组编号须为非负整数")
        } else null
        val limit = if (rule.scanAllHistory) rule.scanDepthOverride else if (depth.isBlank()) null else depth.toIntOrNull()?.takeIf { it in 1..500 }
            ?: throw StError.Validation("扫描深度须为 1–500，留空沿用会话设置")
        return rule.copy(
            name = rule.name?.trim()?.ifEmpty { null },
            scanDepthOverride = limit,
            replacement = rule.replacement.takeIf { rule.replaces },
            extractSource = if (rule.extracts) rule.extractSource else "whole_match",
            extractGroupIndex = index,
            visualOnly = !rule.extracts && rule.visualOnly,
            applyToReasoning = ChatRole.assistant in rule.roles && rule.applyToReasoning,
        )
    }
}

internal data class RuleSample(
    val text: String = "",
    val role: ChatRole = ChatRole.assistant,
    val reasoning: Boolean = false,
    val opening: Boolean = false,
)

internal class ContentRuleDraft(
    private val core: SimpleTavernCore,
    private val jobs: CoroutineScope,
    val scope: ContentRegexScope,
    val id: String?,
    val owner: String,
    private val finish: (Boolean) -> Unit,
) {
    val session = scope == ContentRegexScope.SESSION
    var snapshot by mutableStateOf<ContentRegexSnapshot?>(null)
        private set
    var edit by mutableStateOf(ContentRegexEdit(emptyList()))
        private set
    var depth by mutableStateOf("")
    val rows by derivedStateOf { snapshot?.resolve(edit).orEmpty() }
    val dirty get() = snapshot?.let { edit != it.edit || session && depth != it.edit.depth.toString() } == true
    var busy by mutableStateOf(false)
        private set
    var problem by mutableStateOf<String?>(null)
    var original by mutableStateOf<RuleFields?>(null)
        private set
    var fields by mutableStateOf<RuleFields?>(null)
    val readOnly get() = fields?.rule?.let { global(it.id) } == true
    val adding get() = fields?.rule?.let { f -> rows.none { it.id == f.id } } == true
    var trial by mutableStateOf(false)
        private set
    var sample by mutableStateOf(RuleSample())
        private set
    var result by mutableStateOf<ContentRegexOutput?>(null)
        private set

    fun global(key: String) = session && snapshot?.globalRules?.any { it.id == key } == true
    private val source get() = if (session && edit.inherit) snapshot?.inheritedRules.orEmpty() else edit.rules
    val inheritedLabel get() = when (snapshot?.inheritedFrom) {
        "assistant" -> "助手"
        "group" -> "群主"
        else -> "角色"
    }
    fun origin(key: String) = when {
        session && global(key) || scope == ContentRegexScope.GLOBAL -> "全局"
        !session -> "角色"
        edit.inherit -> inheritedLabel
        else -> "会话"
    }

    private fun run(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        problem = null
        jobs.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                problem = when (e) {
                    is StError.Conflict -> "其他位置已更改规则。草稿已保留，重新读取会丢弃本次更改。"
                    is StError.Validation -> e.message ?: "请检查规则内容"
                    else -> DataWords.readable(e)
                }
            } finally { busy = false }
        }
    }

    fun load() = run {
        val base = core.loadContentRegex(scope, id)
        snapshot = base
        edit = base.edit
        depth = edit.depth.toString()
    }

    private fun checkedEdit(): ContentRegexEdit {
        if (!session) return edit
        val limit = depth.toIntOrNull()?.takeIf { it in 1..500 } ?: throw StError.Validation("会话扫描深度须为 1–500")
        return edit.copy(depth = limit)
    }

    fun save() = run {
        core.saveContentRegex(checkNotNull(snapshot), checkedEdit())
        finish(true)
    }

    fun close() { if (!busy) finish(false) }

    fun toggle(enabled: Boolean, key: String? = null) {
        if (busy) return
        val targets = rows.filter { (key == null || it.id == key) && it.enabled != enabled }.map { it.id }.toSet()
        edit = if (session) {
            val defaults = (source + snapshot?.globalRules.orEmpty()).associate { it.id to it.enabled }
            val overrides = edit.enabledByRuleId.toMutableMap()
            for (id in targets) if (defaults[id] == enabled) overrides.remove(id) else overrides[id] = enabled
            edit.copy(enabledByRuleId = overrides)
        } else edit.copy(rules = source.map { if (it.id in targets) it.copy(enabled = enabled) else it })
    }

    fun move(key: String, to: Int) {
        if (busy || to !in rows.indices) return
        val sorted = rows.toMutableList()
        val from = sorted.indexOfFirst { it.id == key }
        if (from == -1 || from == to) return
        sorted.add(to, sorted.removeAt(from))
        edit = if (session) edit.copy(orderByRuleId = sorted.mapIndexed { i, r -> r.id to i }.toMap())
            else edit.copy(rules = sorted.mapIndexed { i, r -> r.copy(order = i) })
    }

    fun reset(inherit: Boolean) {
        if (busy) return
        edit = edit.copy(
            inherit = inherit || edit.inherit, rules = if (inherit) emptyList() else edit.rules,
            orderByRuleId = emptyMap(), enabledByRuleId = emptyMap(),
        )
    }

    fun openRule(row: ContentRegexRule? = null) {
        if (busy) return
        val rule = row ?: ContentRegexRule(UUID.randomUUID().toString(), order = (rows.maxOfOrNull { it.order } ?: -1) + 1)
        original = RuleFields(rule)
        fields = original
        problem = null
    }

    fun closeRule() {
        if (busy) return
        original = null
        fields = null
        problem = null
    }

    fun applyRule() {
        if (readOnly) return
        run {
            val rule = checkNotNull(fields).validated()
            core.validateContentRegexRule(rule)
            val old = source.find { it.id == rule.id }
            // Session switches and position override the source without leaking into the copy.
            val local = if (old != null && session) rule.copy(enabled = old.enabled, order = old.order) else rule
            val updated = if (old == null) source + local else source.map { if (it.id == local.id) local else it }
            val before = rows
            var next = edit.copy(rules = updated, inherit = false)
            if (session && old == null && edit.orderByRuleId.isNotEmpty()) {
                next = next.copy(orderByRuleId = (before + rule).mapIndexed { i, r -> r.id to i }.toMap())
            }
            if (session && old != null && old.enabled != rule.enabled) {
                next = next.copy(enabledByRuleId = next.enabledByRuleId + (rule.id to rule.enabled))
            } else if (session) next = next.copy(enabledByRuleId = next.enabledByRuleId - rule.id)
            edit = next
            fields = null
            original = null
        }
    }

    fun remove(key: String) {
        if (busy || global(key)) return
        edit = edit.copy(rules = source.filterNot { it.id == key }, inherit = false,
            enabledByRuleId = edit.enabledByRuleId - key, orderByRuleId = edit.orderByRuleId - key)
        closeRule()
    }

    fun showTrial(open: Boolean) {
        if (busy) return
        trial = open
        result = null
        problem = null
    }

    fun updateSample(next: RuleSample) {
        if (busy) return
        sample = next
        result = null
        problem = null
    }

    fun latest() = run {
        val last = core.observeMessages(checkNotNull(id), limit = 100).first().asSequence()
            .mapNotNull { it.selected }.filter { it.role == sample.role }
            .mapNotNull { if (sample.reasoning) it.reasoningContent else it.content }
            .firstOrNull { it.isNotBlank() } ?: throw StError.Validation("最近 100 条消息里没有对应的内容")
        sample = sample.copy(text = last, opening = false)
        result = null
    }

    fun preview() = run {
        result = null
        val (text, role, reasoning, opening) = sample
        if (text.isEmpty()) throw StError.Validation("请输入试运行文本")
        if (text.length > 10000) throw StError.Validation("样例超过 10000 个字符，请截取需要测试的片段")
        val one = fields?.validated()?.copy(enabled = true)
        result = if (one != null) core.previewContentRegexRule(one, text, role, reasoning, opening)
            else core.previewContentRegexEdit(checkNotNull(snapshot), checkedEdit(), text, role, reasoning, opening)
    }
}
