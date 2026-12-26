package com.simpletavern.app.stage.pages

import com.simpletavern.app.stage.session.ModelSettings
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import org.json.JSONObject

/** Everything in this view belongs to a single chat, except the explicitly local model setting. */
internal interface StateActivitySource {
    val chatId: String
    fun panel(): Flow<MvuPanelSnapshot?>
    fun logs(): Flow<List<MvuWorkLog>>
    fun active(): Flow<List<TaskSnapshot>>
    suspend fun tasks(): List<StateMaintenanceResult>
    suspend fun task(id: String): StateMaintenanceResult
    suspend fun records(): List<ContentRegexRecord>
    suspend fun rules(): ContentRegexSnapshot
    suspend fun scan(panel: MvuPanelSnapshot, rules: ContentRegexSnapshot): ContentRegexScan
    suspend fun current(messageId: String): ContentRegexRecord?
    suspend fun models(panel: MvuPanelSnapshot): List<String>
    suspend fun save(panel: MvuPanelSnapshot, model: String?): MvuPanelSnapshot
    suspend fun start(panel: MvuPanelSnapshot): TaskSnapshot
    suspend fun stop(id: String)
}

internal class ChatStateActivity(private val core: SimpleTavernCore, override val chatId: String) : StateActivitySource {
    override fun panel() = core.observeMvuPanel(chatId)
    override fun logs() = core.observeMvuLogs(chatId, 100)
    override fun active() = core.observeActiveTasks()
    override suspend fun tasks() = core.listStateMaintenance(chatId, 30)
    override suspend fun task(id: String) = core.getStateMaintenance(id)
    override suspend fun records() = core.listContentRegexRecords(chatId, 50)
    override suspend fun rules() = core.loadContentRegex(ContentRegexScope.SESSION, chatId)
    override suspend fun scan(panel: MvuPanelSnapshot, rules: ContentRegexSnapshot) = core.scanContentRegex(panel, rules)
    // Unlike pendingContentRegex this is a read-only validation, even for obsolete queue entries.
    override suspend fun current(messageId: String) = core.getContentRegexRecord(chatId, messageId)
    override suspend fun models(panel: MvuPanelSnapshot): List<String> {
        if (panel.chatId != chatId || panel.readOnly || panel.sourceNamespace != null) return emptyList()
        val id = panel.presetId ?: return core.defaultConnection().let { listOf(it.model) + it.candidates }
        return ModelSettings.presets(core).firstOrNull { it.id == id && !it.imported }?.models.orEmpty()
    }

    override suspend fun save(panel: MvuPanelSnapshot, model: String?) = core.saveMvuProvider(panel, model)
    override suspend fun start(panel: MvuPanelSnapshot) = core.startMvuOnly(panel)
    override suspend fun stop(id: String) { core.stopTask(id) }
}

// Don't forward server errors, model text, raw tool arguments/results or serialized rules to Compose.
private val sensitive = Regex(
    """(?i)https?://|://|bearer\b|authorization|cookie|password|passwd|secret|token\s*["']?\s*[:=]|""" +
        """api[-_ ]?key|private[-_ ]?key|access[-_ ]?key|密钥|令牌|密码|sk-[\w-]{6}|AIza[\w-]{10}|""" +
        """[a-z0-9_+=]{32}|[\u202a-\u202e\u2066-\u2069]""",
)

internal fun stateText(raw: String, limit: Int = 512): String {
    if (raw.length > 8192 || sensitive.containsMatchIn(raw)) return "已隐藏敏感内容"
    return raw.take(limit).trim().ifBlank { "（空）" } + if (raw.length > limit) "…" else ""
}

internal fun validStateModel(value: String) = value.length <= 512 &&
    value.none { it.isISOControl() } && !sensitive.containsMatchIn(value)

private val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
internal fun stateTime(iso: String): String = try {
    stamp.format(Instant.parse(iso).atZone(ZoneId.systemDefault()))
} catch (_: Exception) { "时间未知" }

private fun failureHint(raw: String?) = when {
    raw == null -> "未能完成更新，请检查状态设置和模型连接。"
    "no pending regex" in raw -> "没有待处理的提取记录，请检查正文规则或重新扫描。"
    "no completed messages" in raw -> "会话还没有完整的消息，请先发送消息。"
    "changed" in raw || "stale" in raw || "conflict" in raw -> "会话或规则已变化，请按最新内容重新更新。"
    "budget" in raw -> "本次内容超出限制，请缩短输入或减少规则。"
    "disabled" in raw -> "状态功能已关闭，请先检查会话设置。"
    else -> "更新失败，请检查模型连接、授权和工具支持。"
}

internal data class StateEvent(
    val time: String, val label: String, val summary: String, val taskId: String? = null, val error: Boolean = false,
)

