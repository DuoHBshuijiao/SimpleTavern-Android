package com.simpletavern.core.api

import com.simpletavern.core.data.BookListing
import com.simpletavern.core.data.ChatRepository
import com.simpletavern.core.data.ContentRepository
import com.simpletavern.core.data.WorldBookOrder
import com.simpletavern.core.model.*
import java.time.Instant

/** Only fields edited by the session's world-book page, including legacy book-side removals. */
data class SessionBookDraft(
    val mode: String,
    val attachments: List<WorldBookAttachment>,
    val exclusions: List<String>,
    val removedLinks: Set<String> = emptySet(),
) {
    fun applyTo(value: ChatOverrides) = value.copy(worldBookSelectionMode = mode,
        worldBookAttachments = attachments, worldBookGlobalExclusions = exclusions)

    fun without(ids: Set<String>) = copy(attachments = attachments.filterNot { it.worldBookId in ids },
        exclusions = exclusions.filterNot { it in ids }, removedLinks = removedLinks - ids)
}

data class BookOwner(val id: String, val name: String, val attached: List<String>)

class SessionBookSnapshot(
    val chat: ChatSession, val owners: List<BookOwner>, val books: List<BookListing>,
) {
    val initial = SessionBookDraft(chat.overrides.worldBookSelectionMode, chat.overrides.worldBookAttachments,
        chat.overrides.worldBookGlobalExclusions)
    val index = books.associateBy { it.id }

    fun effective(ownerId: String?, draft: SessionBookDraft): List<BookListing> {
        val available = if (draft.removedLinks.isEmpty()) books else books.map { book ->
            if (book.id in draft.removedLinks) book.copy(sessionChatIds = book.sessionChatIds.filterNot { it == chat.id })
            else book
        }
        return WorldBookOrder.selected(chat.copy(overrides = draft.applyTo(chat.overrides)),
            owners.find { it.id == ownerId }?.attached.orEmpty(), available)
    }

    /** Renaming books or editing their entries does not invalidate a binding edit. */
    fun sameBindings(other: SessionBookSnapshot, removed: Set<String> = emptySet()): Boolean =
        chat.id == other.chat.id && chat.characterId == other.chat.characterId && chat.sourceNamespace == other.chat.sourceNamespace &&
            chat.isGroup == other.chat.isGroup && chat.memberIds == other.chat.memberIds &&
            initial.without(removed) == other.initial &&
            owners.map { it.id to it.attached.filterNot(removed::contains) } == other.owners.map { it.id to it.attached }
}

internal class SessionBookService(private val content: ContentRepository, private val chats: ChatRepository) {
    suspend fun read(chatId: String): SessionBookSnapshot = chats.transaction {
        val chat = chats.getSession(chatId) ?: throw StError.NotFound("会话不存在。")
        val owners = (if (chat.isGroup) chat.memberIds else listOf(chat.characterId)).distinct().mapNotNull { id ->
            content.getCharacter(id)?.let { BookOwner(id, it.name, it.attachedWorldBookIds) }
        }
        SessionBookSnapshot(chat, owners, content.bookIndex())
    }

