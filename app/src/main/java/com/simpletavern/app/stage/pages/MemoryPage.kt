package com.simpletavern.app.stage.pages

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.FullEditor
import com.simpletavern.app.stage.ledger.Ledger
import com.simpletavern.app.stage.ledger.LedgerButton
import com.simpletavern.app.stage.ledger.LedgerButtons
import com.simpletavern.app.stage.ledger.LedgerConfirm
import com.simpletavern.app.stage.ledger.LedgerField
import com.simpletavern.app.stage.ledger.LedgerNote
import com.simpletavern.app.stage.ledger.LedgerPage
import com.simpletavern.app.stage.ledger.LedgerRow
import com.simpletavern.app.stage.ledger.LedgerSection
import com.simpletavern.core.api.ScenarioState
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.MemorySummaryJob
import com.simpletavern.core.model.MemorySummaryProgress
import com.simpletavern.core.model.Scenario
import com.simpletavern.core.model.TaskStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private sealed interface MemoryPrompt {
    data object Pick : MemoryPrompt
    data class Switch(val target: Scenario?) : MemoryPrompt
    data class Name(val original: Scenario?, val text: String) : MemoryPrompt
    data object Delete : MemoryPrompt
    data object Rebuild : MemoryPrompt
    data object Auto : MemoryPrompt
    data object Discard : MemoryPrompt
}

private fun summaryFailure(reason: String?): String = when {
    reason.isNullOrBlank() -> "总结未完成，请重试。"
    "no new completed messages" in reason -> "还没有可总结的新消息。"
    "source messages or coverage changed" in reason -> "消息或记忆已变化，本次结果未写入。请核对后再试。"
    "exceeds summary input budget" in reason -> "第一条新消息太长，请先缩短内容。"
    else -> "总结未完成。$reason"
}

private fun MemorySummaryProgress.describe(): String {
    val action = if (rebuild) "正在重建" else "正在总结"
    if (totalChunks == 0) return "$action…"
    val segment = activeChunk ?: (completedChunks + 1).coerceAtMost(totalChunks)
    return "$action · 第 $segment / $totalChunks 段 · 已处理 $processedMessageCount / $sourceMessageCount 条"
}

/** Shared text belongs to the scenario. Summary coverage belongs to this chat alone. */
@Composable
fun MemoryPage(core: SimpleTavernCore, chatId: String, onCompress: (() -> Unit)? = null, onClose: () -> Unit) {
    key(core, chatId) { StoryPane(core, chatId, onCompress, onClose) }
}

