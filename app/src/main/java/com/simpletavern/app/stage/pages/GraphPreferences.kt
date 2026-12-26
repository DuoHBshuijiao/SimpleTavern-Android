package com.simpletavern.app.stage.pages

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.core.model.*
import kotlinx.coroutines.*

private val graphPositions = listOf(
    null to "末条助手消息后", "before_system" to "系统提示词前", "after_system" to "系统提示词后",
    "depth" to "按深度插入", "before_last" to "指定角色的最新消息前",
)
private val graphRoles = mapOf("assistant" to "助手", "user" to "用户", "system" to "系统", "tool" to "工具")

@Composable
internal fun GraphPreferences(d: GraphDraft, current: GraphRead) {
    val initial = checkNotNull(d.origin)
    val scroll = rememberScrollState()
    if (d.mode == GraphPageMode.PREVIEW) {
        GraphContextPage(d, initial)
        return
    }
    val writable = current.editable && !d.stale && !d.busy
    if (d.mode == GraphPageMode.CLEAR) {
        LedgerPage("清空图谱", "仅此会话 · 版本 ${initial.version}", d::back) {
            LedgerSection("确认删除全部实体和关系？")
            LedgerNote("将清空${current.index.counts}。此操作无法撤销。消息、状态表和情景记忆都会保留。")
            LedgerNote("图谱开关保持不变。保持开启时，今后的自动维护可能再次写入数据。")
            GraphProblem(d)
            LedgerButtons {
                LedgerButton("确认清空", danger = true, enabled = writable && !current.result.panel.running) {
                    d.saveGraph(KnowledgeGraph(initial.chatId), null)
                }
                LedgerButton("取消", enabled = !d.busy, onClick = d::back)
            }
        }
        return
    }
    val options = d.options
    val enabled = options.enabled != false
    val valid = d.validDepth
    LedgerPage("图谱设置", "仅此会话 · 版本 ${initial.version}", d::back,
        dirty = d.dirty && !d.busy, onSave = if (initial.panel.enabled && !initial.panel.readOnly) d::saveOptions else null,
        scrollContent = false) {
        GraphProblem(d)
        Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(bottom = 32.dp)) {
            if (!current.editable) {
                LedgerNote(if (initial.panel.readOnly) "导入会话与角色来源不同，只能查看已保存的图谱。"
                    else "请先在角色卡或群聊设置中启用状态更新。已保存的图谱仍可查看。")
                return@Column
            }
            Row(Modifier.fillMaxWidth().toggleable(enabled, enabled = writable, role = Role.Switch) {
                d.options = options.copy(enabled = it)
            }.heightIn(min = 56.dp).padding(horizontal = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicText("启用知识图谱", Modifier.weight(1f), style = Ledger.body)
                SettingSwitch(enabled)
            }
            LedgerNote(when {
                !enabled -> "关闭后保留本地数据，发送消息时不使用图谱，也不再自动维护。"
                options.enabled == null -> "跟随默认设置，当前开启。回复后可能自动调用模型维护图谱，产生额外费用。"
                else -> "发送消息时使用图谱。回复后可能自动调用模型维护图谱，产生额外费用。"
            })
            if (options.enabled != null) LedgerButton("恢复默认开启", enabled = writable) {
                d.options = options.copy(enabled = null)
            }
            LedgerSection("更新与记录")
            if (d.dirty) LedgerNote("保存设置后可更新或清空图谱。")
            else LedgerRow("图谱更新与任务", initial.panel.model?.let { stateText(it) } ?: "查看进度、模型与工作记录",
                onClick = if (writable) d::tasks else null)
            LedgerSection("插入位置")
            val position = options.position?.takeUnless { it == "legacy" }
            graphPositions.forEach { (key, label) ->
                val checked = position == key
                LedgerRow(if (checked) "$label · 已选" else label, picked = checked, onClick = if (writable) ({
                    d.options = options.copy(position = key)
                    if (key != "depth" && !valid) d.depth = initial.settings.depth.toString()
                }) else null)
                if (checked && key == "depth") {
                    LedgerField("距末尾消息数", d.depth, { if (writable) d.depth = it.take(10) },
                        hint = "默认 5", singleLine = true, numeric = true)
                    if (!valid) BasicText("请输入 0 至 10000 的整数", style = Ledger.error)
                    else LedgerNote("0 表示放在最后。工具调用和结果会保留在一起。")
                }
                if (checked && key == "before_last") LedgerButtons {
                    graphRoles.filterKeys { it != "tool" }.forEach { (role, name) ->
                        LedgerButton(name, selected = role == options.role, enabled = writable) {
                            d.options = options.copy(role = role)
                        }
                    }
                }
            }
            LedgerButtons { LedgerButton("预览上下文", selected = true, enabled = writable && valid, onClick = d::preview) }
            LedgerNote("按当前选项在本地预览，不保存，也不请求模型。")
            if (initial.graph.entities.isNotEmpty() || initial.graph.relations.isNotEmpty()) {
                LedgerSection("数据管理")
                if (current.result.panel.running) LedgerNote("请在维护结束后清空图谱。")
                LedgerButton("清空图谱", danger = true, enabled = writable && !d.dirty && !current.result.panel.running,
                    onClick = d::clear)
            }
        }
    }
}

