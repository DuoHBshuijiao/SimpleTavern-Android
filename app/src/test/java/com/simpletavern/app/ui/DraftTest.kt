package com.simpletavern.app.ui

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.simpletavern.core.model.AttachmentRef
import org.junit.Assert.*
import org.junit.Test

class DraftTest {
    private val message = TextFieldValue("故乡".repeat(5000), TextRange(12, 17))
    private val files = listOf(AttachmentRef("a", "a.txt", "text/plain", "mock/a.txt"))
    private fun draft() = Draft().also { it.text = message; it.files = files }

    @Test fun unsavedSendRestoresSelectionAndAttachments() {
        val d = draft()
        assertFalse(d.submit { _, _, _ -> false })
        assertEquals(message, d.text)
        assertEquals(files, d.files)
        lateinit var recover: () -> Unit
        assertTrue(d.submit { _, _, callback -> recover = callback; true })
        assertEquals("", d.text.text)
        assertTrue(d.files.isEmpty())
        recover()
        assertEquals(message, d.text)
        assertEquals(files, d.files)
        assertEquals(0, d.recoverable)
    }

    @Test fun onlyFilesCanBeSentAndRestoredButEmptyInputCannot() {
        val d = Draft()
        assertFalse(d.submit { _, _, _ -> true })
        repeat(21) { d.attach(files.first().copy(id = it.toString())) }
        assertEquals(20, d.files.size)
        lateinit var recover: () -> Unit
        assertTrue(d.submit("one") { _, _, callback -> recover = callback; true })
        assertTrue(d.files.isEmpty())
        recover()
        assertEquals(20, d.files.size)
    }

    @Test fun fullEditorKeepsOrDiscardsSelectionAndDefersFailedSend() {
        val d = draft()
        lateinit var recover: () -> Unit
        d.submit("first") { _, _, callback -> recover = callback; true }
        val next = TextFieldValue("下一句", TextRange(2))
        d.expand(next)
        recover()
        assertEquals(1, d.recoverable)
        assertEquals(next, d.expanded)
        d.closeEditor(true)
        assertEquals(next, d.text)
        d.expand(message)
        d.closeEditor(false)
        assertEquals(next, d.text)
        d.recover()
        assertEquals(message, d.text)
        assertEquals(files, d.files)
    }

    @Test fun attachmentCompletionMergesWithCurrentSelection() {
        val d = draft()
        d.copying = true
        d.files = emptyList()
        val second = files.first().copy(id = "b")
        val third = files.first().copy(id = "c")
        d.attach(third)
        d.attach(second)
        d.attach(second)
        assertEquals(listOf(third, second), d.files)
    }

    @Test fun lateFailureCannotOverwriteNewInputOrAnotherChat() {
        val a = draft()
        val b = Draft()
        lateinit var recover: () -> Unit
        a.submit { _, _, callback -> recover = callback; true }
        a.text = TextFieldValue("下一句")
        b.text = TextFieldValue("另一位")
        recover()
        assertEquals("下一句", a.text.text)
        assertEquals(1, a.recoverable)
        a.recover()
        assertEquals(message, a.text)
        assertEquals(files, a.files)
        a.recover()
        assertEquals("下一句", a.text.text)
        assertEquals("另一位", b.text.text)
        assertTrue(b.files.isEmpty())
    }
}