private val queuedId = Regex("""state task ([a-zA-Z0-9_-]{1,128}) queued""")
internal fun MvuWorkLog.asEvent(): StateEvent {
    val time = stateTime(timestamp)
    val fields = detailJson?.takeIf { it.length <= 250_000 && it.startsWith('{') }
        ?.let { runCatching { JSONObject(it) }.getOrNull() }
    val task = (fields?.opt("taskId") as? String)?.takeIf { it.isNotBlank() && it.length <= 128 }
        ?: queuedId.matchEntire(summary)?.groupValues?.get(1)
    val count = fields?.optInt("toolCount", -1)?.takeIf { it >= 0 }
    val segment = fields?.optInt("segment", -1)?.takeIf { it > 0 }
    return when (eventType) {
        "manual" -> StateEvent(time, "保存", summary.takeIf { it.matches(Regex("""手动保存(?:状态|图谱)，第 \d{1,10} 版""")) }
            ?: "手动保存状态表")
        "queued" -> StateEvent(time, "排队", "维护任务已加入队列", task)
        "succeeded" -> StateEvent(time, "完成", buildList {
            add(if (fields?.optBoolean("historyRebuild") == true) "历史重建完成" else "维护完成")
            if (count != null) add("调用 ${count} 次")
            if (fields?.optBoolean("rulesApplied") == true) add("规则已更新")
        }.joinToString(" · "), task)
        "failed" -> StateEvent(time, "失败", failureHint(summary), task, true)
        "stopped" -> StateEvent(time, "停止", "已停止维护任务", task)
        "interrupted" -> StateEvent(time, "中断", "维护任务意外中断", task, true)
        "history_segment_complete" -> StateEvent(time, "重建",
            segment?.let { "第 $it 段草稿已完成" } ?: "分段草稿已完成", task)
        "auto_queue_paused" -> StateEvent(time, "暂停", "提取队列暂停，等待下次扫描或生成")
        "auto_signal_failed" -> StateEvent(time, "失败", "自动维护未能加入队列", error = true)
        "auto_summary_failed" -> StateEvent(time, "失败", "自动摘要未能加入队列", error = true)
        else -> StateEvent(time, "记录", "其他工作记录", task)
    }
}

internal data class StateRun(
    val id: String, val title: String, val status: TaskStatus, val single: Boolean, val automatic: Boolean, val history: Boolean,
    val created: String, val updated: String, val progress: String, val result: String, val hint: String?,
    val tools: List<String>, val extractions: List<StateExtraction>,
) {
    // A queued automatic update can still be coalesced with a graph update by the core.
    val canStop get() = single && (!automatic || status != TaskStatus.QUEUED) &&
        status in setOf(TaskStatus.QUEUED, TaskStatus.RUNNING, TaskStatus.AWAITING_APPROVAL)
    val canRetry get() = single && status in setOf(TaskStatus.FAILED, TaskStatus.STOPPED, TaskStatus.INTERRUPTED)
    val label get() = when (status) {
        TaskStatus.QUEUED -> "排队中"
        TaskStatus.RUNNING -> "进行中"
        TaskStatus.AWAITING_APPROVAL -> "等待审批"
        TaskStatus.STOPPING -> "正在停止"
        TaskStatus.SUCCEEDED -> "已完成"
        TaskStatus.FAILED -> "失败"
        TaskStatus.STOPPED -> "已停止"
        TaskStatus.INTERRUPTED -> "已中断"
    }
}

private fun StateToolRecord.label(): String {
    val label = when (name) {
        "mvu_get_session_state" -> "读取状态"
        "mvu_get_chat_context" -> "读取消息"
        "mvu_define_table" -> "定义状态表"
        "mvu_set_cell" -> "写入单元格"
        "chat_content_regex_manage" -> "管理会话规则"
        "character_content_regex_manage" -> "管理角色规则"
        "read_mvu_logs" -> "读取工作日志"
        "kg_upsert_entity", "kg_delete_entity", "kg_upsert_relation", "kg_get_context", "kg_query" -> "图谱工具"
        else -> "其他工具"
    }
    return label + when (runCatching { JSONObject(resultJson).opt("ok") }.getOrNull()) {
        true -> " · 成功"
        false -> " · 未通过"
        else -> ""
    }
}