@Composable
private fun GraphProblem(d: GraphDraft) {
    val hint = if (d.stale) "图谱或会话设置已变化，已保留你的草稿。请核对后关闭并重新打开。" else d.problem
    hint?.let { BasicText(it, style = Ledger.error) }
}

private data class ContextExcerpt(val title: String, val position: String?, val lines: List<String>)

private fun GraphPreview.excerpt(settings: GraphSettings): ContextExcerpt {
    val index = messageIndex
    if (!context.injectedKg || index == null || text == null) {
        val hint = when {
            settings.enabled == false -> "知识图谱已关闭。"
            "knowledge_graph_anchor_missing" in context.truncationNotes -> "当前消息中没有符合条件的插入位置，请换一个位置。"
            else -> "没有可插入的图谱内容。"
        }
        return ContextExcerpt("未插入图谱", hint, emptyList())
    }
    val messages = context.messages
    val roles = (maxOf(0, index - 1)..minOf(index + 1, messages.lastIndex)).joinToString(" → ") {
        val role = graphRoles[messages[it].role.name].orEmpty()
        if (it == index) "$role（含图谱）" else role
    }
    return ContextExcerpt("第 ${index + 1} / ${messages.size} 条消息", roles, text.orEmpty().lines())
}

@Composable
private fun GraphContextPage(d: GraphDraft, expected: GraphSnapshot) {
    val settings = d.effectiveOptions
    val result by produceState<Result<ContextExcerpt>?>(null, expected, settings, d.stale) {
        if (!d.stale) {
            value = try {
                Result.success(withContext(Dispatchers.Default) { d.core.previewGraph(expected, settings).excerpt(settings) })
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { Result.failure(e) }
        }
    }
    val preview = result?.getOrNull()
    LedgerPage("上下文预览", "仅本地 · ${if (d.dirty) "未保存设置" else "当前设置"}", d::back, scrollContent = false) {
        when {
            d.stale -> GraphProblem(d)
            result == null -> LedgerNote("正在组装当前上下文…")
            preview == null -> LedgerNote("预览失败，请返回检查会话和图谱设置。")
            else -> BookRows(Modifier.fillMaxSize(), gap = 0) {
                item {
                    LedgerSection(preview.title)
                    preview.position?.let { LedgerNote(it) }
                    if (preview.lines.isNotEmpty()) LedgerNote("以下是本次组装的图谱内容，消息位置随上下文变化。")
                }
                itemsIndexed(preview.lines) { _, line ->
                    SelectionContainer { BasicText(line, Modifier.padding(horizontal = 4.dp, vertical = 2.dp), style = Ledger.body) }
                }
            }
        }
    }
}
