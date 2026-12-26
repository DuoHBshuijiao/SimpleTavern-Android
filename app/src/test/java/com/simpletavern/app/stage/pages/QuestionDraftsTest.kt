package com.simpletavern.app.stage.pages

import com.simpletavern.core.model.*
import com.simpletavern.core.tools.UserQuestions
import org.junit.Assert.*
import org.junit.Test

class QuestionDraftsTest {
    private val single = UserQuestion("route", "去哪里？", listOf("北门", "码头"), "single")
    private val multi = UserQuestion("gear", "带什么？", listOf("水", "地图", "伞"), "multi")
    private val text = UserQuestion("note", "留言", listOf("回见"))
    private val request = ApprovalRequest(
        id = "call-1", sessionId = "chat-1", sandboxId = null, taskId = "task-1",
        category = ApprovalCategory.READ, toolName = "ask_user", argumentsJson = "{}", createdAt = "2026-01-01T00:00:00Z",
    )
    private val source = UserQuestionRequest(request, listOf(single, multi, text))

    @Test fun editableSingleChoiceRetainsOtherEditsWithoutSubmittingThem() {
        val first = QuestionAnswerDraft(single).toggle(0)
        assertEquals(UserQuestionAnswer(listOf("北门")), first.answer())
        val edited = first.edit(1, "码头东侧")
        assertEquals(UserQuestionAnswer(text = "码头东侧"), edited.answer())
        val free = edited.edit(edited.custom, "码头入口")
        assertEquals(setOf(free.custom), free.selected)
        assertEquals("码头东侧", free.value(1))
        val original = free.toggle(1).restore(1)
        assertEquals(UserQuestionAnswer(listOf("码头")), original.answer())
        assertEquals("码头入口", original.value(free.custom))
    }

    @Test fun multiEditsAndTextSuggestionsProduceValidCoreAnswers() {
        val form = QuestionDrafts().open(source)
        form.replace(form.get(single.id).toggle(0))
        val items = form.get(multi.id)
        form.replace(items.toggle(0).edit(1, "纸质地图").edit(2, "折叠伞").edit(items.custom, "手机"))
        form.replace(form.get(text.id).toggle(0))
        val answers = form.answers()
        assertEquals(UserQuestionAnswer(listOf("水"), "纸质地图\n折叠伞\n手机"), answers[multi.id])
        assertEquals(UserQuestionAnswer(text = "回见"), answers[text.id])
        assertEquals(3, UserQuestions.output(source.questions, answers).size)
    }

    @Test fun blankDuplicatedAndMissingAnswersBlockSubmission() {
        val items = QuestionAnswerDraft(multi)
        assertNotNull(items.problem())
        assertNotNull(items.edit(0, "  ").problem())
        assertNotNull(items.toggle(0).edit(1, " 水 ").problem())
        assertNotNull(QuestionAnswerDraft(single).copy(selected = setOf(0, 1)).problem())
        assertThrows(IllegalArgumentException::class.java) { QuestionDrafts().open(source).answers() }
    }

    @Test fun draftsBelongToTheSessionAndInvocationAndMatchExactQuestionContent() {
        val vm = QuestionDrafts()
        val first = vm.open(source)
        first.replace(first.get(single.id).edit(0, "夜市").copy(editing = 0))
        val otherChat = vm.open(source.copy(request = request.copy(sessionId = "chat-2")))
        val otherCall = vm.open(source.copy(request = request.copy(id = "call-2")))
        assertTrue(otherChat.get(single.id).selected.isEmpty())
        assertTrue(otherCall.get(single.id).selected.isEmpty())
        assertSame(first, vm.open(source.copy()))
        assertEquals("夜市", first.get(single.id).value(0))
        assertEquals(0, first.get(single.id).editing)
        val changed = vm.open(source.copy(questions = listOf(single.copy(question = "明天去哪里？"))))
        assertFalse(first.active)
        assertTrue(changed.get(single.id).edits.isEmpty())
        vm.open(source.copy(request = request.copy(taskId = "other-task")))
        assertFalse(changed.active)
        assertTrue(otherChat.active && otherCall.active)
    }

    @Test fun expiryAndDeletionClearOnlyAffectedFormsAndNewViewModelsStartEmpty() {
        val vm = QuestionDrafts()
        val first = vm.open(source)
        val same = vm.open(source.copy(request = request.copy(id = "call-2")))
        val other = vm.open(source.copy(request = request.copy(sessionId = "chat-2")))
        same.replace(same.get(single.id).edit(1, "test"))
        vm.retain(request.sessionId, listOf(request.copy(status = ApprovalDecision.EXPIRED), same.source.request))
        assertFalse(first.active)
        assertTrue(same.active && other.active)
        assertThrows(IllegalStateException::class.java) { first.answers() }
        assertTrue(QuestionDrafts().open(same.source).get(single.id).edits.isEmpty())
        vm.prune(setOf(request.sessionId))
        assertFalse(other.active)
        assertTrue(same.active)
        vm.clear()
        assertFalse(same.active)
    }
}
