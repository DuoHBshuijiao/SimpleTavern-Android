package com.simpletavern.app.stage.pages

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.simpletavern.app.stage.ledger.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

@Composable
internal fun GraphActivity(d: GraphDraft, read: GraphRead) {
    if (d.mode == GraphPageMode.LOGS) {
        StateActivityPage(d.core, d.chatId, onClose = d::back)
        return
    }
    val source = remember(d) { ChatStateActivity(d.core, d.chatId) }
    val current by key(d.generation) {
        remember(source) {
            source.running(graph = true).map { Result.success(it) }.catch { emit(Result.failure(it)) }
        }.collectAsStateWithLifecycle(initialValue = null)
    }
    val activity = current?.getOrNull()
    val active = activity?.run
    val panel = read.result.panel
    val reason = when {
        current == null -> "正在检查更新任务…"
        activity == null -> "无法读取更新任务，请重新打开。"
        d.failure != null -> d.failure
        !read.editable -> "请先启用会话状态。"
        !read.result.enabled -> "请先在图谱设置中开启知识图谱。"
        activity.generating -> "请等待当前回复结束。"
        active == null && (activity.maintaining || panel.running) -> "已有维护任务在进行，请在工作记录中查看。"
        panel.model.isNullOrBlank() -> "请在工作记录中选择状态模型，并检查连接。"
        else -> null
    }
    val start = !d.busy && reason == null && active == null
    val screen = d.mode
    if (screen == GraphPageMode.CONFIRM || screen == GraphPageMode.STOP) {
        val stop = screen == GraphPageMode.STOP
        val allowed = if (stop) active != null && active.id == d.stopId && active.canStop && !panel.readOnly
            else start && !d.stale
        LedgerPage(if (stop) "停止图谱更新" else "更新图谱", "仅此会话", d::back) {
            if (stop) LedgerNote("停止后不提交本次图谱草稿。已经发送的请求仍可能计费。")
            else {
                BasicText(d.origin?.panel?.model?.let { stateText(it) } ?: "未配置状态模型", style = Ledger.body)
                LedgerNote("模型将读取最近 50 条消息窗口内已完成的正文、归属和现有图谱，可能新增、修改或移除实体和关系。状态表、情景记忆与正文规则保持不变。")
                LedgerNote("会向所选模型发送请求，可能产生费用。")
            }
            if (!allowed && !d.busy) LedgerNote(if (d.stale || stop) "任务或图谱已有变化，请返回核对。" else reason ?: "已有任务在进行。")
            d.problem?.let { BasicText(it, style = Ledger.error) }
            LedgerButtons {
                LedgerButton(if (stop) "确认停止" else "确认更新", danger = stop, selected = !stop,
                    enabled = allowed && !d.busy) { if (stop) d.cancelTask() else d.update() }
                LedgerButton("取消", enabled = !d.busy, onClick = d::back)
            }
        }
        return
    }
    val runs by produceState<Result<List<StateRun>>?>(null, source, d.generation, active?.id, panel.running) {
        value = try {
            Result.success(withContext(Dispatchers.IO) { source.tasks().mapNotNull { it.forChat(d.chatId, graph = true) } })
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { Result.failure(e) }
    }
    var expanded by remember { mutableStateOf<String?>(null) }
    LedgerPage("图谱更新", read.subtitle, d::back, scrollContent = false) {
        BookRows(Modifier.fillMaxSize()) {
            item {
                BasicText(panel.model?.let { stateText(it) } ?: "未配置状态模型", style = Ledger.body)
                LedgerNote("使用状态模型单独更新图谱。自动联动的任务请查看状态工作记录。")
                LedgerButtons {
                    if (active == null) LedgerButton("更新图谱", selected = true, enabled = start, onClick = d::confirm)
                    LedgerButton("工作记录", onClick = d::logs)
                }
                reason?.let { LedgerNote(it) }
                active?.let {
                    LedgerSection("本次更新")
                    WorkDetail(it, false, panel.readOnly, { d.stop(it.id) }, {})
                }
                LedgerSection("最近任务")
                when {
                    runs == null -> LedgerNote("正在读取…")
                    runs?.isFailure == true -> LedgerButton("重新读取", onClick = d::retry)
                    runs?.getOrNull()?.none { it.status.isTerminal } == true -> LedgerNote("还没有已结束的图谱任务。")
                }
            }
            items(runs?.getOrNull().orEmpty().filter { it.status.isTerminal }, key = { it.id }) { job ->
                val picked = expanded == job.id
                LedgerRow("${job.title} · ${job.label}", job.updated, picked) { expanded = if (picked) null else job.id }
                if (picked) WorkDetail(job, start, panel.readOnly, {}, d::confirm)
            }
        }
    }
}