@Composable
private fun StoryPane(core: SimpleTavernCore, chatId: String, onCompress: (() -> Unit)?, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<ScenarioState?>(null) }
    var prompt by remember { mutableStateOf<MemoryPrompt?>(null) }
    var editing by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf<String?>(null) }
    var draftStory by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var readError by remember { mutableStateOf<String?>(null) }
    var retrySummary by remember { mutableStateOf<Boolean?>(null) }
    var compression by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<MemorySummaryProgress?>(null) }

    suspend fun refresh() {
        try {
            state = withContext(Dispatchers.IO) { core.readScenarioState(chatId) }
            compression = state?.job?.let { job ->
                withContext(Dispatchers.IO) { core.getTask(job.id).resultSummary == "history compression preview" }
            } ?: false
            readError = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            readError = DataWords.readable(e)
        }
    }
    LaunchedEffect(Unit) { refresh() }

    // Keep the submitted job id even if it finishes before the next read of active jobs.
    fun submit(done: String? = null, command: suspend () -> MemorySummaryJob?) {
        if (busy) return
        busy = true
        notice = null
        error = null
        retrySummary = null
        scope.launch {
            try {
                val job = withContext(Dispatchers.IO) { command() }
                prompt = null
                draft = null
                notice = done
                progress = null
                if (job != null) state = state?.copy(job = job) else refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = when (val message = DataWords.readable(e)) {
                    "memory version mismatch" -> "记忆已在其他会话更新，请核对最新内容。"
                    else -> message
                }
                if (prompt !is MemoryPrompt.Name && prompt != MemoryPrompt.Auto) prompt = null
                refresh()
                if (state?.job != null) prompt = null
            } finally {
                busy = false
            }
        }
    }
    fun save(message: String, command: suspend () -> Unit) = submit(message) {
        command()
        null
    }

    val job = state?.job
    LaunchedEffect(job?.id, job?.status, busy, readError) {
        if (job == null || busy || readError != null || job.status == TaskStatus.AWAITING_APPROVAL) return@LaunchedEffect
        try {
            while (true) {
                val (current, detail) = withContext(Dispatchers.IO) {
                    core.getMemorySummaryJob(job.id) to core.getMemorySummaryProgress(job.id)
                }
                if (current.status.isTerminal) {
                    if (compression) notice = if (current.status == TaskStatus.SUCCEEDED) "历史摘要已生成，请到压缩历史中核对。" else "压缩未应用，原会话保留。"
                    else when (current.status) {
                        TaskStatus.SUCCEEDED -> notice = if (detail.rebuild) "已重建记忆。" else "已更新记忆。"
                        TaskStatus.STOPPED -> notice = "已停止总结。"
                        else -> {
                            error = summaryFailure(current.failureReason)
                            retrySummary = detail.rebuild
                        }
                    }
                    progress = null
                    refresh()
                    break
                }
                progress = detail
                if (current.status != job.status) {
                    state = state?.copy(job = current)
                    break
                }
                delay(800)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            readError = DataWords.readable(e)
        }
    }

    val view = state
    val mounted = view?.scenario
    val text = view?.memory?.content.orEmpty()
    val shared = (view?.sharing ?: 0) > 1
    if (prompt == MemoryPrompt.Auto && view != null && readError == null) {
        AutoSummaryPage(view, busy, error, onClose = { if (!busy) prompt = null }) { everyN, silent ->
            save(if (everyN == null) "已关闭自动总结。" else "已保存自动总结设置。") {
                core.setAutoMemorySummary(chatId, everyN, silent)
            }
        }
        return
    }
    if (editing && view != null) {
        FullEditor(if (shared) "编辑共享记忆" else "编辑记忆", draft ?: text, onDone = { changed ->
            if (!busy) {
                draft = changed
                draftStory = mounted?.id
                editing = false
                save("已保存记忆。") {
                    core.editScenarioMemory(chatId, changed, view.memory?.version ?: 0L, mounted?.id)
                }
            }
        }, onClose = { if (!busy) editing = false })
        return
    }

    val naming = prompt as? MemoryPrompt.Name
    fun saveName() {
        val form = naming ?: return
        val original = form.original
        if (original == null) {
            save("已创建并挂载情景。") { core.createAndMountScenario(chatId, form.text) }
        } else if (form.text.isNotBlank()) {
            save("已重命名。") { core.saveScenario(original.id, form.text.trim(), original.content, original.version) }
        }
    }
    fun close() {
        when {
            busy -> Unit
            prompt != null -> prompt = null
            draft != null -> prompt = MemoryPrompt.Discard
            else -> onClose()
        }
    }

    val dirtyName = naming != null && naming.text != naming.original?.name.orEmpty()
    LedgerPage("情景记忆", view?.chat?.title, ::close, dirty = dirtyName && !busy,
        onSave = if (naming != null) ::saveName else null) {
        readError?.let { problem ->
            BasicText("读取失败。$problem", style = Ledger.error)
            LedgerButtons {
                LedgerButton("重新读取", enabled = !busy) {
                    if (!busy) {
                        busy = true
                        scope.launch { try { refresh() } finally { busy = false } }
                    }
                }
            }
            return@LedgerPage
        }
        if (view == null) {
            LedgerNote("正在读取记忆…")
            return@LedgerPage
        }
        error?.let { BasicText(it, style = Ledger.error, modifier = Modifier.padding(top = 6.dp)) }
        notice?.let { LedgerNote(it) }
        if (busy) LedgerNote("正在处理…")

        if (draft != null) {
            if (busy) return@LedgerPage
            LedgerSection("未保存的草稿")
            val sameStory = draftStory == mounted?.id
            LedgerNote(if (sameStory) "请对照当前记忆。再次保存会用草稿替换当前内容。"
                else "会话已切换情景，无法写入原记忆。长按下方文字可复制草稿。")
            if (prompt == MemoryPrompt.Discard) {
                LedgerConfirm("放弃这份未保存的草稿？", "放弃草稿", onYes = { draft = null; prompt = null; error = null },
                    onNo = { prompt = null })
            } else LedgerButtons {
                if (sameStory) LedgerButton("继续编辑", selected = true) { editing = true }
                LedgerButton("放弃草稿", danger = true) { prompt = MemoryPrompt.Discard }
            }
            MemoryText(draft.orEmpty())
            LedgerSection("当前记忆")
            MemoryText(text)
            return@LedgerPage
        }

        val idle = !busy && job == null
        LedgerSection("当前情景")
        if (mounted == null) {
            LedgerNote("尚未挂载情景。首次写入记忆时会以本会话名称创建情景。")
        } else {
            val scopeLabel = if (shared) "${view.sharing} 个会话共享，修改会同步到所有会话" else "仅本会话使用"
            LedgerRow(mounted.name, if (mounted.version > 0L) "$scopeLabel · 第 ${mounted.version} 版" else scopeLabel)
        }

        when (val action = prompt) {
            is MemoryPrompt.Name -> {
                val creating = action.original == null
                LedgerField("情景名称", action.text, { if (!busy) prompt = action.copy(text = it) },
                    hint = view.chat.title, singleLine = true)
                if (creating) LedgerNote("名称留空时使用会话标题。新情景的记忆为空，原记忆保留，本会话的总结进度将重置。")
                LedgerButtons {
                    LedgerButton(if (creating) "创建并挂载" else "确认重命名",
                        selected = true, enabled = idle && (creating || action.text.isNotBlank() && dirtyName)) { saveName() }
                    LedgerButton("取消", enabled = !busy) { prompt = null }
                }
            }
            MemoryPrompt.Pick -> {
                LedgerNote("选择此角色的情景，挂载后会共享它的记忆。")
                view.scenarios.filter { it.id != mounted?.id }.forEach { story ->
                    val preview = story.content.take(56).replace('\n', ' ').ifBlank { "暂时没有记忆" }
                    LedgerRow(story.name, preview) { prompt = MemoryPrompt.Switch(story) }
                }
                LedgerButtons {
                    LedgerButton("新建情景") { prompt = MemoryPrompt.Name(null, "") }
                    LedgerButton("取消") { prompt = null }
                }
            }
            is MemoryPrompt.Switch -> {
                val target = action.target
                val question = target?.let { "挂载「${it.name}」并使用它的记忆？" } ?: "卸下后本会话将不再使用情景记忆。"
                LedgerConfirm(question + "原记忆保留，本会话的总结进度将重置。",
                    if (target == null) "确认卸下" else "确认挂载", danger = false,
                    onYes = {
                        save(if (target == null) "已卸下情景。" else "已挂载情景。") { core.mountScenario(chatId, target?.id) }
                    }, onNo = { prompt = null })
            }
            MemoryPrompt.Delete -> if (mounted != null) {
                LedgerConfirm("永久删除「${mounted.name}」和全部记忆？${view.sharing} 个会话将同时卸下情景并重置总结进度。此操作无法撤销。",
                    "确认删除", onYes = { save("已删除情景。") { core.deleteScenario(mounted.id) } }, onNo = { prompt = null })
            }
            else -> if (job == null && action == null) {
                LedgerButtons {
                    if (view.scenarios.any { it.id != mounted?.id }) {
                        LedgerButton(if (mounted == null) "挂载情景" else "切换情景", enabled = idle) { prompt = MemoryPrompt.Pick }
                    }
                    LedgerButton("新建情景", enabled = idle) { prompt = MemoryPrompt.Name(null, "") }
                    if (mounted != null) {
                        LedgerButton("重命名", enabled = idle) { prompt = MemoryPrompt.Name(mounted, mounted.name) }
                        LedgerButton("卸下", enabled = idle) { prompt = MemoryPrompt.Switch(null) }
                        LedgerButton("删除情景", danger = true, enabled = idle) { prompt = MemoryPrompt.Delete }
                    }
                }
            }
        }
        if (prompt != null && prompt != MemoryPrompt.Rebuild) return@LedgerPage

        LedgerSection("总结进度")
        val anchor = view.memory?.anchorMessageId ?: view.chat.overrides.lastAutoMemorySummaryAfterMessageId
        MemoryCoverage(core, anchor)
        when {
            job?.status == TaskStatus.AWAITING_APPROVAL -> {
                LedgerNote("有一项自动总结待确认。会调用本会话模型并可能产生费用。")
                LedgerButtons {
                    LedgerButton("开始总结", enabled = !busy, selected = true) { submit { core.confirmMemorySummary(job.id) } }
                    LedgerButton("跳过本次", enabled = !busy) { save("已跳过本次总结。") { core.dismissMemorySummary(job.id) } }
                }
            }
            job != null -> {
                val stopping = job.status == TaskStatus.STOPPING
                LedgerNote(if (stopping) "正在停止…" else if (compression) "正在生成历史摘要…" else progress?.describe() ?: "正在准备总结…")
                LedgerButtons {
                    LedgerButton("停止总结", enabled = !busy && !stopping) { save("已请求停止。") { core.stopTask(job.id) } }
                }
            }
            prompt == MemoryPrompt.Rebuild -> {
                val impact = if (shared) "将替换 ${view.sharing} 个会话共享的记忆。其他会话的内容不会参与重建。"
                    else "成功后会替换当前记忆。"
                LedgerConfirm("只用本会话的完整历史从头总结。$impact 长会话可能产生多次请求费用，原消息保留。",
                    "确认重建", onYes = { submit { core.startMemorySummary(chatId, rebuild = true) } }, onNo = { prompt = null })
            }
            else -> {
                LedgerNote("用本会话模型合并新消息与现有记忆，可能产生费用。")
                LedgerButtons {
                    LedgerButton(if (retrySummary == false) "重试总结" else "总结新消息", enabled = idle, selected = true) { submit { core.startMemorySummary(chatId) } }
                    LedgerButton(if (retrySummary == true) "重试重建" else "从头重建", enabled = idle) { prompt = MemoryPrompt.Rebuild }
                }
                val settings = view.chat.overrides
                val interval = settings.autoMemorySummaryEveryN?.takeIf { it > 0 }
                val mode = if (settings.autoMemorySummarySilent) "静默总结" else "先询问"
                LedgerRow("自动总结", interval?.let { "每 $it 条 · $mode" } ?: "已关闭") {
                    if (idle) {
                        error = null
                        prompt = MemoryPrompt.Auto
                    }
                }
            }
        }

        if (onCompress != null && prompt == null && !busy && (job == null || compression) && draft == null)
            LedgerRow("压缩历史", "预览摘要并保留最近的消息。可另建分支，情景记忆保持不变", onClick = onCompress)

        LedgerSection(if (shared) "共享记忆" else "长期记忆")
        LedgerButtons {
            LedgerButton("编辑记忆", enabled = idle && prompt == null) { editing = true }
            if (text.isNotEmpty()) LedgerNote("${text.length} 字")
        }
        MemoryText(text)
    }
}

