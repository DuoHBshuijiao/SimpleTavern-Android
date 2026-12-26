package com.simpletavern.app.stage.pages

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.ApprovalDecision
import com.simpletavern.core.model.ApprovalRequest
import com.simpletavern.core.model.StError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun QuestionPage(core: SimpleTavernCore, request: ApprovalRequest, onLater: () -> Unit) {
    val drafts = viewModel<QuestionDrafts>()
    val scope = rememberCoroutineScope()
    var form by remember { mutableStateOf<QuestionForm?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(request, retry) {
        error = null
        try {
            val source = withContext(Dispatchers.IO) { core.getUserQuestion(request.id) }
            if (source.request != request || request.status != ApprovalDecision.PENDING || source.answers != null) {
                drafts.forget(request)
                error = "这次提问已结束或内容已更新。"
            } else {
                form = drafts.open(source, core.observePendingApprovals(request.sessionId))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            error = "无法读取问题，请重试。"
        }
    }

    fun decide(current: QuestionForm, reject: Boolean) {
        if (!current.active || current.busy) return
        val answers = if (reject) null else current.answers()
        current.busy = true
        error = null
        scope.launch {
            try {
                val source = withContext(Dispatchers.IO) { core.getUserQuestion(request.id) }
                if (source != current.source) {
                    drafts.forget(request)
                    return@launch
                }
                if (!current.active) return@launch
                withContext(Dispatchers.IO) {
                    if (answers == null) core.reject(request.id)
                    else core.submitUserAnswers(request.id, answers)
                }
                drafts.forget(request)
            } catch (e: CancellationException) {
                throw e
            } catch (e: StError.Validation) {
                error = if (e.message.contains("text budget")) "回答超过工具的长度上限，请缩短后再提交。" else "回答不符合问题要求，请检查选项和文字。"
            } catch (_: StError.Conflict) {
                error = "这次提问已结束，或队列中还有更早的请求。"
            } catch (_: Exception) {
                error = "提交失败，回答已保留，请重试。"
            } finally {
                current.busy = false
            }
        }
    }

    val current = form
    val questions = current?.source?.questions.orEmpty()
    val answered = if (current?.active == true) questions.count { current.get(it.id).problem() == null } else 0
    LedgerPage("角色在问你", if (questions.isEmpty()) null else "已回答 $answered / ${questions.size}",
        onClose = { if (current?.busy != true) onLater() }) {
        if (current == null) {
            LedgerNote(error ?: "正在读取问题…")
            if (error != null) LedgerButtons { LedgerButton("重试") { retry++ } }
            return@LedgerPage
        }
        if (!current.active) { LedgerNote("这次提问已结束。"); return@LedgerPage }
        LedgerNote("稍后回答会在本次运行中保留草稿。提交后角色才会继续。")
        questions.forEachIndexed { index, question ->
            key(question.id) {
                LedgerSection("${index + 1}. ${question.question}")
                EditableAnswer(current.get(question.id), enabled = !current.busy) {
                    current.replace(it)
                    error = null
                }
            }
        }
        error?.let { BasicText(it, style = Ledger.error) }
        LedgerButtons {
            LedgerButton(if (current.busy) "提交中…" else "提交回答", selected = true,
                enabled = !current.busy && answered == questions.size) { decide(current, reject = false) }
            LedgerButton("稍后回答", enabled = !current.busy, onClick = onLater)
            LedgerButton("拒绝回答", danger = true, enabled = !current.busy) { decide(current, reject = true) }
        }
    }
}

@Composable
private fun EditableAnswer(value: QuestionAnswerDraft, enabled: Boolean, onChange: (QuestionAnswerDraft) -> Unit) {
    val question = value.question
    val textOnly = question.selectionType == "text" || question.options.isEmpty()
    if (question.options.isNotEmpty()) {
        LedgerNote(when {
            textOnly -> "点选建议可填入回答，再按需修改。"
            value.multiple -> "可多选，也可改写或补充。多条改写和补充会分行合并为一条文字回答。"
            else -> "单选，可改写选项或填写自己的答案。"
        })
        question.options.forEachIndexed { index, original ->
            val chosen = index in value.selected
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    LedgerRow(value.value(index).ifBlank { "空选项" }, if (chosen) "已选" else null, picked = chosen,
                        onClick = if (enabled) ({ onChange(value.toggle(index)) }) else null)
                }
                if (!textOnly) {
                    val editing = value.editing == index
                    LedgerButton(if (editing) "收起" else "编辑", enabled = enabled) {
                        onChange(value.copy(editing = if (editing) null else index))
                    }
                }
            }
            if (value.editing == index) {
                LedgerField("改写选项", value.value(index), { if (enabled) onChange(value.edit(index, it)) })
                if (value.value(index) != original) {
                    LedgerNote("原文 · $original")
                    LedgerButton("恢复原文", enabled = enabled) { onChange(value.restore(index)) }
                }
            }
        }
    }
    val custom = value.custom
    LedgerField(if (textOnly) "你的回答" else "自定义回答", value.value(custom),
        { if (enabled) onChange(value.edit(custom, it)) })
    if (!textOnly && value.value(custom).isNotBlank()) {
        val picked = custom in value.selected
        LedgerButton(if (picked) "已选自定义回答" else "使用自定义回答", selected = picked, enabled = enabled) {
            onChange(value.toggle(custom))
        }
    }
    value.problem()?.let { problem ->
        if (value.selected.isEmpty()) LedgerNote(problem) else BasicText(problem, style = Ledger.error)
    }
}
