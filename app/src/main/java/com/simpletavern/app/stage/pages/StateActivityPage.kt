package com.simpletavern.app.stage.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

@Composable
internal fun StateActivityPage(
    core: SimpleTavernCore, chatId: String, requestUpdate: Boolean = false, onClose: () -> Unit,
) {
    StateActivityContent(remember(core, chatId) { ChatStateActivity(core, chatId) }, requestUpdate, onClose)
}

private enum class WorkTab(val label: String) { LOG("工作日志"), TASK("更新任务"), REGEX("正则提取") }

private sealed interface WorkPage {
    data object Home : WorkPage
    data class Task(val id: String) : WorkPage
    data class Model(val expected: MvuPanelSnapshot) : WorkPage
    data class Confirm(val expected: MvuPanelSnapshot, val retry: String? = null, val direct: Boolean = false) : WorkPage
    data class Stop(val run: StateRun, val from: WorkPage) : WorkPage
    data class Scan(val expected: MvuPanelSnapshot) : WorkPage
    data class Scanned(val report: StateScanReport) : WorkPage
    data class Extraction(val record: StateExtraction, val from: WorkPage = Home) : WorkPage
}

@Composable
private fun <T> activityData(vararg inputs: Any?, read: () -> Flow<T>): Result<T>? = key(inputs.asList()) {
    val stream = remember {
        flow { emitAll(read()) }.map { Result.success(it) }.catch { emit(Result.failure(it)) }.flowOn(Dispatchers.IO)
    }
    stream.collectAsStateWithLifecycle(initialValue = null).value
}

@Composable
private fun ActivityProblem(message: String, retry: () -> Unit) {
    BasicText(message, style = Ledger.error)
    LedgerButtons { LedgerButton("重新加载", onClick = retry) }
}

@Composable
internal fun StateActivityContent(source: StateActivitySource, requestUpdate: Boolean, onClose: () -> Unit) =
    key(source.chatId) { StateActivityBody(source, requestUpdate, onClose) }