private enum class AutoMode { OFF, ASK, SILENT }

/** Only update this chat's policy. ConversationService decides when to start the next job. */
@Composable
private fun AutoSummaryPage(
    view: ScenarioState,
    busy: Boolean,
    error: String?,
    onClose: () -> Unit,
    onSave: (Int?, Boolean) -> Unit,
) {
    val previous = view.chat.overrides
    val priorCount = previous.autoMemorySummaryEveryN?.takeIf { it > 0 }
    val priorMode = when {
        priorCount == null -> AutoMode.OFF
        previous.autoMemorySummarySilent -> AutoMode.SILENT
        else -> AutoMode.ASK
    }
    var mode by remember { mutableStateOf(priorMode) }
    var number by remember { mutableStateOf(priorCount?.toString().orEmpty()) }
    var discard by remember { mutableStateOf(false) }
    val enabled = mode != AutoMode.OFF
    val count = if (enabled) number.trim().takeIf { it.all(Char::isDigit) }?.toIntOrNull()?.takeIf { it > 0 } else null
    val invalid = enabled && count == null
    val changed = mode != priorMode || count != priorCount
    val canSave = changed && !invalid && !busy

    LedgerPage("自动总结", "仅本会话 · ${view.chat.title}", onClose = {
        if (!busy) {
            if (invalid && changed) discard = true else onClose()
        }
    }, dirty = canSave, onSave = { if (canSave) onSave(count, mode == AutoMode.SILENT) }) {
        if (discard) {
            LedgerConfirm("放弃未保存的自动总结设置？", "放弃更改", onYes = onClose, onNo = { discard = false })
            return@LedgerPage
        }
        error?.let { BasicText(it, style = Ledger.error) }
        LedgerSection("触发方式")
        LedgerRow("关闭自动总结", "只在手动操作时总结", picked = !enabled) { if (!busy) mode = AutoMode.OFF }
        LedgerRow("先询问", "确认后才调用模型。跳过后，每多一个间隔再询问一次。", picked = mode == AutoMode.ASK) {
            if (!busy) mode = AutoMode.ASK
        }
        LedgerRow("静默总结", "达到间隔时自动调用模型，可能产生费用。", picked = mode == AutoMode.SILENT) {
            if (!busy) mode = AutoMode.SILENT
        }
        if (enabled) {
            LedgerField("消息间隔（条）", number, { if (!busy) number = it },
                hint = "请输入正整数", singleLine = true, numeric = true)
            if (invalid && number.isNotEmpty()) {
                BasicText("请输入 1 到 ${Int.MAX_VALUE} 之间的整数。", style = Ledger.error, modifier = Modifier.padding(top = 6.dp))
            }
            LedgerNote("回复完成后检查上次总结以来的有效消息数。保存设置不会立即发送请求。")
            if (view.sharing > 1) LedgerNote("设置只影响本会话，生成的记忆会同步给共享情景的 ${view.sharing} 个会话。")
        }
    }
}

@Composable
private fun MemoryCoverage(core: SimpleTavernCore, anchor: String?) {
    if (anchor == null) {
        LedgerNote("本会话尚未总结，将从首条消息开始。")
        return
    }
    var excerpt by remember(anchor) { mutableStateOf<String?>(null) }
    LaunchedEffect(anchor) {
        excerpt = try {
            withContext(Dispatchers.IO) {
                core.getMessageNodeForCandidate(anchor).candidates.firstOrNull { it.id == anchor }
                    ?.content?.take(40)?.replace('\n', ' ')?.takeIf { it.isNotBlank() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
    LedgerNote(excerpt?.let { "上次总结到「$it」" } ?: "本会话已有总结进度。")
}

@Composable
private fun MemoryText(text: String) {
    if (text.isBlank()) LedgerNote("暂无记忆。")
    else SelectionContainer { BasicText(text, style = Ledger.body, modifier = Modifier.padding(vertical = 6.dp)) }
}
