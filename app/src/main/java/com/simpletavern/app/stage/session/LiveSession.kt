package com.simpletavern.app.stage.session

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.simpletavern.core.model.WebSearchOptions
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.data.Jsonx
import com.simpletavern.core.model.GenerationMetadata
import com.simpletavern.core.model.isSystemInput
import com.simpletavern.core.model.GroupGenerationOptions
import com.simpletavern.core.model.AttachmentRef
import com.simpletavern.core.model.ChatRole
import com.simpletavern.core.model.ContentRegexProjector
import com.simpletavern.core.model.MessageCandidate
import com.simpletavern.core.model.MessageNode
import com.simpletavern.core.model.StError
import com.simpletavern.core.model.StreamEvent
import com.simpletavern.core.model.TaskKind
import com.simpletavern.core.model.TaskSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class Suit { USER, CHARACTER, SYSTEM }

/** The current owner of a group is not necessarily the author of a message or one of its variants. */
data class CardSpeaker(
    val suit: Suit, val characterId: String?, val name: String?, val avatar: String?, val former: Boolean = false,
)

private fun MessageCandidate.hasPayload(): Boolean =
    content.isNotBlank() || !reasoningContent.isNullOrBlank() || images.isNotEmpty() || attachments.isNotEmpty()

internal fun List<MessageNode>.hasSavedReply(candidateId: String, target: String?): Boolean =
    any { node ->
        (target == null || node.id == target) && node.candidates.any { it.id == candidateId && it.hasPayload() }
    }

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
    val senderName: String? = null,
    val senderAvatar: String? = null,
    /** One per group version, including the temporary streaming version. Empty for solo conversations. */
    val speakers: List<CardSpeaker> = emptyList(),
    /** Evidence for the displayed candidate only. Never display another version's sources. */
    val web: List<SearchStep> = emptyList(),
    /** Original selected text. Use these fields for editing and copying the source. */
    val rawMarkdown: String = markdown,
    val rawReasoning: String = reasonings.getOrNull(version).orEmpty(),
    /** Original version texts for a hit from the cross-conversation source index.
     * Reuse [texts] whenever the displayed versions are unchanged. */
    val rawTexts: List<String> = texts,
) {
    val characterId get() = speakers.getOrNull(version)?.characterId
    private val composed = HashMap<Pair<Int, Set<Int>>, String>()

    /** The Markdown version [v] prints, with the boxes in [opened] open; null for a new version not begun. */
    fun display(v: Int, opened: Set<Int>): String? {
        val text = (if (v == version) markdown else texts.getOrNull(v)) ?: return null
        val thought = reasonings.getOrNull(v).orEmpty()
        if (process.isEmpty() && thought.isBlank()) return text
        return composed.getOrPut(v to opened) { CardProcess.compose(process, thought, text, opened, live && thinking && v == version) }
    }

    val stamp: Int get() = listOf(markdown, versions, version, live, thinking, number, suit, attachments.size, contextStart).hashCode()
    val role get() = when (suit) { Suit.USER -> ChatRole.user; Suit.CHARACTER -> ChatRole.assistant; Suit.SYSTEM -> ChatRole.system }
}

/**
 * An immutable snapshot shared by adjacent deltas. [history] is owned by the publisher and never
 * mutated after publication. Keep a direct reference to it, never a chain of previous snapshots.
 */
internal class StreamingCards(
    private val history: List<StageCard>,
    private val reply: StageCard,
) : AbstractList<StageCard>(), RandomAccess {
    override val size get() = history.size + 1
    override fun get(index: Int) = if (index == history.size) reply else history[index]

    // StateFlow compares every emission. A normal List would walk the whole common prefix here.
    override fun equals(other: Any?): Boolean {
        if (other is List<*> && (other.size != size || other.lastOrNull() !== reply)) return false
        if (other !is StreamingCards) return super.equals(other)
        return reply == other.reply && (history === other.history || history == other.history)
    }

    override fun hashCode() = super.hashCode()

    fun withDelta(text: String, reasoning: String, sourceText: String = text, sourceReasoning: String = reasoning): StreamingCards = with(reply) {
        // Regeneration appends one live version after the previously saved candidates.
        val updated = List(versions) { if (it == version) text else texts[it] }
        val next = StageCard(
            key, nodeId, number, suit, text, versions, version, live = true, thinking = sourceText.isEmpty(),
            texts = updated,
            rawTexts = if (texts === rawTexts && sourceText === text) updated else
                List(versions) { if (it == version) sourceText else rawTexts[it] },
            reasonings = List(versions) { if (it == version) reasoning else reasonings.getOrNull(it).orEmpty() },
            candidateIds = candidateIds, attachments = attachments, usages = usages, contextStart = contextStart,
            process = process, runNodes = runNodes, processOnly = processOnly,
            senderName = senderName, senderAvatar = senderAvatar, speakers = speakers, web = web,
            rawMarkdown = sourceText, rawReasoning = sourceReasoning,
        )
        StreamingCards(history, next)
    }
}

/** One immutable prefix plus the small, frequently changing end. Never chain previous publications. */
private class WindowCards(
    private val earlier: List<StageCard>,
    val recent: List<StageCard>,
) : AbstractList<StageCard>(), RandomAccess {
    override val size get() = earlier.size + recent.size
    override fun get(index: Int) = if (index < earlier.size) earlier[index] else recent[index - earlier.size]
    override fun equals(other: Any?): Boolean {
        if (other is WindowCards && earlier === other.earlier) return recent == other.recent
        if (other is List<*> && (other.size != size || other.lastOrNull() !== lastOrNull())) return false
        return super.equals(other)
    }
    override fun hashCode() = super.hashCode()
}