internal fun StateMaintenanceResult.forChat(chat: String, id: String = task.id, graph: Boolean = false): StateRun? = with(progress) {
    if (task.chatId != chat || chatId != chat || task.id != id || taskId != id) return null
    if (graph) {
        if (!maintainKg || maintainMvu || task.kind != TaskKind.KG_UPDATE) return null
    } else if (task.kind != TaskKind.MVU_UPDATE || !maintainMvu) return null
    val scope = if (graph) "图谱" else if (maintainKg) "状态与图谱" else "状态"
    val title = when {
        historyRebuild -> "重建$scope"
        automatic -> "自动更新$scope"
        else -> "手动更新$scope"
    }
    val stats = buildList {
        if (historyRebuild) add("完成 $completedSegments / $totalSegments 段 · 调用 $historyToolCallCount 次")
        else add("消息 ${sourceMessageIds.size} 条 · 调用 ${toolRecords.size} 次")
        if (!task.status.isTerminal && partialText.isNotEmpty()) {
            add("已接收 ${partialText.codePointCount(0, partialText.length)} 个字符")
        }
    }.joinToString(" · ")
    val applied = when {
        !task.status.isTerminal -> "正在处理草稿"
        task.status != TaskStatus.SUCCEEDED -> "草稿未提交"
        graph -> appliedKgVersion?.let { "已提交图谱版本 $it" } ?: "图谱未变更"
        appliedMvuVersion != null -> "已提交状态版本 $appliedMvuVersion"
        else -> "状态表未变更"
    }
    val result = buildList {
        add(applied)
        if (task.status == TaskStatus.SUCCEEDED) {
            if (draftRegex?.applied == true) add("正文规则已更新")
            if (!graph && maintainKg && appliedKgVersion != null) add("已提交图谱版本 $appliedKgVersion")
        }
    }.joinToString(" · ")
    StateRun(id, title, task.status, (graph || !maintainKg) && !historyRebuild, automatic, historyRebuild,
        stateTime(task.createdAt), stateTime(task.updatedAt), stats, result,
        if (task.status == TaskStatus.FAILED) failureHint(task.errorMessage) else null,
        toolRecords.map { it.label() }, regexRecords.filter { it.chatId == chat }.map { it.extraction() })
}

internal data class StateExtraction(
    val id: String, val revision: Long, val title: String, val time: String, val status: String,
    val count: Int, val errors: Int, val items: List<Pair<String, String>>, val taskId: String?,
)

internal fun ContentRegexRecord.extraction(details: Boolean = true): StateExtraction {
    val status = when (queueStatus) {
        "pending" -> "待处理"
        "consumed" -> "已使用"
        "stale" -> "已过期"
        "empty" -> "无提取"
        else -> "状态未知"
    }
    val items = output.extractedItems
    return StateExtraction(messageId, revision, "消息 #$orderIndex", stateTime(updatedAt), status,
        items.size, output.errors.size, if (!details) emptyList() else items.take(100).map {
            stateText(it.ruleName, 80) to stateText(it.value)
        }, consumedByTaskId)
}

internal data class StateWork(val run: StateRun?, val generating: Boolean, val maintaining: Boolean)

/** Use active task revisions as the progress signal. Do not poll the whole history during streaming. */
internal fun StateActivitySource.running(graph: Boolean = false) = active().map { all ->
    val local = all.filter { it.chatId == chatId && !it.status.isTerminal }
    val kind = if (graph) TaskKind.KG_UPDATE else TaskKind.MVU_UPDATE
    val update = local.filter { it.kind == kind }.sortedBy { it.status == TaskStatus.QUEUED }.firstOrNull()
    Triple(update, local.any { it.kind == TaskKind.CHAT_GENERATION || it.kind == TaskKind.GROUP_GENERATION },
        local.any { it.kind == TaskKind.KG_UPDATE || it.kind == TaskKind.MVU_UPDATE })
}.distinctUntilChanged().conflate().map { (active, generating, maintaining) ->
    val run = active?.let { task(it.id).forChat(chatId, it.id, graph)?.takeUnless { result -> result.status.isTerminal } }
    StateWork(run, generating, maintaining)
}.flowOn(Dispatchers.IO)

internal data class StateScanReport(val rows: List<StateExtraction>, val newHits: Set<String>) {
    val hits = rows.filter { it.id in newHits }.sumOf { it.count }
    val errors = rows.sumOf { it.errors }
}

internal fun ContentRegexScan.report(chatId: String): StateScanReport {
    val local = records.filter { it.chatId == chatId }
    val fresh = local.filter { it.messageId in writtenIds && it.queueStatus == "pending" }
        .map { it.messageId }.toSet()
    val rows = local.sortedWith(compareByDescending<ContentRegexRecord> { it.messageId in fresh }
        .thenByDescending { it.orderIndex }).map { it.extraction(details = false) }
    return StateScanReport(rows, fresh)
}

internal suspend fun StateActivitySource.stopSingle(id: String) {
    val latest = task(id).forChat(chatId, id)
    if (latest?.canStop != true) throw StError.Conflict("state task changed")
    stop(id)
}
