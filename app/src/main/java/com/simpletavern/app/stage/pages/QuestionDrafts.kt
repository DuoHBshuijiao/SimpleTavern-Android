package com.simpletavern.app.stage.pages

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.simpletavern.core.model.ApprovalDecision
import com.simpletavern.core.model.ApprovalRequest
import com.simpletavern.core.model.UserQuestion
import com.simpletavern.core.model.UserQuestionAnswer
import com.simpletavern.core.model.UserQuestionRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Options have stable positions in a single, immutable question. The final slot holds free text. */
internal data class QuestionAnswerDraft(
    val question: UserQuestion,
    val edits: Map<Int, String> = emptyMap(),
    val selected: Set<Int> = emptySet(),
    val editing: Int? = null,
) {
    val custom get() = question.options.size
    val multiple get() = question.selectionType == "multi"
    fun value(index: Int) = edits[index] ?: question.options.getOrNull(index).orEmpty()

    fun toggle(index: Int): QuestionAnswerDraft {
        require(index in 0..custom)
        if (question.selectionType == "text" && index != custom) return edit(custom, question.options[index])
        return copy(selected = when {
            index in selected -> selected - index
            multiple -> selected + index
            else -> setOf(index)
        })
    }

    fun edit(index: Int, text: String): QuestionAnswerDraft {
        require(index in 0..custom && (index == custom || question.selectionType != "text"))
        val changed = if (text == question.options.getOrNull(index)) edits - index else edits + (index to text)
        return copy(edits = changed, selected = when {
            index == custom && text.isBlank() -> selected - index
            multiple -> selected + index
            else -> setOf(index)
        })
    }

    fun restore(index: Int) = copy(edits = edits - index, editing = null)

    fun problem(): String? {
        if (selected.isEmpty()) return "请回答这道题。"
        if (selected.any { it !in 0..custom } || (!multiple && selected.size > 1) ||
            (question.selectionType == "text" && custom !in selected)) return "选项已变化，请重新选择。"
        val values = selected.map { value(it).trim() }
        if (values.any { it.isEmpty() }) return "已选内容不能为空，请填写或取消选择。"
        if (values.distinct().size < values.size) return "已选内容重复，请修改或取消其中一项。"
        return null
    }

    /** The core accepts exact original option strings plus one optional text answer. */
    fun answer(): UserQuestionAnswer {
        require(problem() == null)
        val ids = selected.sorted()
        val (original, written) = ids.partition { it != custom && it !in edits }
        return UserQuestionAnswer(original.map(::value), written.takeIf { it.isNotEmpty() }?.joinToString("\n") { value(it) })
    }
}

internal class QuestionForm(val source: UserQuestionRequest) {
    private val values = mutableStateMapOf<String, QuestionAnswerDraft>().apply {
        source.questions.forEach { put(it.id, QuestionAnswerDraft(it)) }
    }
    var active by mutableStateOf(true)
        private set
    var busy by mutableStateOf(false)
    fun get(id: String) = values.getValue(id)
    fun replace(value: QuestionAnswerDraft) {
        if (active && !busy && values[value.question.id]?.question == value.question) values[value.question.id] = value
    }
    fun answers(): Map<String, UserQuestionAnswer> {
        check(active)
        return source.questions.associate { it.id to get(it.id).answer() }
    }
    fun invalidate() {
        active = false
        values.clear()
    }
}

/** In-memory only. A waiting tool cannot outlive its worker, even if the editor was put away. */
internal class QuestionDrafts : ViewModel() {
    private data class Call(val sessionId: String, val requestId: String)
    private val forms = mutableMapOf<Call, QuestionForm>()
    private val observers = mutableMapOf<Call, Job>()
    private fun key(request: ApprovalRequest) = Call(request.sessionId, request.id)

    fun open(source: UserQuestionRequest, pending: Flow<List<ApprovalRequest>>? = null): QuestionForm {
        val request = source.request
        check(request.status == ApprovalDecision.PENDING && request.toolName == "ask_user" && source.answers == null)
        val call = key(request)
        // Equality includes task ID, creation time, arguments, prompt, type and all original choices.
        val form = forms[call]?.takeIf { it.source == source } ?: run {
            remove(call)
            QuestionForm(source).also { forms[call] = it }
        }
        if (pending != null && observers[call]?.isActive != true) {
            val observer = viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    pending.first { list -> request !in list }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // A failed read cannot establish expiry. Recheck from the next queue update or reopen.
                    return@launch
                }
                if (forms[call] === form) remove(call)
            }
            observers[call] = observer
            observer.start()
        }
        return form
    }

    fun forget(request: ApprovalRequest) {
        val call = key(request)
        if (forms[call]?.source?.request == request) remove(call)
    }
    fun retain(sessionId: String, pending: List<ApprovalRequest>) {
        forms.filter { (key, form) -> key.sessionId == sessionId && form.source.request !in pending }.keys.forEach(::remove)
    }
    fun prune(chatIds: Set<String>) = forms.keys.filter { it.sessionId !in chatIds }.forEach(::remove)
    fun clear() = forms.keys.toList().forEach(::remove)
    private fun remove(call: Call) {
        observers.remove(call)?.cancel()
        forms.remove(call)?.invalidate()
    }
    override fun onCleared() { clear() }
}