/**
 * Oldest first. Only the newest page keeps its full nodes for live changes. Earlier pages are projected
 * off Main on demand and shared between publications. The observed [TAIL] merges by node id.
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
    private var earlier: List<StageCard> = emptyList()
    private var loadedFrom = 0
    private var tailNumber = 0
    private var folded = LongArray(0)
    private val pageLock = Mutex()
    private val refreshLock = Mutex()
    private val _hasOlder = MutableStateFlow(false)
    val hasOlder: StateFlow<Boolean> = _hasOlder
    private val _loadingOlder = MutableStateFlow(false)
    val loadingOlder: StateFlow<Boolean> = _loadingOlder
    // The user's consent applies only while this session is open. Never persist it in a draft or branch.
    internal var searchChoice by mutableStateOf<SearchChoice?>(null)
        private set

    internal fun chooseSearch(value: SearchChoice?): Boolean {
        if (closed || _generating.value || value != null && value.chatId != chatId) return false
        searchChoice = value
        return true
    }

    private var isGroup = false
    private var groupMembers: Set<String>? = null
    private var pureAi = false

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
        val streamId: String? = null,
        val actorId: String? = null,
        val turn: Any = Any(),
    ) {
        val thinking get() = text.isEmpty()
        /** Something was written (an answer, or reasoning): the backend keeps it when the reply stops or is cut off. */
        val wrote get() = text.isNotEmpty() || reasoning.isNotBlank()
        fun with(text: String = this.text, reasoning: String = this.reasoning) =
            Live(text, reasoning, target, after, savedAs, doneAt, streamId, actorId, turn)
    }
    private var live: Live? = null
    private var projector: ContentRegexProjector? = null
    private var projected = CardProjection.EMPTY
    private var previewJob: Job? = null
    private var replyPreview: Pair<Live, DisplayBody>? = null
    private var pendingPreview: Pair<Pending, String>? = null
    /** The node or candidate the session's context starts at. */
    private var contextStart: String? = null
    /** Each candidate's figures with the record they came from, so a reply being written does not decode them all again. */
    private class CachedUsage(
        source: MessageCandidate,
        generation: GenerationMetadata? = Jsonx.decodeOrNull(source.generationMetadataJson),
    ) {
        val value = CardStats.usageOf(source, generation)
        val taskId = generation?.generationTaskId
        val trace = generation?.search
        val metadata = source.generationMetadataJson
        val usage = source.usageJson
        val duration = source.reasoningDurationSec
    }
    private val usageCache = HashMap<String, CachedUsage>()
    private val callsCache = HashMap<String, Pair<String?, List<CardProcess.Call>>>()
    private fun callsOf(c: MessageCandidate): List<CardProcess.Call> {
        if (c.toolCallsJson.isNullOrBlank()) return emptyList()
        callsCache[c.id]?.takeIf { it.first == c.toolCallsJson }?.let { return it.second }
        return CardProcess.callsOf(c.toolCallsJson).also { callsCache[c.id] = c.toolCallsJson to it }
    }
    private fun detailsOf(c: MessageCandidate, cache: Boolean): CachedUsage {
        if (!cache) return CachedUsage(c)
        usageCache[c.id]?.takeIf { it.metadata == c.generationMetadataJson && it.usage == c.usageJson &&
            it.duration == c.reasoningDurationSec }?.let { return it }
        return CachedUsage(c).also { usageCache[c.id] = it }
    }
    internal class Pending(
        val text: String,
        val files: List<AttachmentRef>,
        val after: Long?,
        val onUnsent: (() -> Unit)?,
        private val onUnknown: (suspend () -> Boolean?)?,
        val onDelivered: (() -> Unit)?,
    ) {
        fun wasSavedIn(newestFirst: List<MessageNode>): Boolean {
            for (node in newestFirst) {
                if (after != null && node.orderIndex <= after) break
                val message = node.selected ?: continue
                if ((message.role == ChatRole.user || message.isSystemInput) && message.content == text &&
                    (message.images + message.attachments).map { it.id }.toSet() == files.map { it.id }.toSet()) return true
            }
            return false
        }

        /** Consult the draft token only if the post-failure Room read itself failed. */
        suspend fun delivery(tail: Result<List<MessageNode>>): Boolean? {
            val error = tail.exceptionOrNull() ?: return wasSavedIn(tail.getOrThrow())
            currentCoroutineContext().ensureActive()
            if (onUnknown == null) throw error
            return onUnknown.invoke()
        }
    }
    private var pending: Pending? = null
    private var closed = false

    /** The task returned by our own start call can arrive before or after Room's task notification. */
    private class Start(val request: Pending?) {
        var registering = false
        var stopRequested = false
        var id: String? = null
    }
    private var start: Start? = null
    private var stopSentTo: String? = null

    private fun finishClose() {
        if (closed && pending == null && start?.stopRequested != true) scope.cancel()
    }

    private fun clearPending(delivered: Boolean?) {
        val request = pending ?: return
        pending = null
        when (delivered) {
            true -> request.onDelivered?.invoke()
            false -> request.onUnsent?.invoke()
            null -> Unit // The draft owner keeps it available for a later verification.
        }
        finishClose()
    }

    private var taskId: String? = null
    /** The last generation task seen, to ask why it failed when it ends without saying. */
    private var lastTask: String? = null
    private var errorShown = false
    /** Candidates saved by replies finished in this visit (a group turn's earlier speakers), never a live slot. */
    private val finished = HashSet<String>()

    suspend fun load() {
        readWindow(initial = true)
        if (fake) return
        scope.launch {
            // Newest first; merged at the newest end.
            core.observeMessages(chatId, limit = TAIL).flowOn(Dispatchers.Default).collect { tail ->
                // Don't let a slow refresh overwrite a newer Room emission. Pure prepends do not
                // hold this lock, so streaming continues while the user searches older history.
                refreshLock.withLock { merge(tail.asReversed()) }
            }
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
    suspend fun refresh() { if (!_generating.value) readWindow() }

    /** Replace the rule snapshot and every opened page, preserving the current streaming turn. */
    suspend fun refreshRegex() { if (!closed) readWindow() }

    private class Page(val offset: Int, val rows: List<MessageNode>) {
        fun numberBefore(folded: LongArray): Int {
            val order = rows.firstOrNull()?.orderIndex ?: return 0
            val found = folded.binarySearch(order)
            return offset - if (found < 0) -found - 1 else found
        }
    }
    private class History(val from: Int, val cards: List<StageCard>)
    private class Window(val recent: Page, val folded: LongArray, val prefix: History, val cards: List<StageCard>,
        val projector: ContentRegexProjector?, val projected: CardProjection)

    /** Look behind the boundary so a tool call, its results and the concluding reply stay together. */
    private suspend fun pageBefore(end: Int, limit: Int): Page {
        if (end == 0) return Page(0, emptyList())
        var from = (end - limit - 1).coerceAtLeast(0)
        val pages = ArrayDeque<List<MessageNode>>()
        var rows = core.pageMessages(chatId, end - from, from)
        fun complete(node: MessageNode): Boolean {
            val message = node.selected ?: return false
            return message.role != ChatRole.tool &&
                (message.role != ChatRole.assistant || CardProcess.callsOf(message.toolCallsJson).isEmpty())
        }
        var skip = if (end > limit && rows.firstOrNull()?.let(::complete) == true) 1 else 0
        if (skip == 0 && from > 0) {
            while (from > 0) {
                pages.addFirst(rows)
                val size = minOf(TAIL, from)
                from -= size
                rows = core.pageMessages(chatId, size, from)
                skip = rows.indexOfLast(::complete) + 1
                if (skip > 0) break
            }
        }
        pages.addFirst(rows.drop(skip))
        return Page(from + skip, pages.flatten())
    }

    /** Build only the missing prefix, in bounded batches. No database node from it is retained. */
    private suspend fun history(
        end: Int, until: Int, omitted: LongArray, anchor: String?, rules: ContentRegexProjector?,
        existing: List<StageCard> = emptyList(),
    ): History {
        var cursor = end
        val chunks = ArrayDeque<List<StageCard>>()
        while (cursor > until) {
            val page = pageBefore(cursor, minOf(BATCH, cursor - until))
            chunks.addFirst(project(page.rows, page.numberBefore(omitted), anchor, CardProjection.build(rules, page.rows)))
            cursor = page.offset
        }
        if (chunks.all { it.isEmpty() }) return History(cursor, existing)
        chunks.addLast(existing)
        return History(cursor, chunks.flatten())
    }

    /** First open reads one page. Edits and cleanups refresh only the already opened range. */
    private suspend fun readWindow(initial: Boolean = false) = pageLock.withLock {
        refreshLock.withLock { replaceWindow(if (initial) Int.MAX_VALUE else loadedFrom) }
    }

    private suspend fun replaceWindow(keepFrom: Int) {
        val chat = core.getChat(chatId)
        val anchor = chat.overrides.contextStartMessageId
        groupMembers = if (chat.isGroup) chat.memberIds.toSet() else null
        val window = withContext(Dispatchers.Default) {
            val count = core.messageCount(chatId).toInt()
            val snapshot = pageBefore(count, PAGE)
            // A committed truncate between count and page can remove even the requested offset.
            val page = if (snapshot.offset + snapshot.rows.size == count) snapshot
                else pageBefore(core.messageCount(chatId).toInt(), PAGE)
            val skipped = if (page.offset == 0 || page.rows.isEmpty()) LongArray(0) else
                core.foldedMessageOrdersBefore(chatId, page.rows.first().orderIndex) { CardProcess.callsOf(it).isNotEmpty() }
            val rules = if (fake) null else try {
                core.contentRegexProjector(chatId).takeIf { it.active }
            } catch (e: Exception) {
                // A malformed imported rule set must not prevent opening the chat to repair it.
                if (e !is StError.Validation && e !is StError.Unsupported && e !is IllegalArgumentException) throw e
                _notices.tryEmit("正文正则读取失败，暂时显示原文")
                null
            }
            val text = CardProjection.build(rules, page.rows)
            Window(page, skipped, history(page.offset, keepFrom, skipped, anchor, rules),
                project(page.rows, page.numberBefore(skipped), anchor, text), rules, text)
        }
        isGroup = chat.isGroup
        pureAi = core.effectivePureAiMode(chat)
        contextStart = anchor
        nodes = window.recent.rows
        previewJob?.cancel()
        previewJob = null
        pendingPreview = null
        replyPreview = null
        projector = window.projector
        projected = window.projected
        folded = window.folded
        tailNumber = window.recent.numberBefore(folded)
        earlier = window.prefix.cards
        loadedFrom = window.prefix.from
        _hasOlder.value = loadedFrom > 0
        callsCache.clear()
        usageCache.clear()
        attachHistory(window.cards)
    }

    private fun attachHistory(recent: List<StageCard>) {
        if (live != null || pending != null || fakeSaved.isNotEmpty()) publish()
        else _cards.value = if (earlier.isEmpty()) recent else WindowCards(earlier, recent)
    }

    /** Prepend one page near the oldest visible message, or the rest for whole-chat search. */
    suspend fun loadOlder() = prepend(all = false)
    suspend fun loadHistory() = prepend(all = true)

    private suspend fun prepend(all: Boolean) = pageLock.withLock {
        if (closed || loadedFrom == 0) return@withLock
        _loadingOlder.value = true
        try {
            val until = if (all) 0 else (loadedFrom - PAGE).coerceAtLeast(0)
            val prefix = withContext(Dispatchers.Default) { history(loadedFrom, until, folded, contextStart, projector, earlier) }
            if (closed) return@withLock
            earlier = prefix.cards
            loadedFrom = prefix.from
            _hasOlder.value = loadedFrom > 0
            val current = _cards.value
            attachHistory((current as? WindowCards)?.recent ?: current)
        } finally {
            _loadingOlder.value = false
        }
    }

    /** Only a generation still in progress needs its replayed deltas. A terminal Done is emitted
     * after commit, and that saved reply may now be on an older page or have been deleted. */
    private fun listen() {
        val events = core.observeGeneration(chatId)
        val replay = ArrayDeque((events as? SharedFlow<*>)?.replayCache.orEmpty())
        val completed = (replay.lastOrNull() as? StreamEvent.Done)?.continuation == false
        val latestStream = (replay.lastOrNull { it is StreamEvent.Delta } as? StreamEvent.Delta)?.candidateId
        scope.launch {
            events.collect { ev ->
                // A new registration can reset the cache between the snapshot and subscription.
                val history = replay.removeFirstOrNull() === ev
                if (!history && replay.isNotEmpty()) replay.clear()
                if (history && completed) return@collect
                if (isGroup && ev is StreamEvent.Delta && ev.candidateId != null) {
                    if (ev.candidateId in finished || (history && ev.candidateId != latestStream)) return@collect
                }
                if (!history && ev !is StreamEvent.Delta) android.util.Log.i("Stage", "generation event ${ev::class.simpleName}" + if (ev is StreamEvent.Done) " ok=${ev.ok}" else "")
                var changedSpeaker = false
                when (ev) {
                    is StreamEvent.Delta -> {
                        // Joined mid-reply (the session opened while it was written): it stands for the newest node.
                        val previous = live
                        // There is one terminal Done per task, not per member. Use the actual candidate
                        // even if its first delta beats the Room notification for its empty node.
                        changedSpeaker = isGroup && ev.candidateId != null && ev.candidateId != previous?.streamId
                        val base = if (changedSpeaker) Live("", "", previous?.target, previous?.after,
                            streamId = ev.candidateId, actorId = ev.characterId)
                        else previous ?: Live("", "", null, null)
                        live = when {
                            !ev.reasoning -> base.with(text = base.text + ev.text)
                            base.text.isEmpty() -> base.with(reasoning = base.reasoning + ev.text)
                            else -> base
                        }
                    }
                    // The round written so far is saved with this call: from here it shows as the saved round does.
                    is StreamEvent.ToolCall -> live = live?.let { Live("", "", it.target, it.after, actorId = it.actorId) }
                    is StreamEvent.Done -> {
                        ev.assistantMessageId?.let { finished += it }
                        live = when {
                            // The next speaker of a group turn: a new card after the one just saved.
                            ev.continuation -> live?.let { Live("", "", null, nodes.lastOrNull()?.id) }
                            live == null -> null
                            // Stopped or cut off part way: what was written is saved, and shows where it was written.
                            ev.ok || live!!.wrote -> live!!.let {
                                if (it.streamId != null && it.streamId != ev.assistantMessageId) null
                                else Live(it.text, it.reasoning, it.target, it.after, ev.assistantMessageId,
                                    SystemClock.elapsedRealtime(), it.streamId, it.actorId, it.turn)
                            }
                            else -> null
                        }
                        // Failed without an error event (stopped, interrupted): say why if the task knows.
                        if (!ev.ok && !ev.continuation && !history && !errorShown) lastTask?.let { id ->
                            launch { runCatching { core.getTask(id) }.getOrNull()?.errorMessage?.let { _notices.tryEmit(it) } }
                        }
                        if (!ev.continuation && !history) {
                            start = null
                            if (!ev.ok) pending?.let { checkUnsent(it) }
                            finishClose()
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
                if (ev is StreamEvent.Delta && !changedSpeaker) publishDelta() else publish()
            }
        }
    }

    private suspend fun merge(tail: List<MessageNode>) {
        if (tail.isEmpty()) return
        val at = nodes.indexOfFirst { it.id == tail.first().id }
        if (at >= 0 && nodes.subList(at, nodes.size) == tail) return
        val next = when {
            at >= 0 -> nodes.subList(0, at) + tail
            // More new nodes than the tail holds, or the session was rewritten: read it all again.
            nodes.size > tail.size || tailNumber > 0 -> { reloadWindow(); return }
            else -> tail
        }
        if (projector != null) {
            val previous = projected
            val rules = projector
            projected = withContext(Dispatchers.Default) { CardProjection.build(rules, next, previous) }
        }
        nodes = next
        publish()
        if (nodes.size > PAGE * 2 && live == null && !pageLock.isLocked) reloadWindow()
    }

    private fun reloadWindow() {
        scope.launch {
            try { readWindow() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { _notices.tryEmit(e.readable()) }
        }
    }

    private fun refreshGenerating() {
        _generating.value = start != null || pending != null || taskId != null ||
            live?.let { it.savedAs == null } == true || (fake && live != null)
    }

    /** A worker may fail before saving the user node, or before Room notifies us of a successful save. */
    private fun checkUnsent(request: Pending) {
        scope.launch {
            val tail = runCatching { core.observeMessages(chatId, limit = TAIL).flowOn(Dispatchers.Default).first() }
            if (pending !== request) return@launch
            val delivered = try { request.delivery(tail) }
            catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (pending === request) _notices.tryEmit(e.readable())
                null
            }
            // The normal observer can confirm delivery while the token lookup is suspended.
            if (pending !== request) return@launch
            clearPending(delivered)
            refreshGenerating()
            publish()
        }
    }

    /** Only structural changes (including tool rounds and saved nodes) need the full projection. */
    private fun publishDelta() {
        val current = _cards.value as? StreamingCards ?: return publish()
        val writing = live?.takeIf { it.savedAs == null } ?: return publish()
        if (projector == null) _cards.value = current.withDelta(writing.text, writing.reasoning)
        else schedulePreview()
    }

    /** One worker per session. A regex may span several deltas, so process a complete raw
     * snapshot, then pick up the latest one. Do not queue work for every individual token. */
    private fun schedulePreview() {
        val rules = projector ?: return
        if (live == null) replyPreview = null
        if (pending == null) pendingPreview = null
        if (previewJob?.isActive == true || closed) return
        if (live?.wrote != true && pending == null) return
        previewJob = scope.launch(Dispatchers.Main) {
            while (rules === projector && !closed) {
                val draft = pending?.takeUnless { pendingPreview?.first === it }
                val writing = live?.takeIf { it.wrote && replyPreview?.first !== it }
                if (draft == null && writing == null) break
                val draftRole = if (pureAi) ChatRole.system else ChatRole.user
                val (question, response) = withContext(Dispatchers.Default) {
                    draft?.let { rules.body(MessageCandidate("pending", draftRole, it.text, createdAt = "")).text } to
                        writing?.let { rules.body(MessageCandidate(it.streamId ?: "live", ChatRole.assistant,
                            it.text, it.reasoning, characterId = it.actorId, createdAt = "")) }
                }
                if (rules !== projector || closed) break
                var refresh = false
                if (draft != null && pending === draft && question != null) {
                    pendingPreview = draft to question
                    refresh = true
                }
                if (writing != null && writing.turn === live?.turn && response != null) {
                    replyPreview = writing to response
                    val current = _cards.value as? StreamingCards
                    if (current != null && !refresh) {
                        _cards.value = current.withDelta(response.text, response.reasoning, writing.text, writing.reasoning)
                    } else refresh = true
                }
                if (refresh) publish()
                // Never block the generation event collector or replay a previous speaker.
                delay(64)
            }
        }
    }

    /** A paused group has no terminal Done yet, but its previous speaker has committed. Check only
     * when the observed nodes or the speaker changes, never on the hot path for each delta. */
    private fun groupReplyCommitted(id: String): Boolean {
        val selected = nodes.lastOrNull { it.selected?.id == id }?.selected ?: return false
        return when (Jsonx.decodeOrNull<GenerationMetadata>(selected.generationMetadataJson)?.status) {
            "succeeded", "failed", "stopped", "interrupted" -> true
            else -> false
        }
    }

    private fun publish() {
        val lv = live
        if (lv?.streamId != null && lv.target == null && lv.savedAs == null && groupReplyCommitted(lv.streamId)) {
            finished += lv.streamId
            live = null
            refreshGenerating()
        }
        // The live reply is saved: drop it once its candidate has its text (or after a while, whatever happened).
        // A new version must have landed in the node it is a version of, not just in the node it was written in.
        if (lv?.savedAs != null) {
            val saved = nodes.hasSavedReply(lv.savedAs, lv.target)
            if (saved || SystemClock.elapsedRealtime() - lv.doneAt > 3000) live = null
        }
        if (pending?.wasSavedIn(nodes.asReversed()) == true) {
            clearPending(delivered = true)
            refreshGenerating()
        }
        val l = live
        schedulePreview()
        val preview = if (projector == null || l == null) null else
            replyPreview?.takeIf { it.first.turn === l.turn }?.second ?: DisplayBody()
        val question = if (projector == null) null else pendingPreview?.takeIf { it.first === pending }?.second.orEmpty()
        if (l?.target != null && nodes.none { it.id == l.target }) {
            // From an older page, show the new version immediately while truncation moves it to the tail.
            val at = earlier.indexOfLast { it.nodeId == l.target }
            if (at >= 0) {
                val saved = earlier[at]
                val version = saved.versions
                val answer = preview?.text ?: l.text
                val versions = saved.texts + answer
                val reply = StageCard(saved.key, saved.nodeId, saved.number, saved.suit, answer,
                    version + 1, version, live = true, thinking = l.thinking,
                    texts = versions, reasonings = saved.reasonings + (preview?.reasoning ?: l.reasoning),
                    rawTexts = if (saved.rawTexts === saved.texts && l.text === answer) versions else saved.rawTexts + l.text,
                    rawMarkdown = l.text, rawReasoning = l.reasoning,
                    usages = saved.usages, candidateIds = saved.candidateIds, contextStart = saved.contextStart,
                    process = saved.process, runNodes = saved.runNodes,
                    speakers = saved.speakers + writingSpeaker(l, saved.characterId))
                _cards.value = StreamingCards(earlier.subList(0, at), reply)
                return
            }
        }
        val slot = l?.takeIf { it.target == null }?.let { slotOf(it) }
        val out = project(nodes, tailNumber, contextStart, projected, l, slot, pending, fakeSaved, cache = true,
            preview = preview, question = question)
        val writing = if (out.lastOrNull()?.live == true) out.removeAt(out.lastIndex) else null
        val saved = if (earlier.isEmpty()) out else WindowCards(earlier, out)
        _cards.value = if (writing == null) saved else StreamingCards(saved, writing)
    }

    private fun speakersOf(versions: List<MessageCandidate>): List<CardSpeaker> {
        val members = groupMembers ?: return emptyList()
        return versions.map { candidate ->
            val suit = suitOf(candidate.role) ?: Suit.SYSTEM
            val id = candidate.characterId
            CardSpeaker(suit, id, candidate.senderName, candidate.senderAvatar,
                former = suit == Suit.CHARACTER && id != null && id !in members)
        }
    }

    private fun writingSpeaker(live: Live, fallback: String? = null): List<CardSpeaker> {
        val members = groupMembers ?: return emptyList()
        val id = live.actorId ?: fallback
        return listOf(CardSpeaker(Suit.CHARACTER, id, null, null, former = id != null && id !in members))
    }

    /** Detached history pages never touch the live session's mutable caches or in-flight reply. */
    private fun project(
        nodes: List<MessageNode>, numberBefore: Int, contextStart: String?, display: CardProjection,
        l: Live? = null, slot: String? = null, pending: Pending? = null,
        fakeSaved: List<FakeMessage> = emptyList(), cache: Boolean = false,
        preview: DisplayBody? = null, question: String? = null,
    ): ArrayList<StageCard> {
        val writing = preview?.text ?: l?.text.orEmpty()
        val writingTexts = if (l == null) emptyList() else listOf(writing)
        val writingSource = if (l == null || l.text === writing) writingTexts else listOf(l.text)
        val thinking = preview?.reasoning ?: l?.reasoning.orEmpty()
        val out = ArrayList<StageCard>(nodes.size + 2)
        var number = numberBefore
        // A new version is written into a node of its own at the end, moved into the node it is a version of only
        // once it is done: until then everything after that node is the reply being written, not a new card.
        val targetAt = l?.target?.let { t -> nodes.indexOfFirst { it.id == t } } ?: -1
        // The rounds of a reply that used tools go on the card of the reply they lead to.
        val run = ArrayList<ProcessBlock>()
        val runNodes = ArrayList<String>()
        val runFiles = ArrayList<AttachmentRef>()
        val steps = ArrayList<SearchStep>()
        var lastRound: MessageNode? = null
        fun clearRun() { run.clear(); runNodes.clear(); runFiles.clear(); steps.clear(); lastRound = null }
        // Rounds that lead to no reply (stopped, or a call that failed) make a card of their own.
        fun closeRun() {
            val last = lastRound ?: return
            out += StageCard(last.id, last.id, ++number, Suit.CHARACTER, "", 1, 0, live = false, thinking = false, process = run.toList(),
                runNodes = runNodes.filter { it != last.id }, processOnly = true, attachments = runFiles.toList(),
                contextStart = contextStart != null && contextStart in runNodes,
                web = steps.toList(), speakers = speakersOf(listOfNotNull(last.selected)))
            clearRun()
        }
        for ((at, node) in nodes.withIndex()) {
            if (targetAt >= 0 && at > targetAt) break
            val m = node.selected ?: continue
            if (m.role == ChatRole.tool) {
                if (lastRound != null) { runNodes += node.id; runFiles += m.images + m.attachments }
                continue
            }
            val calls = when {
                m.role != ChatRole.assistant -> emptyList()
                cache -> callsOf(m)
                else -> CardProcess.callsOf(m.toolCallsJson)
            }
            if (calls.isNotEmpty() && node.id != l?.target) {
                display.reasoning(m).takeIf { it.isNotBlank() }?.let { run += ProcessBlock.Thought(it) }
                display.text(m).takeIf { it.isNotBlank() }?.let { run += ProcessBlock.Said(it) }
                // IDs belong to one assistant turn. A later reply or another candidate can reuse them.
                val answers = HashMap<String, MessageCandidate>()
                val duplicates = HashSet<String>()
                val ids = HashSet<String>()
                for (call in calls) if (!ids.add(call.id)) duplicates.add(call.id)
                for (i in at + 1 until nodes.size) {
                    val answer = nodes[i].selected?.takeIf { it.role == ChatRole.tool } ?: break
                    val id = answer.toolCallId ?: continue
                    if (answers.put(id, answer) != null) duplicates.add(id)
                }
                val round = detailsOf(m, cache)
                round.trace?.let { steps += SearchStep(round.taskId, m.characterId, trace = it) }
                calls.forEach { call ->
                    val ambiguous = call.id.isBlank() || call.id in duplicates
                    val answer = if (ambiguous) null else answers[call.id]
                    if (answer != null) SearchStep.fromTool(round.taskId, m.characterId, call.name, answer)?.let { steps += it }
                    run += ProcessBlock.ToolUse(call.name, call.arguments, answer?.content,
                        m.id, call.id, answer?.toolRecordJson, ambiguous)
                }
                runNodes += node.id
                runFiles += m.images + m.attachments
                lastRound = node
                continue
            }
            if (m.role != ChatRole.assistant) closeRun()
            val suit = suitOf(m.role) ?: continue
            val texts = node.candidates.map(display::text)
            val originals = if (display === CardProjection.EMPTY || texts.indices.all { texts[it] === node.candidates[it].content })
                texts else node.candidates.map { it.content }
            val reasonings = node.candidates.map(display::reasoning)
            var selected: CachedUsage? = null
            val usages = node.candidates.map { candidate ->
                val details = detailsOf(candidate, cache)
                if (candidate === m) selected = details
                details.value
            }
            val starts = contextStart != null && (contextStart == node.id || contextStart in runNodes || node.candidates.any { it.id == contextStart })
            if (l != null && l.target == node.id) {
                val versions = texts + writing
                out += StageCard(node.id, node.id, ++number, suit, writing, node.candidates.size + 1, node.candidates.size,
                    live = true, thinking = l.thinking, texts = versions, reasonings = reasonings + thinking,
                    rawTexts = if (originals === texts && l.text === writing) versions else originals + l.text,
                    rawMarkdown = l.text, rawReasoning = l.reasoning,
                    usages = usages, contextStart = starts, candidateIds = node.candidates.map { it.id },
                    process = run.toList(), runNodes = runNodes.toList(),
                    speakers = speakersOf(node.candidates) + writingSpeaker(l, m.characterId))
                clearRun()
                continue
            }
            // The new reply's node, saved empty when it starts and filled in as it ends: the live card holds its place.
            if (l != null && node.id == slot) {
                out += StageCard(node.id, node.id, ++number, suit, writing, 1, 0, live = true, thinking = l.thinking,
                    texts = writingTexts, rawTexts = writingSource, reasonings = listOf(thinking),
                    rawMarkdown = l.text, rawReasoning = l.reasoning, process = run.toList(), runNodes = runNodes.toList(),
                    senderName = m.senderName, senderAvatar = m.senderAvatar, speakers = speakersOf(listOf(m)))
                clearRun()
                continue
            }
            // Empty (a reply that failed before a word): no card. A reply stopped while thinking keeps its reasoning.
            if (run.isEmpty() && !m.hasPayload()) continue
            out += StageCard(node.id, node.id, ++number, suit, texts[node.selectedIndex], node.candidates.size, node.selectedIndex,
                rawMarkdown = m.content, rawReasoning = m.reasoningContent.orEmpty(), rawTexts = originals,
                live = false, thinking = false, texts = texts, reasonings = reasonings, usages = usages, contextStart = starts,
                candidateIds = node.candidates.map { it.id }, attachments = runFiles + m.images + m.attachments,
                senderName = m.senderName, senderAvatar = m.senderAvatar, process = run.toList(), runNodes = runNodes.toList(),
                web = SearchStep.forReply(steps, selected?.taskId, m.characterId, selected?.trace, node.candidates.size),
                speakers = speakersOf(node.candidates))
            clearRun()
        }
        // The reply being written carries on from its saved rounds; anything else ends them here.
        val liveAtEnd = l != null && l.target == null && slot == null && pending == null
        if (!liveAtEnd) closeRun()
        fakeSaved.forEachIndexed { i, (suit, text, files) ->
            out += StageCard("fake-$i", null, ++number, suit, text, 1, 0, live = false, thinking = false,
                attachments = files, reasonings = listOf(if (suit == Suit.CHARACTER) FAKE_REASONING.repeat(6) else ""))
        }
        pending?.let {
            val shown = question ?: it.text
            val versions = listOf(shown)
            out += StageCard("pending", null, ++number, if (pureAi) Suit.SYSTEM else Suit.USER, shown,
                1, 0, live = false, thinking = false, attachments = it.files, rawMarkdown = it.text,
                texts = versions, rawTexts = if (it.text === shown) versions else listOf(it.text))
        }
        if (l != null && l.target == null && slot == null) {
            out += StageCard("live", null, ++number, Suit.CHARACTER, writing, 1, 0, live = true, thinking = l.thinking,
                texts = writingTexts, rawTexts = writingSource, reasonings = listOf(thinking),
                rawMarkdown = l.text, rawReasoning = l.reasoning, process = run.toList(), runNodes = runNodes.toList(),
                speakers = writingSpeaker(l, lastRound?.selected?.characterId))
        }
        return out
    }

    /**
     * The node a new reply [l] stands for: the newest node, if it is an assistant's that came after [Live.after]
     * and is not a reply already finished. Without [Live.after] (joined mid-reply) only an empty one will do.
     */
    private fun slotOf(l: Live): String? {
        if (l.streamId != null) {
            val bound = nodes.lastOrNull { it.selected?.id == l.streamId } ?: return null
            return bound.id.takeIf { callsOf(bound.selected!!).isEmpty() }
        }
        val node = nodes.lastOrNull() ?: return null
        val m = node.selected ?: return null
        if (m.role != ChatRole.assistant || callsOf(m).isNotEmpty() || node.id == l.after || node.candidates.any { it.id in finished }) return null
        if (l.after == null || nodes.none { it.id == l.after }) return node.id.takeIf { m.content.isBlank() }
        return node.id
    }

    /**
     * False rejects the send immediately. After acceptance, [onUnsent] runs on Main only if sending
     * fails before the user message was saved. A failed model response can be retried in place.
     */
    fun send(text: String, files: List<AttachmentRef> = emptyList(), onUnsent: (() -> Unit)? = null): Boolean =
        sendDraft(text, files, null, null, onUnsent)

    fun sendDraft(
        text: String, files: List<AttachmentRef>, draftToken: String?,
        prepareDraft: (suspend () -> Unit)?, onUnsent: (() -> Unit)?,
    ): Boolean = sendDraft(text, files, draftToken, prepareDraft, onUnsent, null, null)

    /** Keep the five-argument overload so its trailing lambda continues to mean unsent. */
    fun sendDraft(
        text: String, files: List<AttachmentRef>, draftToken: String?,
        prepareDraft: (suspend () -> Unit)?, onUnsent: (() -> Unit)?,
        onUnknown: (suspend () -> Boolean?)? = null, onDelivered: (() -> Unit)? = null,
    ): Boolean {
        val body = text.trim()
        if (closed || (body.isEmpty() && files.isEmpty()) || _generating.value) return false
        val request = Pending(body, files.toList(), nodes.lastOrNull()?.orderIndex, onUnsent, onUnknown, onDelivered)
        if (fake) fakeSaved += FakeMessage(Suit.USER, body, request.files) else pending = request
        live = Live("", "", null, nodes.lastOrNull()?.id)
        refreshGenerating()
        publish()
        if (fake) { fakeReply(); return true }
        begin(request, prepare = prepareDraft) { search ->
            val ids = request.files.map { it.id }
            if (isGroup) core.startGroupGeneration(chatId, body, webSearch = search, attachmentIds = ids, draftToken = draftToken)
            else core.startGeneration(chatId, body, webSearch = search, attachmentIds = ids, draftToken = draftToken)
        }
        return true
    }

    private fun begin(request: Pending? = null, prepare: (suspend () -> Unit)? = null, register: suspend (WebSearchOptions) -> TaskSnapshot) {
        val search = searchChoice?.confirmed ?: WebSearchOptions()
        val attempt = Start(request)
        start = attempt
        // Dispatch even synchronous validation failures after the caller has cleared its editor.
        scope.launch(Dispatchers.Main) {
            if (start !== attempt) return@launch // withdrawn while queued
            attempt.registering = true
            val task = try {
                prepare?.invoke()
                if (attempt.stopRequested) return@launch withdraw(attempt)
                register(search)
            } catch (e: Exception) {
                // A nested preparation timeout is a rejected send. Propagate actual session cancellation.
                currentCoroutineContext().ensureActive()
                withdraw(attempt, e)
                return@launch
            }
            if (start !== attempt) return@launch // already received Done
            attempt.id = task.id
            lastTask = task.id
            if (attempt.stopRequested) stopRegistered(task.id)
        }
    }

    /** Only before registration. Once registered, Done and the saved user node decide draft recovery. */
    private fun withdraw(attempt: Start, failure: Throwable? = null) {
        if (start !== attempt) return
        start = null
        live = null
        val unsent = attempt.request?.takeIf { it === pending }
        if (unsent != null) clearPending(delivered = false)
        refreshGenerating()
        publish()
        failure?.let { _notices.tryEmit(it.readable()) }
        finishClose()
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
        begin { search ->
            if (isGroup) core.startGroupGeneration(chatId, null, webSearch = search)
            else core.startGeneration(chatId, null, webSearch = search)
        }
        return true
    }

    /** A speaker request must never submit, persist, clear or otherwise borrow the composer's draft. */
    fun startGroupTurn(options: GroupGenerationOptions, interject: Boolean): Boolean {
        if (!isGroup || closed || fake || _generating.value || options.memberIds.isEmpty()) return false
        if (interject && (options.memberIds.size != 1 || options.rounds != 1)) return false
        val order = options.memberIds.toList()
        live = Live("", "", null, nodes.lastOrNull()?.id)
        refreshGenerating()
        publish()
        begin { search ->
            if (interject) core.startGeneration(chatId, null, interjectCharacterId = order.single(), webSearch = search)
            else core.startGroupGeneration(chatId, null, options = options.copy(memberIds = order), webSearch = search)
        }
        return true
    }

    fun stop() {
        if (fake) { fakeJob?.cancel(); live?.let { if (it.text.isNotEmpty()) fakeSaved += FakeMessage(Suit.CHARACTER, it.text) }; live = null; refreshGenerating(); publish(); return }
        val attempt = start
        if (attempt != null) {
            if (!attempt.registering) return withdraw(attempt)
            // Registration is non-cancellable in Core. Never transfer this stop to the next observed task.
            attempt.stopRequested = true
            attempt.id?.let(::stopRegistered)
        } else taskId?.let(::stopRegistered)
    }

    private fun stopRegistered(id: String) {
        if (stopSentTo == id) return
        stopSentTo = id
        scope.launch {
            runCatching { withContext(NonCancellable) { core.stopTask(id) } }.onFailure { e ->
                if (stopSentTo == id) stopSentTo = null
                start?.takeIf { it.id == id }?.stopRequested = false
                _notices.tryEmit(e.readable())
                finishClose()
            }
        }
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
            to in 0 until card.versions -> {
                scope.launch {
                    runCatching { core.selectCandidate(nodeId, to) }
                        .onSuccess { selected ->
                            // A search may land well before the observed tail. Apply the saved
                            // selection there without re-reading the entire session from Room.
                            refreshLock.withLock {
                                val at = nodes.indexOfLast { it.id == nodeId }
                                if (at < 0) {
                                    reloadWindow()
                                } else if (at < nodes.size - TAIL) {
                                    val next = nodes.toMutableList().apply { set(at, selected) }
                                    if (projector != null) projected = withContext(Dispatchers.Default) {
                                        CardProjection.build(projector, next, projected)
                                    }
                                    nodes = next
                                    publish()
                                }
                            }
                        }
                        .onFailure { e -> _notices.tryEmit(e.readable()) }
                }
                true
            }
            to == card.versions && newest && card.suit == Suit.CHARACTER -> {
                live = Live("", "", nodeId, null)
                refreshGenerating()
                publish()
                if (fake) { fakeReply(); return true }
                begin { search -> core.startRegeneration(chatId, nodeId, webSearch = search) }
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
        readWindow()
    }

    /** Replaces the text of user card [index], deletes the cards after it and asks for a reply (feature S16). */
    suspend fun editAndSend(index: Int, text: String) {
        val card = saved(index) ?: throw IllegalStateException(BUSY)
        core.validateWebSearch(chatId, searchChoice?.confirmed ?: WebSearchOptions())
        core.editSelectedAndTruncate(card.nodeId!!, text)
        readWindow()
        val edited = _cards.value.indexOfLast { it.nodeId == card.nodeId }
        if (!regenerateFrom(edited)) throw IllegalStateException(BUSY)
    }

    /** Makes the session's context start at card [index] (feature S23), or at the beginning. */
    suspend fun setContextStart(index: Int?) {
        val node = index?.let { i -> (saved(i) ?: throw IllegalStateException(BUSY)).let { it.runNodes.firstOrNull() ?: it.nodeId } }
        core.setContextBoundary(chatId, node)
        readWindow()
    }

    /** Deletes card [index]'s message, every version of it; the cards after it stay. */
    suspend fun delete(index: Int) {
        val card = saved(index) ?: throw IllegalStateException(BUSY)
        card.runNodes.forEach { core.deleteMessageNode(it) }
        core.deleteMessageNode(card.nodeId!!)
        readWindow()
    }

    /** Deletes the version card [index] shows; the card then shows one of the others. Only for a card with more than one. */
    suspend fun deleteVersion(index: Int) {
        val card = saved(index) ?: throw IllegalStateException(BUSY)
        require(card.versions > 1) { "只有这一个版本" }
        core.deleteCandidate(card.nodeId!!, card.candidateIds[card.version])
        readWindow()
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
        begin(prepare = {
            if (isGroup && reply) {
                val selected = core.getMessageNode(nodeId).selected
                if (selected == null || selected.id != card.candidateIds.getOrNull(card.version) ||
                    selected.characterId !in core.getChat(chatId).memberIds)
                    throw StError.Conflict("发言成员或消息版本已变化，保留原有记录")
            }
            core.validateWebSearch(chatId, searchChoice?.confirmed ?: WebSearchOptions())
            core.truncateMessagesAfter(nodeId)
            readWindow()
        }) { search ->
            if (reply) core.startRegeneration(chatId, nodeId, webSearch = search)
            else core.startGeneration(chatId, null, webSearch = search)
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
                publishDelta()
                delay(60)
            }
            for (piece in FAKE_REPLY.chunked(3)) {
                val l = live ?: return@launch
                live = l.with(text = l.text + piece)
                publishDelta()
                delay(45)
            }
            // Nothing is saved: the reply stays as a card of this visit only.
            if (live?.target == null) fakeSaved += FakeMessage(Suit.CHARACTER, FAKE_REPLY)
            live = null
            refreshGenerating()
            publish()
        }
    }

    /** Fake mode: what was sent and replied, in order, kept only here. */
    private data class FakeMessage(val suit: Suit, val text: String, val files: List<AttachmentRef> = emptyList())
    private val fakeSaved = mutableListOf<FakeMessage>()

    /** A chat switch must not cancel an accepted send between clearing its editor and saving the user node. */
    fun close() {
        closed = true
        finishClose()
    }

    /** Use before disposing the database. Normal navigation can just request [close]. */
    internal suspend fun closeAndJoin() {
        withContext(Dispatchers.Main.immediate) { close() }
        scope.coroutineContext.job.join()
    }

    private fun suitOf(role: ChatRole) = when (role) {
        ChatRole.user -> Suit.USER
        ChatRole.assistant -> Suit.CHARACTER
        ChatRole.system -> Suit.SYSTEM
        else -> null
    }

    private fun Throwable.readable(): String = (this as? StError)?.message ?: message ?: javaClass.simpleName

    companion object {
        internal const val PAGE = 80
        private const val BATCH = 500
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
