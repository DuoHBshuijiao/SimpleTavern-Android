package com.simpletavern.app.stage.pages

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import kotlinx.coroutines.*

private enum class Discard { CLOSE, RESELECT }

private enum class Step { LOADING, RANGE, PREVIEW, RUNNING, REVIEW, CONFIRM }

@Composable
internal fun CompressionPage(
    core: SimpleTavernCore, chatId: String, onClose: () -> Unit, onApplied: (ChatSession) -> Unit,
) {
    key(chatId) { CompressionPanel(core, chatId, onClose, onApplied) }
}

@Composable
private fun CompressionPanel(
    core: SimpleTavernCore, chatId: String, onClose: () -> Unit, onApplied: (ChatSession) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var step by remember { mutableStateOf(Step.LOADING) }
    var total by remember { mutableLongStateOf(0L) }
    var number by remember { mutableStateOf("6") }
    var plan by remember { mutableStateOf<HistoryCompressionPlan?>(null) }
    var draft by remember { mutableStateOf<HistoryCompressionDraft?>(null) }
    var progress by remember { mutableStateOf<MemorySummaryProgress?>(null) }
    var body by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var branch by remember { mutableStateOf(true) }
    var editing by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf<Discard?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }

    fun work(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch(Dispatchers.Main.immediate) {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = DataWords.readable(e) }
            finally { busy = false }
        }
    }

    fun accept(result: HistoryCompressionDraft?) {
        if (result == null || result.appliedChatId != null) {
            step = Step.RANGE
            return
        }
        draft = result
        plan = result.plan
        number = result.plan.requestedKeep.toString()
        when (result.job.status) {
            TaskStatus.SUCCEEDED -> {
                body = result.job.resultText.orEmpty()
                step = Step.REVIEW
            }
            TaskStatus.FAILED, TaskStatus.STOPPED, TaskStatus.INTERRUPTED -> {
                note = when (result.job.status) {
                    TaskStatus.STOPPED -> "上次已停止，原消息完整保留。"
                    TaskStatus.INTERRUPTED -> "上次任务中断，原消息完整保留。"
                    else -> "上次未能生成完整摘要。请检查模型连接及会话变动后重试，原消息完整保留。"
                }
                step = Step.RANGE
            }
            else -> step = Step.RUNNING
        }
    }

    LaunchedEffect(attempt) {
        try {
            total = withContext(Dispatchers.IO) { core.messageCount(chatId) }
            if (step == Step.LOADING) {
                number = minOf(6L, (total - 2).coerceAtLeast(0L)).toString()
                accept(withContext(Dispatchers.IO) { core.latestHistoryCompression(chatId) })
            }
            error = null
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = DataWords.readable(e) }
    }
    val taskId = draft?.job?.id
    LaunchedEffect(step, taskId, attempt) {
        if (step != Step.RUNNING || taskId == null) return@LaunchedEffect
        try {
            while (true) {
                val (current, detail) = withContext(Dispatchers.IO) {
                    core.getMemorySummaryJob(taskId) to core.getMemorySummaryProgress(taskId)
                }
                if (current.status.isTerminal) {
                    val last = withContext(Dispatchers.IO) { core.latestHistoryCompression(chatId) }
                    accept(last)
                    return@LaunchedEffect
                }
                progress = detail
                draft = draft?.copy(job = current)
                delay(600)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = DataWords.readable(e) }
    }

    fun hasEdits() = body != draft?.job?.resultText || title.isNotEmpty()
    fun reselect() {
        error = null
        body = ""
        title = ""
        branch = true
        discard = null
        step = Step.RANGE
        attempt++
    }

    fun close() {
        when {
            busy -> Unit
            discard != null -> discard = null
            step == Step.CONFIRM -> { error = null; step = Step.REVIEW }
            step == Step.REVIEW && hasEdits() -> discard = Discard.CLOSE
            else -> onClose()
        }
    }
    if (editing) {
        FullEditor("编辑历史摘要", body, onDone = { body = it; editing = false }, onClose = { editing = false })
        return
    }
    key(step, discard) {
        LedgerPage("压缩历史", when (step) {
            Step.REVIEW, Step.CONFIRM -> "核对摘要"
            Step.RUNNING -> "正在生成摘要"
            else -> "保留最近的消息"
        }, { close() }) {
            if (discard != null) {
                val reselecting = discard == Discard.RESELECT
                LedgerConfirm(if (reselecting) "放弃本次编辑并重新选择范围？再次生成摘要可能产生费用。"
                    else "放弃本次编辑并关闭？关闭后只保留最近一次总结任务的模型原稿。", "放弃修改",
                    onYes = { if (reselecting) reselect() else onClose() }, onNo = { discard = null })
                return@LedgerPage
            }
            if (busy) LedgerNote(if (step == Step.CONFIRM) "正在写入…" else "正在处理…")
            error?.let {
                BasicText(it, style = Ledger.error)
                if (step == Step.LOADING || step == Step.RUNNING)
                    LedgerButton("重新读取", enabled = !busy) { attempt++ }
            }
            val range = plan
            when (step) {
                Step.LOADING -> if (error == null) LedgerNote("正在读取历史…")
                Step.RANGE -> {
                    note?.let { LedgerNote(it) }
                    LedgerSection("共 $total 条记录")
                    LedgerNote("将较早的消息整理成一条摘要，放在保留的消息之前。生成后可以编辑，再决定是否应用。")
                    LedgerField("保留最近几条", number, { value ->
                        if (!busy) number = value.filter(Char::isDigit).take(5)
                    }, singleLine = true, numeric = true)
                    val keep = number.toIntOrNull()
                    val valid = keep != null && keep >= 0 && keep <= total - 2
                    LedgerNote(when {
                        total < 2 -> "至少需要两条记录才能压缩。"
                        !valid -> "请填写 0 到 ${total - 2} 之间的数字。"
                        keep == 0 -> "只保留摘要。选择新分支时，原会话仍保留完整历史。"
                        else -> "按消息记录计算。工具调用和对应的回复会一起保留。"
                    })
                    LedgerButtons {
                        LedgerButton("预览范围", selected = true, enabled = valid && !busy) {
                            work {
                                plan = withContext(Dispatchers.IO) { core.previewHistoryCompression(chatId, keep!!) }
                                step = Step.PREVIEW
                                note = null
                            }
                        }
                    }
                    LedgerNote("预览范围只读取本机数据。情景记忆与历史摘要各自独立。")
                }
                Step.PREVIEW -> if (range != null) {
                    RangeReview(range)
                    LedgerSection("发送给模型的内容")
                    LedgerNote("将用本会话的模型总结 ${range.includedTexts} 条已完成的正文，共约 ${range.textCharacters} 字。预计请求 ${range.requests} 次，可能产生费用。")
                    LedgerNote("模型只会收到选中版本的正文，不包含思考、工具结果和附件内容。生成完成后仍需确认，原消息暂不改变。")
                    LedgerButtons {
                        LedgerButton("生成摘要", selected = true, enabled = !busy) {
                            work {
                                val job = withContext(Dispatchers.IO) { core.startHistoryCompression(range) }
                                progress = null
                                accept(HistoryCompressionDraft(range, job, null))
                            }
                        }
                        LedgerButton("调整范围", enabled = !busy) { error = null; step = Step.RANGE; attempt++ }
                    }
                }
                Step.RUNNING -> {
                    val job = draft?.job
                    val stop = job?.status == TaskStatus.STOPPING
                    LedgerSection(if (stop) "正在停止…" else "正在生成历史摘要")
                    progress?.let { p ->
                        if (p.totalChunks > 0) LedgerNote("已完成 ${p.completedChunks} / ${p.totalChunks} 段，共 ${p.sourceMessageCount} 条正文。")
                    }
                    LedgerNote("关闭页面后任务会继续。回到这里即可查看结果，任务不会自动替换历史。")
                    if (job != null) LedgerButton("停止生成", enabled = !stop && !busy) {
                        work { withContext(Dispatchers.IO) { core.stopTask(job.id) } }
                    }
                }
                Step.REVIEW -> if (range != null) {
                    RangeReview(range)
                    LedgerField("历史摘要", body, { if (!busy) body = it }, onExpand = { editing = true })
                    val valid = body.isNotBlank() && body.length <= 40_000
                    if (!valid) BasicText("摘要需为 1 到 40000 个字符", style = Ledger.error)
                    LedgerNote("关闭后仅可找回模型原稿。再次总结记忆或生成摘要会替换这份预览。")
                    LedgerSection("应用位置")
                    LedgerRow("创建新分支", "原会话保留完整历史，分支使用独立的记忆副本", picked = branch) { branch = true }
                    LedgerRow("替换原会话历史", "删除范围内的旧消息和其他版本，保留当前情景的记忆正文", picked = !branch) { branch = false }
                    if (branch) LedgerField("分支名称", title, { title = it }, hint = "留空使用原会话名及压缩分支后缀", singleLine = true)
                    LedgerButtons {
                        LedgerButton("核对并继续", enabled = valid && !busy, selected = true) { step = Step.CONFIRM }
                        LedgerButton("重新选范围", enabled = !busy) {
                            if (hasEdits()) discard = Discard.RESELECT else reselect()
                        }
                    }
                }
                Step.CONFIRM -> if (range != null && draft != null) {
                    LedgerSection(if (branch) "创建压缩分支" else "替换原会话历史")
                    LedgerNote("摘要和最近 ${range.kept} 条记录会成为新的历史。上下文起点重置，情景记忆正文保持不变。")
                    if (!busy) LedgerConfirm(
                        if (branch) "原会话的全部消息都会保留。确认用此摘要创建并打开新分支？"
                        else "将从当前会话永久删除最早 ${range.replaced} 条记录及其全部候选版本。操作无法撤销，请确认已备份。",
                        if (branch) "创建并打开分支" else "确认删除并替换", danger = !branch,
                        onYes = {
                            work {
                                val target = withContext(Dispatchers.IO) {
                                    core.applyHistoryCompression(draft!!, body, branch, title)
                                }
                                onApplied(target)
                            }
                        }, onNo = { step = Step.REVIEW; error = null })
                    LedgerSection("摘要预览")
                    BasicText(body.take(500) + if (body.length > 500) "…" else "", style = Ledger.body)
                }
            }
        }
    }
}

@Composable
private fun RangeReview(plan: HistoryCompressionPlan) {
    LedgerSection("历史范围")
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            BasicText("${plan.replaced} 条", style = Ledger.title)
            LedgerNote("替换为一条摘要")
        }
        Column(Modifier.weight(1f)) {
            BasicText("${plan.kept} 条", style = Ledger.title)
            LedgerNote("原样保留")
        }
    }
    if (plan.kept != plan.requestedKeep) LedgerNote("为了保留完整的工具调用，已多保留 ${plan.kept - plan.requestedKeep} 条。")
    val extra = listOfNotNull(
        if (plan.alternativeCount > 0) "${plan.alternativeCount} 个其他版本" else null,
        if (plan.attachmentCount > 0) "${plan.attachmentCount} 个附件" else null,
    ).joinToString("和")
    if (extra.isNotEmpty()) LedgerNote("旧消息还包含 $extra。建议创建新分支保留原件。")
    if (plan.includedTexts != plan.replaced)
        LedgerNote("工具结果、未完成回复或没有正文的消息会计入替换范围，不会写入摘要请求。")
}