    suspend fun save(expected: SessionBookSnapshot, value: SessionBookDraft): SessionBookSnapshot = chats.transaction {
        val current = read(expected.chat.id)
        val chat = current.chat
        if (!expected.sameBindings(current)) throw StError.Conflict("会话或角色的书单已变化，请重新载入后核对。")
        if (value.mode !in setOf("session", "merge", "character")) throw StError.Validation("无法识别挂载模式。")
        val ids = value.attachments.map { it.worldBookId }
        if (ids.distinct().size != ids.size && value.attachments != current.initial.attachments ||
            value.exclusions.distinct().size != value.exclusions.size && value.exclusions != current.initial.exclusions)
            throw StError.Validation("同一本书不能重复挂载或排除。")
        val unchanged = current.initial.attachments.toSet()
        for (book in value.attachments) {
            if (book in unchanged) continue // Preserve legacy depths while changing an unrelated activation.
            if (book.scanDepth != null && book.scanDepth !in 1..500 || book.insertDepth !in 1..500)
                throw StError.Validation("扫描和插入深度应为 1 到 500。")
        }
        val touched = (ids + value.exclusions + value.removedLinks +
            current.initial.attachments.map { it.worldBookId } + current.initial.exclusions +
            current.owners.flatMap { it.attached }).toSet()
        for (id in touched) {
            val before = expected.index[id]
            val now = current.index[id]
            if (before == null && now == null && id !in value.removedLinks &&
                (id !in ids || current.initial.attachments.any { it.worldBookId == id }) &&
                (id !in value.exclusions || id in current.initial.exclusions)) continue
            if (before == null || now == null || before.globalFor(chat) != now.globalFor(chat) ||
                before.linkedTo(chat) != now.linkedTo(chat))
                throw StError.Conflict("世界书的启用状态已变化，请重新载入。")
        }
        val at = Instant.now().toString()
        for (id in value.removedLinks) {
            val book = current.index[id]?.takeIf { it.linkedTo(chat) }
                ?: throw StError.Conflict("世界书的会话关联已变化。")
            content.removeSessionBookLink(book, chat.id, at)
        }
        chats.saveSession(chat.copy(overrides = value.applyTo(chat.overrides), updatedAt = at))
        read(chat.id)
    }

    /** The card form may stay open during a library edit. Never revive a deleted binding or overwrite
     * an independently changed tool switch while saving an ordering change. */
    suspend fun saveCard(card: CharacterCard, expected: CharacterCard?, settings: CharacterSettings,
                         previous: CharacterSettings): Pair<CharacterCard, CharacterSettings> = content.transaction {
        val current = content.getCharacter(card.id)
        if (current != null && (current.sourceNamespace != card.sourceNamespace || current.sourceId != card.sourceId))
            throw StError.Conflict("不能修改角色来源，请重新打开角色卡。")
        if ((current == null) != (expected == null) || expected != null && current != null &&
            current.copy(attachedWorldBookIds = expected.attachedWorldBookIds,
                contentRegexRulesJson = expected.contentRegexRulesJson, updatedAt = expected.updatedAt) != expected)
            throw StError.Conflict("角色资料已变化，请重新打开角色卡。")
        fun <T> merge(initial: T, latest: T, submitted: T): T = when {
            initial == submitted -> latest
            initial == latest || latest == submitted -> submitted
            else -> throw StError.Conflict("角色设置已在别处修改，当前编辑仍保留。")
        }
        val books = merge(expected?.attachedWorldBookIds.orEmpty(), current?.attachedWorldBookIds.orEmpty(), card.attachedWorldBookIds)
        val added = books.toSet() - current?.attachedWorldBookIds.orEmpty().toSet()
        if (added.isNotEmpty() && !content.bookIndex().mapTo(hashSetOf()) { it.id }.containsAll(added))
            throw StError.Conflict("选择的世界书已删除，请先移除该书。")
        // The rule sheet commits separately while the rest of a character form can stay open.
        val regex = merge(expected?.contentRegexRulesJson, current?.contentRegexRulesJson, card.contentRegexRulesJson)
        val next = card.copy(attachedWorldBookIds = books.distinct(), contentRegexRulesJson = regex)
        MvuValidation.character(current, next)
        content.saveCharacter(next)
        if (expected == null || settings != previous) {
            val stored = content.characterSettings(card.id)
            content.saveCharacterSettings(card.id, CharacterSettings(
                promptInjectionIds = merge(previous.promptInjectionIds, stored.promptInjectionIds, settings.promptInjectionIds),
                localTools = merge(previous.localTools, stored.localTools, settings.localTools),
                workspaceTools = merge(previous.workspaceTools, stored.workspaceTools, settings.workspaceTools),
                destructiveTools = merge(previous.destructiveTools, stored.destructiveTools, settings.destructiveTools),
            ))
        }
        next to content.characterSettings(card.id)
    }
}
