package com.simpletavern.app.stage.session

import android.os.SystemClock
import com.simpletavern.app.stage.scene.CardPrint.Suit
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.AttachmentRef
import com.simpletavern.core.model.ChatRole
import com.simpletavern.core.model.MessageCandidate
import com.simpletavern.core.model.MessageNode
import com.simpletavern.core.model.StError
import com.simpletavern.core.model.StreamEvent
import com.simpletavern.core.model.TaskKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * One card of the column as the scene prints it: a message, or the reply being written.
 * [stamp] changes whenever anything printed on it does.
 */
class StageCard(
    /** The message node, or "pending" (sent, not saved yet) or "live" (a new reply being written). */
    val key: String,
    val nodeId: String?,
    /** Its number among the cards, from 1. */
    val number: Int,
    val suit: Suit,
    val markdown: String,
    /** Versions of this message (a reply being redrawn counts its new one) and which one shows. */
    val versions: Int,
    val version: Int,
    /** The model is writing it now. */
    val live: Boolean,
    /** Live and still thinking: no answer written yet ([markdown] is then the reasoning so far, if any). */
    val thinking: Boolean,
    /** The text of every version, in order (the one showing is [markdown]). */
    val texts: List<String> = listOf(markdown),
    /** The reasoning (thinking) of every version, in order; blank where there was none. */
    val reasonings: List<String> = emptyList(),
    /** The saved candidate behind every version, in order (empty for a card not saved yet). */
    val candidateIds: List<String> = emptyList(),
    /** Images and files sent with the version showing (features F03–F05). */
    val attachments: List<AttachmentRef> = emptyList(),
    /** What every version cost, in order (features S26). */
    val usages: List<ReplyUsage?> = emptyList(),
    /** The session's context starts at this card (feature S23). */
    val contextStart: Boolean = false,
    /** The reasoning, tool calls and text of the rounds that led to this reply, in order. */
    val process: List<ProcessBlock> = emptyList(),
    /** The messages of those rounds, which stand and fall with this card. */
    val runNodes: List<String> = emptyList(),
    /** A reply that stopped in the middle of its tool calls: it has no text of its own to edit or copy. */
    val processOnly: Boolean = false,
) {
    private val composed = HashMap<Pair<Int, Set<Int>>, String>()

    /** The Markdown version [v] prints, with the boxes in [opened] open; null for a new version not begun. */
    fun display(v: Int, opened: Set<Int>): String? {
        val text = (if (v == version) markdown else texts.getOrNull(v)) ?: return null
        val thought = reasonings.getOrNull(v).orEmpty()
        if (process.isEmpty() && thought.isBlank()) return text
        return composed.getOrPut(v to opened) { CardProcess.compose(process, thought, text, opened, live && thinking && v == version) }
    }

    val stamp: Int = listOf(markdown, versions, version, live, thinking, number, suit, attachments.size, contextStart).hashCode()
    val role get() = when (suit) { Suit.USER -> ChatRole.user; Suit.CHARACTER -> ChatRole.assistant; Suit.SYSTEM -> ChatRole.system }
}

/**
 * A session being played on the stage (dev-plan stage 3): every message, oldest first, kept current while the
 * player writes and the model replies, plus the reply being streamed. All of the session is read once
 * (`pageMessages` pages oldest first); after that only its newest end changes, so `observeMessages` watches the
 * newest [TAIL] nodes and they are merged in by node id.
 *
 * With [fake] (screenshots on the emulator, which has no API key) nothing is sent: a canned reply is streamed
 * locally and nothing is written to the database.
 */
