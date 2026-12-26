package com.simpletavern.app.stage.pages

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import com.simpletavern.app.stage.session.CardProcess
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.ChatRole
import com.simpletavern.core.model.MessageCandidate
import com.simpletavern.core.model.StError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One lookup, kept in memory only while moving between its results and a conversation. */
class GlobalSearchState {
    var query by mutableStateOf("")
        private set
    internal var results by mutableStateOf(Results(""))
        private set

    internal class Results(val term: String) {
        val list by lazy(LazyThreadSafetyMode.NONE) { LazyListState() }
        val rows = mutableStateListOf<GlobalHit>()
        val ids = hashSetOf<String>()
        var offset = 0
        var loaded by mutableStateOf(false)
        var more by mutableStateOf(false)
        var loading by mutableStateOf(false)
        var error by mutableStateOf<String?>(null)
        var notice by mutableStateOf<String?>(null)
        var selected by mutableStateOf<String?>(null)
        var checking by mutableStateOf(false)
    }

    internal fun edit(value: String) {
        query = value
        val term = value.trim()
        if (term != results.term) results = Results(term)
    }

    /** Offset counts source rows, including duplicates caused by edits between two pages. */
    internal suspend fun load(page: Results, source: GlobalSearchSource) {
        if (results !== page || page.term.isEmpty() || page.loading || (page.loaded && !page.more)) return
        page.loading = true
        page.error = null
        try {
            val found = source.fetch(page.term, page.offset, PAGE_SIZE + 1)
            if (results !== page) return
            val rows = found.take(PAGE_SIZE)
            page.rows.addAll(rows.filter { page.ids.add(it.candidateId) })
            page.offset += rows.size
            page.more = found.size > PAGE_SIZE
            page.loaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            page.error = DataWords.readable(e)
        } finally {
            page.loading = false
        }
    }

    /** Revalidate a single candidate on entry and return. Never select a row from a previous query. */
    internal suspend fun resolve(page: Results, hit: GlobalHit, source: GlobalSearchSource): GlobalHit? {
        if (results !== page || page.checking || !hit.canOpen || hit !in page.rows) return null
        page.checking = true
        page.notice = null
        try {
            val current = source.resolve(hit, page.term)
            if (results !== page) return null
            val index = page.rows.indexOf(hit)
            if (index < 0) return null
            if (current == null || current.chatId != hit.chatId || current.nodeId != hit.nodeId ||
                current.candidateId != hit.candidateId) {
                page.rows.removeAt(index)
                page.ids.remove(hit.candidateId)
                // A deletion can move a not-yet-loaded row across the offset boundary.
                page.offset = (page.offset - 1).coerceAtLeast(0)
                if (page.selected == hit.candidateId) page.selected = null
                page.notice = "这条消息已更改或删除"
                return null
            }
            page.rows[index] = current
            if (!current.canOpen) {
                if (page.selected == hit.candidateId) page.selected = null
                page.notice = "这条消息目前只能预览"
                return null
            }
            page.selected = current.candidateId
            return current
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            page.notice = "无法打开消息，请重试"
            return null
        } finally {
            page.checking = false
        }
    }

    private companion object { const val PAGE_SIZE = 50 }
}

internal class GlobalHit(
    val chatId: String, val nodeId: String, val candidateId: String,
    val title: String, val snippet: String, val canOpen: Boolean,
)

internal interface GlobalSearchSource {
    suspend fun fetch(term: String, offset: Int, limit: Int): List<GlobalHit>
    suspend fun resolve(hit: GlobalHit, term: String): GlobalHit?
}

internal class CoreGlobalSearch(private val core: SimpleTavernCore) : GlobalSearchSource {
    private class Label(val name: String, val canOpen: Boolean, val groupNames: Map<String, String>? = null)
    private var labels: Map<String, Label>? = null

    private fun row(chatId: String, nodeId: String, message: MessageCandidate, label: Label?, term: String): GlobalHit {
        val canOpen = label?.canOpen == true && message.role != ChatRole.tool && message.role != ChatRole.reasoning &&
            (message.role != ChatRole.assistant || CardProcess.callsOf(message.toolCallsJson).isEmpty())
        val speaker = label?.groupNames?.let { names ->
            message.senderName?.takeIf { it.isNotBlank() } ?: when (message.role) {
                ChatRole.assistant -> names[message.characterId] ?: "原群成员"
                ChatRole.user -> "用户"
                ChatRole.system -> "系统"
                else -> null
            }
        }
        val title = listOfNotNull(if (canOpen) null else "仅预览", speaker, label?.name, message.createdAt.take(10))
            .filter { it.isNotBlank() }.joinToString(" · ")
        return GlobalHit(chatId, nodeId, message.id, title, SessionSearch.snippet(message.content, term, 22), canOpen)
    }

    override suspend fun fetch(term: String, offset: Int, limit: Int): List<GlobalHit> = withContext(Dispatchers.IO) {
        val chats = labels ?: run {
            val names = core.listCharacters().associate { it.id to it.name }
            core.listChats().associate { chat ->
                val who = if (chat.isGroup) "群聊" else names[chat.characterId]
                val title = listOfNotNull(who, chat.title).filter { it.isNotBlank() }.joinToString(" · ")
                chat.id to Label(title, who != null, names.takeIf { chat.isGroup })
            }
        }.also { labels = it }
        core.searchAllMessages(term, limit, offset).map { hit ->
            row(hit.chatId, hit.nodeId, hit.candidate, chats[hit.chatId], term)
        }
    }

    override suspend fun resolve(hit: GlobalHit, term: String): GlobalHit? = withContext(Dispatchers.IO) {
        try {
            val node = core.getMessageNodeForCandidate(hit.candidateId)
            if (node.chatId != hit.chatId || node.id != hit.nodeId) return@withContext null
            val message = node.candidates.firstOrNull { it.id == hit.candidateId } ?: return@withContext null
            if (!message.content.contains(term, ignoreCase = true)) return@withContext null
            val chat = core.getChat(hit.chatId)
            val who = if (chat.isGroup) "群聊" else core.getCharacter(chat.characterId).name
            val title = listOf(who, chat.title).filter { it.isNotBlank() }.joinToString(" · ")
            val shown = node.selected
            val visible = shown != null && shown.role != ChatRole.tool && shown.role != ChatRole.reasoning &&
                (shown.role != ChatRole.assistant || CardProcess.callsOf(shown.toolCallsJson).isEmpty()) &&
                (shown.content.isNotBlank() || !shown.reasoningContent.isNullOrBlank() ||
                    shown.images.isNotEmpty() || shown.attachments.isNotEmpty())
            val groupNames = if (chat.isGroup) {
                val id = message.characterId?.takeIf { message.senderName.isNullOrBlank() }
                if (id == null) emptyMap() else try {
                    mapOf(id to core.getCharacter(id).name)
                } catch (_: StError.NotFound) { emptyMap() }
            } else null
            row(hit.chatId, hit.nodeId, message, Label(title, visible, groupNames), term)
        } catch (_: StError.NotFound) {
            null
        }
    }
}
