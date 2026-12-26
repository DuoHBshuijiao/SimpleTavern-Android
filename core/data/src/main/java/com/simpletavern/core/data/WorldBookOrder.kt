package com.simpletavern.core.data

import com.simpletavern.core.model.ChatSession
import com.simpletavern.core.model.StError
import com.simpletavern.core.model.WorldBook

/** Library metadata only. Order is the same as the activation index, including same-name ties. */
data class BookListing(
    val id: String, val name: String, val globalActive: Boolean, val sourceNamespace: String?,
    val sessionChatIds: List<String>,
) {
    fun globalFor(chat: ChatSession) = globalActive && (sourceNamespace == null || sourceNamespace == chat.sourceNamespace)
    fun linkedTo(chat: ChatSession) = !globalActive && chat.id in sessionChatIds
}

/** The same selection rules for generation, editing a draft and checking deletion impact. */
object WorldBookOrder {
    fun applies(chat: ChatSession, characterIds: List<String>, book: WorldBook): Boolean =
        selected(chat, characterIds, listOf(BookListing(book.id, book.name, book.globalActive,
            book.sourceNamespace, book.sessionChatIds))).isNotEmpty()

    fun selected(chat: ChatSession, characterIds: List<String>, books: List<BookListing>): List<BookListing> {
        val overrides = chat.overrides
        val index = books.associateBy { it.id }
        val ids = linkedSetOf<String>()
        if (overrides.worldBookSelectionMode !in setOf("merge", "session", "character"))
            throw StError.Validation("无法识别世界书的挂载模式。")
        if (overrides.worldBookSelectionMode != "character") overrides.worldBookAttachments.mapTo(ids) { it.worldBookId }
        if (overrides.worldBookSelectionMode != "session") ids.addAll(characterIds)
        val excluded = overrides.worldBookGlobalExclusions.toSet()
        for (book in books) {
            if ((book.globalFor(chat) && book.id !in excluded) || book.linkedTo(chat)) ids += book.id
        }
        return ids.mapNotNull(index::get)
    }
}