@Composable
private fun StateActivityBody(source: StateActivitySource, requestUpdate: Boolean, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var tab by rememberSaveable { mutableStateOf(WorkTab.LOG) }
    var page by remember { mutableStateOf<WorkPage>(WorkPage.Home) }
    var direct by rememberSaveable { mutableStateOf(requestUpdate) }
    var revision by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val panelRead = activityData(source, revision) { source.panel() }
    val activeRead = activityData(source, revision) { source.running() }
    val panel = panelRead?.getOrNull()?.takeIf { it.chatId == source.chatId }
    val work = activeRead?.getOrNull()
    val active = work?.run

    fun open(next: WorkPage) {
        if (!busy) {
            problem = null
            page = next
        }
    }
    fun change(failure: String, block: suspend () -> WorkPage) {
        if (busy) return
        busy = true
        problem = null
        scope.launch {
            try {
                page = withContext(Dispatchers.IO) { block() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: StError.Conflict) {
                problem = "会话、任务或模型已变化，请返回后重新确认。"
            } catch (_: Exception) {
                problem = failure
            } finally {
                busy = false
            }
        }
    }
    if (panel == null) {
        LedgerPage("状态工作记录", null, { if (!busy) onClose() }) {
            when {
                panelRead == null -> LedgerNote("正在读取会话…")
                panelRead.isFailure -> ActivityProblem("暂时无法读取会话。") { revision++ }
                else -> LedgerNote("会话已移除或不支持状态更新。")
            }
        }
        return
    }

    val scanBlocker = when {
        panel.readOnly -> "角色与会话来源不同，仅能查看工作记录。"
        !panel.enabled -> "此会话已关闭状态更新。"
        work == null -> "正在核对任务状态。"
        work.generating -> "请等待本次回复生成完毕。"
        work.maintaining || panel.running -> "请等待本次维护结束。"
        else -> null
    }
    val blocker = scanBlocker ?: when {
        panel.model.isNullOrBlank() && panel.sourceNamespace == null -> "请先选择模型。若仍没有可用连接，请检查会话的模型预设。"
        panel.model.isNullOrBlank() -> "请检查来源会话的模型预设和连接。"
        panel.mode !in setOf("regex", "directive") -> "请先选择有效的状态更新模式。"
        else -> null
    }
    LaunchedEffect(direct, panel, work != null) {
        if (direct && work != null) {
            direct = false
            if (blocker == null) page = WorkPage.Confirm(panel, direct = true)
        }
    }

    when (val screen = page) {
        WorkPage.Home -> LedgerPage("状态工作记录", panel.modeLabel(), { if (!busy) onClose() }, scrollContent = false) {
            val log = if (tab == WorkTab.LOG) activityData(source, revision) {
                source.logs().map { rows -> rows.filter { it.chatId == source.chatId }.map { it.asEvent() } }
            } else null
            val tasks = if (tab == WorkTab.TASK) activityData<List<StateRun>>(source, revision, active?.id, panel.running) {
                flow<List<StateRun>> { emit(source.tasks().mapNotNull { it.forChat(source.chatId) }) }
            } else null
            val extractions = if (tab == WorkTab.REGEX) activityData<List<StateExtraction>>(source, revision, active?.id, panel.revision) {
                flow<List<StateExtraction>> { emit(source.records().filter { it.chatId == source.chatId }.map { it.extraction(details = false) }) }
            } else null
            val currentRead = log ?: tasks ?: extractions
            LazyColumn(state = listState, contentPadding = PaddingValues(bottom = 36.dp)) {
                item {
                    ModelLabel(panel)
                    LedgerButtons {
                        if (active?.canStop == true && !panel.readOnly) {
                            LedgerButton("停止更新", danger = true) { open(WorkPage.Stop(active, WorkPage.Home)) }
                        } else if (panel.enabled && !panel.running && active == null) {
                            LedgerButton("更新状态", enabled = blocker == null, selected = true) {
                                open(WorkPage.Confirm(panel))
                            }
                        }
                        if (panel.sourceNamespace == null && !panel.readOnly) {
                            LedgerButton("选择模型", enabled = !panel.running && active == null) { open(WorkPage.Model(panel)) }
                        }
                    }
                    if (activeRead?.isFailure == true) ActivityProblem("无法读取当前进度。") { revision++ }
                    if (active != null) {
                        LedgerRow("${active.title} · ${active.label}", active.progress, picked = true) {
                            open(WorkPage.Task(active.id))
                        }
                    } else if (blocker != null) LedgerNote(blocker)
                    Row(Modifier.fillMaxWidth().selectableGroup(), verticalAlignment = Alignment.Bottom) {
                        WorkTab.entries.forEach { option ->
                            val picked = tab == option
                            Column(Modifier.weight(1f).selectable(picked, role = Role.Tab) { tab = option },
                                horizontalAlignment = Alignment.CenterHorizontally) {
                                Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                                    BasicText(option.label, style = (if (picked) Ledger.section else Ledger.body.copy(color = Ledger.muted))
                                        .copy(textAlign = TextAlign.Center))
                                }
                                Box(Modifier.width(36.dp).height(2.dp).background(if (picked) Ledger.accent else Ledger.paper))
                            }
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(1.dp).background(Ledger.rule))
                    when {
                        currentRead == null -> LedgerNote("正在读取…")
                        currentRead.isFailure -> ActivityProblem("记录读取失败。") { revision++ }
                    }
                }
                log?.getOrNull()?.let { rows ->
                    if (rows.isEmpty()) item { LedgerNote("还没有工作日志。更新状态后，可在这里查看执行过程。") }
                    rows.groupBy { it.time.substringBefore(' ') }.forEach { (date, events) ->
                        item { LedgerNote(date, Modifier.padding(top = 10.dp)) }
                        items(events) { event -> WorkEventRow(event) { open(WorkPage.Task(it)) } }
                    }
                    if (rows.size == 100) item { LedgerNote("显示最近 100 条日志。") }
                }
                tasks?.getOrNull()?.let { rows ->
                    if (rows.isEmpty()) item { LedgerNote("还没有更新任务。") }
                    items(rows, key = { it.id }) { saved ->
                        val run = active?.takeIf { it.id == saved.id } ?: saved
                        LedgerRow("${run.title} · ${run.label}", "${run.created}\n${run.progress}") {
                            open(WorkPage.Task(run.id))
                        }
                    }
                    if (rows.isNotEmpty()) item { LedgerNote("显示最近 30 次维护中的状态任务。") }
                }
                extractions?.getOrNull()?.let { rows ->
                    item {
                        if (panel.enabled && !panel.readOnly) LedgerButtons {
                            LedgerButton("扫描消息", enabled = scanBlocker == null) { open(WorkPage.Scan(panel)) }
                        }
                        if (rows.isEmpty()) LedgerNote("还没有提取记录。")
                    }
                    items(rows, key = { it.id }) { record ->
                        LedgerRow("${record.title} · ${record.status}", "${record.time}\n${record.summary()}") {
                            open(WorkPage.Extraction(record))
                        }
                    }
                    if (rows.isNotEmpty()) item { LedgerNote("按消息顺序显示最近 50 条记录。打开后核对当前规则。") }
                }
            }
        }
        is WorkPage.Scan -> ScanConfirmation(source, screen.expected, panel, scanBlocker, busy, problem,
            back = { open(WorkPage.Home) },
            scan = { rules ->
                change("扫描未完成，请返回检查已保存的记录和正文规则。") {
                    WorkPage.Scanned(source.scan(screen.expected, rules).report(source.chatId))
                }
            })
        is WorkPage.Scanned -> ScanResults(screen.report, back = { open(WorkPage.Home) }) {
            open(WorkPage.Extraction(it, screen))
        }
        is WorkPage.Model -> ModelEditor(source, screen.expected, panel, busy, problem,
            close = { open(WorkPage.Home) },
            save = { value ->
                change("未能保存模型，请检查模型名称。") {
                    source.save(screen.expected, value)
                    WorkPage.Home
                }
            })
        is WorkPage.Confirm -> {
            val back = {
                if (!busy) {
                    if (screen.direct) onClose() else open(screen.retry?.let { WorkPage.Task(it) } ?: WorkPage.Home)
                }
            }
            LedgerPage(if (screen.retry == null) "更新状态" else "重新更新状态", screen.expected.modeLabel(), back) {
                ModelLabel(screen.expected)
                LedgerSection("本次更新")
                if (screen.retry != null) LedgerNote("会根据最新消息和设置发起新请求，旧草稿不会继续写入。")
                LedgerNote(if (screen.expected.mode == "regex") "处理最早一条有效的待处理提取记录。没有记录时，任务会结束并提示原因。"
                    else "按当前指令和已完成的会话消息更新状态表。")
                LedgerNote("模型可读取会话内容，修改状态表、会话和角色的正文规则。角色规则可能影响其他会话。图谱和记忆保持不变。")
                LedgerNote("将向上方模型发送请求，可能产生费用。")
                val reason = blocker ?: if (panel.revision != screen.expected.revision || panel.state != screen.expected.state) "设置已变化，请返回重新确认。" else problem
                reason?.let { BasicText(it, style = Ledger.error) }
                LedgerButtons {
                    LedgerButton(if (busy) "正在提交…" else "确认更新", selected = true, enabled = !busy && reason == null) {
                        change("无法发起更新，请检查模型连接和会话状态。") {
                            WorkPage.Task(source.start(screen.expected).id)
                        }
                    }
                    LedgerButton("取消", enabled = !busy, onClick = back)
                }
            }
        }
        is WorkPage.Task -> {
            val current = active?.takeIf { it.id == screen.id }
            val result = if (current == null) activityData<StateRun?>(source, screen.id, revision, panel.running) {
                flow<StateRun?> { emit(source.task(screen.id).forChat(source.chatId, screen.id)) }
            } else null
            val entry = current ?: result?.getOrNull()
            LedgerPage("更新详情", entry?.title, { open(WorkPage.Home) }) {
                when {
                    entry != null -> WorkDetail(entry, blocker == null, panel.readOnly,
                        stop = { open(WorkPage.Stop(entry, screen)) },
                        retry = { open(WorkPage.Confirm(panel, entry.id)) })
                    result == null -> LedgerNote("正在读取任务…")
                    result.isFailure -> ActivityProblem("任务不可用，可能已被清理。") { revision++ }
                    else -> LedgerNote("这条记录没有可查看的状态任务。")
                }
            }
        }
        is WorkPage.Stop -> LedgerPage("停止更新", screen.run.title, { open(screen.from) }) {
            LedgerNote("停止后，本次未提交的状态和规则草稿将丢弃。已发出的请求仍可能计费。")
            problem?.let { BasicText(it, style = Ledger.error) }
            LedgerButtons {
                LedgerButton("确认停止", danger = true, enabled = !busy && !panel.readOnly && problem == null) {
                    change("未能停止更新，请返回查看最新进度。") {
                        source.stopSingle(screen.run.id)
                        WorkPage.Task(screen.run.id)
                    }
                }
                LedgerButton("取消", enabled = !busy) { open(screen.from) }
            }
        }
        is WorkPage.Extraction -> {
            val snapshot = screen.record
            val current = activityData(source, snapshot.id, revision, panel.revision) {
                flow {
                    emit(source.current(snapshot.id)?.takeIf { it.chatId == source.chatId && it.messageId == snapshot.id }?.extraction())
                }
            }
            val record = current?.getOrNull()
            LedgerPage("正则提取", snapshot.title, { open(screen.from) }) {
                when {
                    current == null -> LedgerNote("正在核对记录…")
                    current.isFailure -> ActivityProblem("无法读取提取记录。") { revision++ }
                    record == null -> LedgerNote("记录已过期或消息、规则发生变化，请重新扫描。")
                    else -> {
                        if (record.revision != snapshot.revision) LedgerNote("记录已变化，以下显示最新结果。")
                        LedgerRow(record.status, record.time)
                        ExtractionValues(record)
                        record.taskId?.let { id ->
                            LedgerButtons { LedgerButton("查看使用任务") { open(WorkPage.Task(id)) } }
                        }
                    }
                }
            }
        }
    }
}

private fun MvuPanelSnapshot.modeLabel() = when (mode) {
    "regex" -> "正则提取模式"
    "directive" -> "指令模式"
    else -> "未知更新模式"
}

@Composable
private fun ModelLabel(panel: MvuPanelSnapshot) {
    val origin = if (panel.sourceNamespace != null) "沿用来源设置" else if (panel.modelOverride != null) "本机指定" else "跟随默认"
    val preset = panel.presetName?.let { stateText(it, 72) } ?: if (panel.model != null) "默认连接" else "未找到连接"
    BasicText(panel.model?.let { stateText(it) } ?: "未配置状态模型", style = Ledger.body,
        modifier = Modifier.padding(start = 4.dp, top = 6.dp))
    LedgerNote("$preset · $origin")
}

@Composable
private fun ModelEditor(
    source: StateActivitySource, expected: MvuPanelSnapshot, panel: MvuPanelSnapshot, busy: Boolean,
    problem: String?, close: () -> Unit, save: (String?) -> Unit,
) {
    val original = expected.modelOverride.orEmpty()
    val hidden = !validStateModel(original)
    var value by remember { mutableStateOf(if (hidden) "" else original) }
    var edited by remember { mutableStateOf(false) }
    fun select(model: String) {
        if (!busy) {
            value = model
            edited = true
        }
    }
    val trimmed = value.trim()
    val result = activityData(source, expected.revision) {
        flow { emit(source.models(expected).filter { it.isNotBlank() && validStateModel(it) }.distinct()) }
    }
    val reason = when {
        panel.revision != expected.revision || panel.running -> "会话或设置已变化，请返回重新选择。"
        trimmed.length > 512 -> "模型名称最多 512 个字符。"
        !validStateModel(value) -> "这里只能填写模型名称，请移除地址、密钥或控制字符。"
        else -> problem
    }
    LedgerPage("状态模型", "本机设置", close, dirty = !busy && edited && trimmed != original,
        onSave = { if (reason == null) save(trimmed.ifEmpty { null }) }) {
        ModelLabel(expected)
        LedgerNote("保存后影响本机所有普通会话的状态更新。各会话仍使用自己的连接，聊天模型保持不变。")
        if (hidden && !edited) LedgerNote("现有名称已隐藏。可填写新模型，或选择跟随默认。")
        LedgerField("模型名称", value, ::select, hint = "留空跟随默认模型", singleLine = true)
        reason?.let { BasicText(it, style = Ledger.error, modifier = Modifier.padding(vertical = 8.dp)) }
        LedgerButtons {
            LedgerButton("跟随默认", selected = (!hidden || edited) && trimmed.isEmpty(), enabled = !busy) { select("") }
        }
        LedgerSection(if (expected.presetId == null) "默认连接中的模型" else "当前预设中的模型")
        val candidates = result?.getOrNull()
        when {
            result == null -> LedgerNote("正在读取…")
            candidates == null -> LedgerNote("未能读取候选模型，可手动填写模型名称。")
            candidates.isEmpty() -> LedgerNote("此连接没有提供模型列表，可手动填写模型名称。")
            else -> {
                var count by remember { mutableIntStateOf(12) }
                var query by remember { mutableStateOf("") }
                if (candidates.size > 12) {
                    LedgerField("筛选候选模型", query, { query = it }, hint = "输入名称中的文字", singleLine = true)
                }
                val found = remember(candidates, query) { candidates.filter { it.contains(query.trim(), ignoreCase = true) } }
                found.take(count).forEach { item ->
                    LedgerRow(item, picked = item == trimmed) { select(item) }
                }
                if (count < found.size) LedgerButton("显示更多") { count += 12 }
                if (found.isEmpty()) LedgerNote("没有匹配的模型。可在上方直接填写模型名称。")
            }
        }
    }
}

@Composable
private fun WorkEventRow(event: StateEvent, open: (String) -> Unit) {
    val action = if (event.taskId != null) Modifier.clickable(role = Role.Button, onClickLabel = "查看更新详情") {
        open(event.taskId)
    } else Modifier
    val ink = if (event.error) Ledger.red else Ledger.accent
    Row(Modifier.fillMaxWidth().then(action).heightIn(min = 52.dp).padding(horizontal = 4.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column {
            BasicText(event.label, style = Ledger.label.copy(color = ink))
            BasicText(event.time.substringAfter(' ', ""), style = Ledger.note)
        }
        BasicText(event.summary, Modifier.weight(1f), style = Ledger.body)
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(Ledger.rule))
}

@Composable
internal fun WorkDetail(entry: StateRun, canStart: Boolean, readOnly: Boolean, stop: () -> Unit, retry: () -> Unit) {
    BasicText("${entry.label} · ${entry.result}", style = if (entry.hint == null) Ledger.body else Ledger.body.copy(color = Ledger.red))
    LedgerNote(entry.progress)
    LedgerNote("开始  ${entry.created}\n最近更新  ${entry.updated}")
    entry.hint?.let { BasicText(it, style = Ledger.error) }
    when {
        !entry.single -> LedgerNote("涉及图谱或历史重建的任务在此只能查看。")
        entry.canStop && !readOnly -> LedgerButtons { LedgerButton("停止更新", danger = true, onClick = stop) }
        entry.canRetry && canStart -> LedgerButtons { LedgerButton("重试", selected = true, onClick = retry) }
    }
    if (entry.tools.isNotEmpty()) {
        LedgerSection(if (entry.history) "最近一段的工具调用" else "工具调用")
        entry.tools.forEachIndexed { index, label ->
            BasicText("${index + 1}.  $label", style = Ledger.body, modifier = Modifier.padding(vertical = 6.dp))
        }
    }
    entry.extractions.forEach { record ->
        LedgerSection("本次提取 · ${record.title}")
        ExtractionValues(record)
    }
}

private fun StateExtraction.summary() = "提取 $count 项" + if (errors > 0) " · $errors 条规则出错" else ""

@Composable
private fun ExtractionValues(record: StateExtraction) {
    LedgerNote(record.summary())
    record.items.forEach { (rule, value) ->
        LedgerSection(rule)
        BasicText(value, style = Ledger.body)
    }
    if (record.count > record.items.size) LedgerNote("这里只显示前 ${record.items.size} 项。")
}

@Composable
private fun ScanConfirmation(
    source: StateActivitySource, expected: MvuPanelSnapshot, panel: MvuPanelSnapshot, blocker: String?,
    busy: Boolean, problem: String?, back: () -> Unit, scan: (ContentRegexSnapshot) -> Unit,
) {
    val result = activityData(source) { flow { emit(source.rules()) } }
    val rules = result?.getOrNull()?.takeIf { it.scope == ContentRegexScope.SESSION && it.id == source.chatId }
    LedgerPage("扫描消息", "本地正则提取", back) {
        when {
            result == null -> LedgerNote("正在读取正文规则…")
            rules == null -> LedgerNote("无法读取正文规则，请返回检查会话设置。")
            else -> {
                val enabled = remember(rules) { rules.effectiveRules.filter { it.enabled } }
                val count = enabled.count { it.action.startsWith("extract") }
                // Match ContentRegexService.scanWindow, including per-rule depths and history extraction.
                val depth = maxOf(rules.edit.depth, enabled.maxOfOrNull {
                    if (it.scanAllHistory && it.action.startsWith("extract")) 500 else it.scanDepthOverride ?: rules.edit.depth
                } ?: 0)
                val reason = blocker ?: when {
                    panel.revision != expected.revision || panel.state != expected.state -> "会话已变化，请返回重新确认。"
                    count == 0 -> "没有启用提取规则，请先在正文规则中启用。"
                    else -> problem
                }
                BasicText("最多检查最近 $depth 条有效消息", style = Ledger.body)
                LedgerNote("默认深度 ${rules.edit.depth} 条 · 已启用 $count 条提取规则")
                LedgerNote("按各条规则的深度扫描当前分支，保存扫描记录，将新提取结果加入待处理队列。已生效的记录会复用。")
                LedgerNote("保留原消息，不会调用模型或更新状态表、图谱与记忆。")
                reason?.let { BasicText(it, style = Ledger.error) }
                LedgerButtons {
                    LedgerButton(if (busy) "正在扫描…" else "确认扫描", selected = true, enabled = !busy && reason == null) {
                        scan(rules)
                    }
                    LedgerButton("取消", enabled = !busy, onClick = back)
                }
            }
        }
    }
}

@Composable
private fun ScanResults(report: StateScanReport, back: () -> Unit, open: (StateExtraction) -> Unit) {
    LedgerPage("扫描结果", "已检查 ${report.rows.size} 条消息", back, scrollContent = false) {
        LazyColumn(contentPadding = PaddingValues(bottom = 36.dp)) {
            item {
                BasicText("新增 ${report.hits} 项提取 · ${report.newHits.size} 条消息入队", style = Ledger.body)
                if (report.errors > 0) LedgerNote("执行规则时共出现 ${report.errors} 处错误，请检查正文规则。")
                LedgerNote(if (report.rows.isEmpty()) "当前分支还没有可扫描的消息。"
                    else "新命中排在前面。复用的记录不重复计入新增结果。")
            }
            items(report.rows, key = { it.id }) { record ->
                val fresh = record.id in report.newHits
                LedgerRow("${record.title} · ${if (fresh) "新命中" else record.status}", record.summary(),
                    picked = fresh) { open(record) }
            }
        }
    }
}