class LiveSession(
    private val core: SimpleTavernCore,
    val chatId: String,
    private val fake: Boolean = false,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var nodes: List<MessageNode> = emptyList()
    private var isGroup = false

    private val _cards = MutableStateFlow<List<StageCard>>(emptyList())
    val cards: StateFlow<List<StageCard>> = _cards
    private val _generating = MutableStateFlow(false)
    /** A reply is being written (from sending until it is saved, stopped or failed). */
    val generating: StateFlow<Boolean> = _generating
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** Things to tell the player: errors, mostly. */
    val notices: SharedFlow<String> = _notices

    /**
     * The reply being written: its text so far, its reasoning so far, and the node it is a new version of (null
     * for a new message). [after] is the newest node when it was asked for: the backend saves a new reply's node
     * (empty) as it starts, and the first assistant node after that is the one this card stands for, so the
     * card holds that node's place in the column and the saved reply takes over the same place. [savedAs] is
     * the candidate the backend saved it as, once done: the live card stays until that candidate shows up with
     * its text, so the card never blinks out in between.
     */
    private class Live(
        val text: String,
        val reasoning: String,
        val target: String?,
        val after: String?,
        val savedAs: String? = null,
        val doneAt: Long = 0L,
    ) {
        val thinking get() = text.isEmpty()
        /** Something was written (an answer, or reasoning): the backend keeps it when the reply stops or is cut off. */
        val wrote get() = text.isNotEmpty() || reasoning.isNotBlank()
        val markdown get() = text
        fun with(text: String = this.text, reasoning: String = this.reasoning) = Live(text, reasoning, target, after, savedAs, doneAt)
    }
    private var live: Live? = null
    /** The node or candidate the session's context starts at. */
    private var contextStart: String? = null
    /** Each candidate's figures with the record they came from, so a reply being written does not decode them all again. */
    private val usageCache = HashMap<String, Pair<String?, ReplyUsage?>>()
    private val callsCache = HashMap<String, Pair<String?, List<CardProcess.Call>>>()
    private fun callsOf(c: MessageCandidate): List<CardProcess.Call> {
        if (c.toolCallsJson.isNullOrBlank()) return emptyList()
        callsCache[c.id]?.takeIf { it.first == c.toolCallsJson }?.let { return it.second }
        return CardProcess.callsOf(c.toolCallsJson).also { callsCache[c.id] = c.toolCallsJson to it }
    }
    private fun usageOf(c: MessageCandidate): ReplyUsage? {
        usageCache[c.id]?.takeIf { it.first == c.generationMetadataJson }?.let { return it.second }
        return CardStats.usageOf(c).also { usageCache[c.id] = c.generationMetadataJson to it }
    }
    /** Sent and not yet saved: the text, and the newest node when it was sent. */
    private var pending: Pair<String, String?>? = null
    /** What was sent with the pending text. */
    private var pendingFiles: List<AttachmentRef> = emptyList()
    private var taskId: String? = null
    /** The last generation task seen, to ask why it failed when it ends without saying. */
    private var lastTask: String? = null
    private var errorShown = false
    /** Candidates saved by replies finished in this visit (a group turn's earlier speakers), never a live slot. */
    private val finished = HashSet<String>()

    suspend fun load() {
        isGroup = runCatching { core.getChat(chatId).isGroup }.getOrDefault(false)
        readAll()
        if (fake) return
        scope.launch {
            // Newest first; merged at the newest end.
            core.observeMessages(chatId, limit = TAIL).collect { tail -> merge(tail.asReversed()) }
        }
        scope.launch { core.observeActiveTasks().collect { tasks ->
            val task = tasks.firstOrNull { it.chatId == chatId && (it.kind == TaskKind.CHAT_GENERATION || it.kind == TaskKind.GROUP_GENERATION) }
            taskId = task?.id
            if (task != null) lastTask = task.id
            refreshGenerating()
        } }
        listen()
    }

    /** Reads the session again after it changed elsewhere (cleaned from its page); refused while a reply is written. */
    suspend fun refresh() { if (!_generating.value) readAll() }

    /** Reads every message again (after a change in the middle, which the watched tail does not see) and shows it. */
    private suspend fun readAll() {
        contextStart = runCatching { core.getChat(chatId).overrides.contextStartMessageId }.getOrNull()
        nodes = buildList {
            var offset = 0
            while (true) {
                val page = core.pageMessages(chatId, PAGE, offset)
                addAll(page)
                if (page.size < PAGE) break
                offset += PAGE
            }
        }
        publish()
    }

    /**
     * Streams deltas into the live card. The events the backend replays on subscribing are history, so their errors
     * stay quiet: counted from its replay cache, not timed, so an error that comes quickly after opening still shows.
     */
    private fun listen() {
        val events = core.observeGeneration(chatId)
        var replayed = (events as? SharedFlow<*>)?.replayCache?.size ?: 0
        scope.launch {
            events.collect { ev ->
                val history = replayed > 0
                if (history) replayed--
                if (!history) android.util.Log.i("Stage", "generation event ${ev::class.simpleName}" + if (ev is StreamEvent.Done) " ok=${ev.ok}" else "")
                when (ev) {
                    is StreamEvent.Delta -> {
                        // Joined mid-reply (the session opened while it was written): it stands for the newest node.
                        val base = live ?: Live("", "", null, null)
                        live = when {
                            !ev.reasoning -> base.with(text = base.text + ev.text)
                            base.text.isEmpty() -> base.with(reasoning = base.reasoning + ev.text)
                            else -> base
                        }
                    }
                    // The round written so far is saved with this call: from here it shows as the saved round does.
                    is StreamEvent.ToolCall -> live = live?.let { Live("", "", it.target, it.after) }
                    is StreamEvent.Done -> {
                        ev.assistantMessageId?.let { finished += it }
                        live = when {
                            // The next speaker of a group turn: a new card after the one just saved.
                            ev.continuation -> live?.let { Live("", "", null, nodes.lastOrNull()?.id) }
                            live == null -> null
                            // Stopped or cut off part way: what was written is saved, and shows where it was written.
                            ev.ok || live!!.wrote -> live!!.let { Live(it.text, it.reasoning, it.target, it.after, ev.assistantMessageId, SystemClock.elapsedRealtime()) }
                            else -> null
                        }
                        // Failed without an error event (stopped, interrupted): say why if the task knows.
                        if (!ev.ok && !ev.continuation && !history && !errorShown) lastTask?.let { id ->
                            launch { runCatching { core.getTask(id) }.getOrNull()?.errorMessage?.let { _notices.tryEmit(it) } }
                        }
                        errorShown = false
                    }
                    is StreamEvent.Error -> {
                        // The Done after it says where anything written was saved; with nothing written there is none.
                        if (live?.wrote != true) live = null
                        if (!history) { _notices.tryEmit(ev.message); errorShown = true }
                    }
                    else -> return@collect
                }
                refreshGenerating()
                publish()
            }
        }
    }

    private fun merge(tail: List<MessageNode>) {
        if (tail.isEmpty()) return
        val at = nodes.indexOfFirst { it.id == tail.first().id }
        nodes = when {
            at >= 0 -> nodes.subList(0, at) + tail
            // More new nodes than the tail holds, or the session was rewritten: read it all again.
            nodes.size > tail.size -> { scope.launch { runCatching { readAll() } }; return }
            else -> tail
        }
        publish()
    }

    private fun refreshGenerating() {
        _generating.value = taskId != null || live?.let { it.savedAs == null } == true || (fake && live != null)
    }

    private fun publish() {
        val lv = live
        // The live reply is saved: drop it once its candidate has its text (or after a while, whatever happened).
        // A new version must have landed in the node it is a version of, not just in the node it was written in.
        if (lv?.savedAs != null) {
            val home = if (lv.target != null) nodes.filter { it.id == lv.target } else nodes
            val saved = home.any { n -> n.candidates.any { it.id == lv.savedAs && (it.content.isNotBlank() || !it.reasoningContent.isNullOrBlank()) } }
            if (saved || SystemClock.elapsedRealtime() - lv.doneAt > 3000) live = null
        }
        pending?.let { (_, before) ->
            val start = nodes.indexOfFirst { it.id == before } + 1
            if (nodes.drop(start).any { it.selected?.role == ChatRole.user }) pending = null
        }
        val out = ArrayList<StageCard>(nodes.size + 2)
        var number = 0
        val l = live
        val slot = l?.takeIf { it.target == null }?.let { slotOf(it) }
        // A new version is written into a node of its own at the end, moved into the node it is a version of only
        // once it is done: until then everything after that node is the reply being written, not a new card.
        val targetAt = l?.target?.let { t -> nodes.indexOfFirst { it.id == t } } ?: -1
        val results = HashMap<String, String>()
        for (n in nodes) n.selected?.takeIf { it.role == ChatRole.tool }?.let { m -> m.toolCallId?.let { results[it] = m.content } }
        // The rounds of a reply that used tools go on the card of the reply they lead to.
        val run = ArrayList<ProcessBlock>()
        val runNodes = ArrayList<String>()
        val runFiles = ArrayList<AttachmentRef>()
        var lastRound: MessageNode? = null
        fun clearRun() { run.clear(); runNodes.clear(); runFiles.clear(); lastRound = null }
        // Rounds that lead to no reply (stopped, or a call that failed) make a card of their own.
        fun closeRun() {
            val last = lastRound ?: return
            out += StageCard(last.id, last.id, ++number, Suit.CHARACTER, "", 1, 0, live = false, thinking = false, process = run.toList(),
                runNodes = runNodes.filter { it != last.id }, processOnly = true, attachments = runFiles.toList(),
                contextStart = contextStart != null && contextStart in runNodes)
            clearRun()
        }
        for ((at, node) in nodes.withIndex()) {
            if (targetAt >= 0 && at > targetAt) break
            val m = node.selected ?: continue
            if (m.role == ChatRole.tool) {
                if (lastRound != null) { runNodes += node.id; runFiles += m.images + m.attachments }
                continue
            }
            val calls = if (m.role == ChatRole.assistant) callsOf(m) else emptyList()
            if (calls.isNotEmpty() && node.id != l?.target) {
                m.reasoningContent?.takeIf { it.isNotBlank() }?.let { run += ProcessBlock.Thought(it) }
                if (m.content.isNotBlank()) run += ProcessBlock.Said(m.content)
                calls.forEach { run += ProcessBlock.ToolUse(it.name, it.arguments, results[it.id]) }
                runNodes += node.id
                runFiles += m.images + m.attachments
                lastRound = node
                continue
            }
            if (m.role != ChatRole.assistant) closeRun()
            val suit = suitOf(m.role) ?: continue
            val texts = node.candidates.map { it.content }
            val reasonings = node.candidates.map { it.reasoningContent.orEmpty() }
            val usages = node.candidates.map(::usageOf)
            val starts = contextStart != null && (contextStart == node.id || contextStart in runNodes || node.candidates.any { it.id == contextStart })
            if (l != null && l.target == node.id) {
                out += StageCard(node.id, node.id, ++number, suit, l.markdown, node.candidates.size + 1, node.candidates.size, live = true, thinking = l.thinking, texts = texts + l.markdown, reasonings = reasonings + l.reasoning, usages = usages, contextStart = starts, candidateIds = node.candidates.map { it.id }, process = run.toList(), runNodes = runNodes.toList())
                clearRun()
                continue
            }
            // The new reply's node, saved empty when it starts and filled in as it ends: the live card holds its place.
            if (l != null && node.id == slot) {
                out += StageCard(node.id, node.id, ++number, suit, l.markdown, 1, 0, live = true, thinking = l.thinking, reasonings = listOf(l.reasoning), process = run.toList(), runNodes = runNodes.toList())
                clearRun()
                continue
            }
            // Empty (a reply that failed before a word): no card. A reply stopped while thinking keeps its reasoning.
            if (run.isEmpty() && m.content.isBlank() && m.reasoningContent.isNullOrBlank() && m.images.isEmpty() && m.attachments.isEmpty()) continue
            out += StageCard(node.id, node.id, ++number, suit, m.content, node.candidates.size, node.selectedIndex, live = false, thinking = false, texts = texts, reasonings = reasonings, usages = usages, contextStart = starts, candidateIds = node.candidates.map { it.id }, attachments = runFiles + m.images + m.attachments, process = run.toList(), runNodes = runNodes.toList())
            clearRun()
        }
        // The reply being written carries on from its saved rounds; anything else ends them here.
        val liveAtEnd = l != null && l.target == null && slot == null && pending == null
        if (!liveAtEnd) closeRun()
        fakeSaved.forEachIndexed { i, (suit, text) ->
            out += StageCard("fake-$i", null, ++number, suit, text, 1, 0, live = false, thinking = false, reasonings = listOf(if (suit == Suit.CHARACTER) FAKE_REASONING.repeat(6) else ""))
        }
        pending?.let { (text, _) -> out += StageCard("pending", null, ++number, Suit.USER, text, 1, 0, live = false, thinking = false, attachments = pendingFiles) }
        if (l != null && l.target == null && slot == null) {
            out += StageCard("live", null, ++number, Suit.CHARACTER, l.markdown, 1, 0, live = true, thinking = l.thinking, reasonings = listOf(l.reasoning), process = run.toList(), runNodes = runNodes.toList())
        }
        _cards.value = out
    }

    /**
     * The node a new reply [l] stands for: the newest node, if it is an assistant's that came after [Live.after]
     * and is not a reply already finished. Without [Live.after] (joined mid-reply) only an empty one will do.
     */
    private fun slotOf(l: Live): String? {
        val node = nodes.lastOrNull() ?: return null
        val m = node.selected ?: return null
        if (m.role != ChatRole.assistant || callsOf(m).isNotEmpty() || node.id == l.after || node.candidates.any { it.id in finished }) return null
        if (l.after == null || nodes.none { it.id == l.after }) return node.id.takeIf { m.content.isBlank() }
        return node.id
    }

    /** Sends [text] (with [files], imported already) as the player's message and starts the reply; false when it cannot be sent now. */
    fun send(text: String, files: List<AttachmentRef> = emptyList()): Boolean {
        val body = text.trim()
        if (body.isEmpty() || _generating.value) return false
        if (fake) fakeSaved += Suit.USER to body else { pending = body to nodes.lastOrNull()?.id; pendingFiles = files }
        live = Live("", "", null, nodes.lastOrNull()?.id)
        refreshGenerating()
        publish()
        if (fake) { fakeReply(); return true }
        scope.launch {
            val ids = files.map { it.id }
            runCatching { if (isGroup) core.startGroupGeneration(chatId, body, attachmentIds = ids) else core.startGeneration(chatId, body, attachmentIds = ids) }
                .onFailure { e -> pending = null; live = null; refreshGenerating(); publish(); _notices.tryEmit(e.readable()) }
        }
        return true
    }

    /**
     * Asks again for a reply to the player's message at the end, which got none (it failed, or was stopped before
     * a word came); false when there is nothing to answer or a reply is being written.
     */
    fun retry(): Boolean {
        val last = _cards.value.lastOrNull() ?: return false
        if (_generating.value || last.suit != Suit.USER || last.live) return false
        live = Live("", "", null, nodes.lastOrNull()?.id)
        refreshGenerating()
        publish()
        if (fake) { fakeReply(); return true }
        scope.launch {
            runCatching { if (isGroup) core.startGroupGeneration(chatId, null) else core.startGeneration(chatId, null) }
                .onFailure { e -> live = null; refreshGenerating(); publish(); _notices.tryEmit(e.readable()) }
        }
        return true
    }

    fun stop() {
        if (fake) { fakeJob?.cancel(); live?.let { if (it.text.isNotEmpty()) fakeSaved += Suit.CHARACTER to it.text }; live = null; refreshGenerating(); publish(); return }
        val t = taskId ?: run { live = null; refreshGenerating(); publish(); return }
        scope.launch { runCatching { core.stopTask(t) }.onFailure { e -> _notices.tryEmit(e.readable()) } }
    }

    /**
     * Shows version [to] of card [index]; one past its last (only on the newest reply) writes a new one. False
     * when there is no such version.
     */
    fun swipe(index: Int, to: Int): Boolean {
        val card = _cards.value.getOrNull(index) ?: return false
        val nodeId = card.nodeId ?: return false
        if (card.live || _generating.value) return false
        val newest = index == _cards.value.lastIndex
        return when {
            to == card.version -> true
            to in 0 until card.versions -> { scope.launch { runCatching { core.selectCandidate(nodeId, to) }.onFailure { e -> _notices.tryEmit(e.readable()) } }; true }
            to == card.versions && newest && card.suit == Suit.CHARACTER -> {
                live = Live("", "", nodeId, null)
                refreshGenerating()
                publish()
                if (fake) { fakeReply(); return true }
                scope.launch {
                    runCatching { core.startRegeneration(chatId, nodeId) }
                        .onFailure { e -> live = null; refreshGenerating(); publish(); _notices.tryEmit(e.readable()) }
                }
                true
            }
            else -> false
        }
    }

    // --- what a long press on a card offers (M1a) ---------------------------------------------------------------
    // Each is refused (false, or an error) while a reply is being written, and reads the session again after,
    // since a change in the middle of it is not one the watched tail sees.

    /** A saved card at [index], at rest: what the operations below act on. */
    private fun saved(index: Int): StageCard? =
        _cards.value.getOrNull(index)?.takeIf { it.nodeId != null && !it.live && !_generating.value && !fake }

    /** Replaces the text of the version card [index] shows with [text]. */
    suspend fun edit(index: Int, text: String) {
        val card = saved(index) ?: throw IllegalStateException(BUSY)
        core.editSelected(card.nodeId!!, text)
        readAll()
    }

    /** Replaces the text of user card [index], deletes the cards after it and asks for a reply (feature S16). */
    suspend fun editAndSend(index: Int, text: String) {
        val card = saved(index) ?: throw IllegalStateException(BUSY)
        core.editSelectedAndTruncate(card.nodeId!!, text)
        readAll()
        if (!regenerateFrom(index)) throw IllegalStateException(BUSY)
    }

    /** Makes the session's context start at card [index] (feature S23), or at the beginning. */
    suspend fun setContextStart(index: Int?) {
        val node = index?.let { i -> (saved(i) ?: throw IllegalStateException(BUSY)).let { it.runNodes.firstOrNull() ?: it.nodeId } }
        val chat = core.getChat(chatId)
        core.saveChat(chat.copy(overrides = chat.overrides.copy(contextStartMessageId = node,
            contextStartKeepBeforeMessages = chat.overrides.contextStartKeepBeforeMessages.takeIf { node != null })))
        readAll()
    }

    /** Deletes card [index]'s message, every version of it; the cards after it stay. */
    suspend fun delete(index: Int) {
        val card = saved(index) ?: throw IllegalStateException(BUSY)
        card.runNodes.forEach { core.deleteMessageNode(it) }
        core.deleteMessageNode(card.nodeId!!)
        readAll()
    }

    /** Deletes the version card [index] shows; the card then shows one of the others. Only for a card with more than one. */
    suspend fun deleteVersion(index: Int) {
        val card = saved(index) ?: throw IllegalStateException(BUSY)
        require(card.versions > 1) { "只有这一个版本" }
        core.deleteCandidate(card.nodeId!!, card.candidateIds[card.version])
        readAll()
    }

    /** How many cards come after [index]: what [regenerateFrom] deletes. */
    fun after(index: Int): Int = (_cards.value.size - 1 - index).coerceAtLeast(0)

    /**
     * Starts over from card [index] (feature S19, the author's way in rikkahub): everything after it is deleted
     * first, then a reply is asked for — a new version of it when it is a reply, an answer to it when it is the
     * player's. False when it cannot start now.
     */
    fun regenerateFrom(index: Int): Boolean {
        val card = saved(index) ?: return false
        if (card.suit == Suit.SYSTEM) return false
        val nodeId = card.nodeId!!
        val reply = card.suit == Suit.CHARACTER
        live = if (reply) Live("", "", nodeId, null) else Live("", "", null, nodeId)
        refreshGenerating()
        // A reply being rewritten shows so at once (the cards after it go with it), not its old text until they are deleted.
        if (reply) publish()
        scope.launch {
            runCatching {
                core.truncateMessagesAfter(nodeId)
                readAll()
                if (reply) core.startRegeneration(chatId, nodeId) else core.startGeneration(chatId, null)
            }.onFailure { e -> live = null; refreshGenerating(); publish(); _notices.tryEmit(e.readable()) }
        }
        return true
    }

    /** A new session with everything up to and including card [index] (feature S20); this one stays as it is. */
    suspend fun fork(index: Int): String {
        val card = saved(index) ?: throw IllegalStateException(BUSY)
        return core.forkChat(chatId, card.nodeId!!).id
    }

    private var fakeJob: Job? = null

    private fun fakeReply() {
        fakeJob = scope.launch {
            delay(500)
            // Some reasoning first, as a thinking model streams it.
            // A long chain, to see it scroll on the card as it grows.
            for (piece in FAKE_REASONING.repeat(6).chunked(6)) {
                val l = live ?: return@launch
                live = l.with(reasoning = l.reasoning + piece)
                publish()
                delay(60)
            }
            for (piece in FAKE_REPLY.chunked(3)) {
                val l = live ?: return@launch
                live = l.with(text = l.text + piece)
                publish()
                delay(45)
            }
            // Nothing is saved: the reply stays as a card of this visit only.
            if (live?.target == null) fakeSaved += Suit.CHARACTER to FAKE_REPLY
            live = null
            refreshGenerating()
            publish()
        }
    }

    /** Fake mode: what was sent and replied, in order, kept only here. */
    private val fakeSaved = mutableListOf<Pair<Suit, String>>()

    fun close() { scope.cancel() }

    private fun suitOf(role: ChatRole) = when (role) {
        ChatRole.user -> Suit.USER
        ChatRole.assistant -> Suit.CHARACTER
        ChatRole.system -> Suit.SYSTEM
        else -> null
    }

    private fun Throwable.readable(): String = (this as? StError)?.message ?: message ?: javaClass.simpleName

    companion object {
        private const val PAGE = 500
        private const val BUSY = "正在写回复，等它写完再改"
        /** Newest nodes watched for changes: well over what one turn adds. */
        private const val TAIL = 40
        private const val FAKE_REASONING = "老陈刚从雨里回来，情绪比昨天平稳。他会先招呼对方坐下，再提粥和豆芽——日常的小事最能说明他在慢慢好起来。手背上的红痕要轻描淡写地带过，不点破。"
        private val FAKE_REPLY = """
            雨还在下。老陈把伞斜过来一点，替你挡住檐角滴下的水。

            “你来得正好，”他说，“锅里的粥刚熬好，豆芽也是今早才发的。”

            他转身去拿碗，脚步比昨天轻快了些。灶台上那盏小灯晃了一下，**光落在他的手背上**，那道红痕已经淡得快看不见了。

            > 有些事，不必问得太清楚。

            你在桌边坐下，听见窗外的雨声一阵紧过一阵。
        """.trimIndent()
    }
}
