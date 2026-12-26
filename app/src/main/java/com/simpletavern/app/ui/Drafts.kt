package com.simpletavern.app.ui

import androidx.compose.runtime.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Keep typing and composition on Main. Only committed text and selection go to local storage. */
internal class Drafts : ViewModel() {
    private val byChat = mutableMapOf<String, Draft>()
    fun get(id: String, core: SimpleTavernCore) = byChat.getOrPut(id) { Draft(id, core, viewModelScope) }
    fun remove(id: String) { byChat.remove(id)?.detach() }
    fun prune(ids: Set<String>) { (byChat.keys - ids).forEach(::remove) }
    fun releaseSavedExcept(current: String?) {
        byChat.filter { (id, draft) -> id != current && draft.safeToRelease }.keys.forEach(::remove)
    }
    fun clear() = prune(emptySet())
    fun flushAll() = byChat.values.forEach { it.saveSoon() }
}

private fun TextFieldValue.toDraft(files: List<AttachmentRef> = emptyList()) =
    ComposerValue(text, selection.start, selection.end, files)
private fun ComposerValue.toField() = TextFieldValue(text, TextRange(start, end))

internal class Draft(
    private val id: String = "",
    private val core: SimpleTavernCore? = null,
    private val scope: CoroutineScope? = null,
) {
    private val writer = Mutex()
    private var session: DraftSession? = null
    private var detached = false
    private var revision = 0L
    private var saved = 0L
    private var timer: Job? = null
    private var pending by mutableStateOf<DraftDelivery?>(null)
    val delivering get() = pending != null
    var uncertain by mutableStateOf(false)
        private set
    private val unsent = mutableStateListOf<ComposerValue>()
    val recoverable get() = unsent.size
    var saveFailed by mutableStateOf(false)
        private set
    var copying by mutableStateOf(false)
    private var input by mutableStateOf(TextFieldValue(""))
    private var attachments by mutableStateOf(emptyList<AttachmentRef>())
    var expanded by mutableStateOf<TextFieldValue?>(null)
        private set
    var text: TextFieldValue
        get() = input
        set(value) {
            val persist = value.text != input.text || value.selection != input.selection
            input = value
            if (persist) changed()
        }
    var files: List<AttachmentRef>
        get() = attachments
        set(value) { attachments = value; changed(immediate = true) }

    suspend fun open() = writer.withLock {
        if (session != null || core == null || detached) return@withLock
        val opened = withContext(Dispatchers.IO) { core.openChatDraft(id) }
        if (detached) return@withLock
        session = opened.copy(initial = ChatDraft())
        restore(opened.initial.current)
        unsent.addAll(opened.initial.alternatives)
        expanded = opened.initial.expanded?.toField()
    }

    val safeToRelease get() = session != null && revision == saved && !copying && !delivering && !saveFailed

    fun detach() { detached = true; timer?.cancel() }

    private fun changed(immediate: Boolean = false) {
        revision++
        saveSoon(if (immediate) 0 else 220)
    }

    fun saveSoon(wait: Long = 0) {
        if (session == null || detached || revision == saved) return
        timer?.cancel()
        if (wait == 0L) {
            // Enter the final save before onStop/onDispose can cancel the ViewModel. Even if an
            // earlier save holds the mutex, the latest change must still take its turn.
            timer = null
            scope?.launch(start = CoroutineStart.UNDISPATCHED) {
                withContext(NonCancellable) { saveOrWarn() }
            }
        } else timer = scope?.launch {
            delay(wait)
            timer = null
            saveOrWarn()
        }
    }

    private suspend fun saveOrWarn() {
        try { flush() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { saveFailed = true }
    }

    /** Serialize saves with send registration. A debounce may cancel a timer, never an active write. */
    suspend fun flush() = writer.withLock {
        val opened = session ?: return@withLock
        if (detached) throw IllegalStateException("会话已关闭")
        if (saved == revision) return@withLock
        val target = revision
        val value = ChatDraft(snapshot(), unsent.toList(), expanded?.toDraft(), pending)
        withContext(NonCancellable + Dispatchers.IO) { core!!.saveChatDraft(opened, target, value) }
        saved = target
        saveFailed = false
    }

    fun attach(file: AttachmentRef) {
        if (files.size < 20 && files.none { it.id == file.id }) files = files + file
    }

    fun expand(value: TextFieldValue) {
        expanded = value
        changed()
    }

    fun closeEditor(commit: Boolean) {
        if (commit) expanded?.let { input = it.copy(composition = null) }
        expanded = null
        changed(immediate = true)
    }

    private fun snapshot() = input.toDraft(files)
    private fun restore(value: ComposerValue) {
        input = value.toField()
        attachments = value.files
    }

    fun submit(token: String? = null, send: (String, List<AttachmentRef>, () -> Unit) -> Boolean): Boolean {
        if (delivering || copying || (text.text.isBlank() && files.isEmpty())) return false
        val outgoing = snapshot()
        val accepted = send(outgoing.text, outgoing.files) {
            restoreUnsent(token, outgoing)
        }
        if (accepted) {
            pending = token?.let { DraftDelivery(it, outgoing) }
            restore(ComposerValue())
            changed(immediate = true)
        }
        return accepted
    }

    private fun restoreUnsent(token: String?, outgoing: ComposerValue) {
        if (pending?.token == token) {
            pending = null
            uncertain = false
        }
        if (snapshot().empty && !copying && expanded == null) restore(outgoing)
        else if (snapshot() != outgoing && outgoing !in unsent) unsent.add(outgoing)
        changed(immediate = true)
    }

    fun delivered(token: String) {
        if (pending?.token == token) {
            // Already committed by the database worker in the same transaction as the message.
            pending = null
            uncertain = false
        }
    }

    suspend fun deliveryStatus(token: String): Boolean? {
        val opened = session ?: return null
        val known = try { withContext(Dispatchers.IO) { core!!.chatDraftDelivered(opened, token) } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        if (known == null && pending?.token == token) uncertain = true
        return known
    }

    suspend fun retryDelivery() {
        val request = pending ?: return
        val result = deliveryStatus(request.token)
        if (request != pending) return
        when (result) {
            true -> delivered(request.token)
            false -> restoreUnsent(request.token, request.value)
            null -> throw IllegalStateException("暂时无法核实这条消息是否已发送，请稍后重试")
        }
    }

    /** Rotate instead of overwriting whatever the user typed during the request. */
    fun recover() {
        if (copying || unsent.isEmpty()) return
        val old = snapshot()
        restore(unsent.removeAt(0))
        if (!old.empty) unsent.add(old)
        changed(immediate = true)
    }
}

/** Replace a marked passage or insert at the caret. At the end, keep the previous paragraph break. */
internal fun TextFieldValue.insertQuickMessage(message: String): TextFieldValue {
    val left = selection.min
    val right = selection.max
    val prefix = if (left == text.length && text.isNotBlank()) text.trimEnd() + "\n\n"
        else if (left == text.length) "" else text.take(left)
    return TextFieldValue(prefix + message + text.drop(right), TextRange(prefix.length + message.length))
}
