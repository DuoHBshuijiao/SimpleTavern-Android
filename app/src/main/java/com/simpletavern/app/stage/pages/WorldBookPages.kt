package com.simpletavern.app.stage.pages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.CharacterCard
import com.simpletavern.core.model.ChatOverrides
import com.simpletavern.core.model.ChatSession
import com.simpletavern.core.model.WorldBook
import com.simpletavern.core.model.WorldBookAttachment

/**
 * Which world books a session uses (features W06, W08, W09), as the author ruled: a session follows the books
 * bound to its character until one is taken off or put on in it; from then on the session keeps its own list
 * (the backend's "session" selection mode), which later changes to the character do not touch.
 */
object SessionBooks {
    enum class From(val label: String) {
        CHARACTER("跟着角色"), SESSION("当前会话挂的"), GLOBAL("全局"), BOOK("书里记着当前会话"),
    }

    class Mounted(val book: WorldBook, val from: From)

    /** Where each book the session uses ([active], as the backend lists them) comes from. */
    fun mounted(chat: ChatSession, character: CharacterCard?, active: List<WorldBook>): List<Mounted> {
        val o = chat.overrides
        val own = o.worldBookAttachments.map { it.worldBookId }
        val characters = character?.attachedWorldBookIds.orEmpty()
        return active.map { b ->
            val from = when {
                o.worldBookSelectionMode != "character" && b.id in own -> From.SESSION
                o.worldBookSelectionMode != "session" && b.id in characters -> From.CHARACTER
                b.globalActive -> From.GLOBAL
                else -> From.BOOK
            }
            Mounted(b, from)
        }
    }

    /** The session follows its character's books, with nothing of its own. */
    fun following(o: ChatOverrides) = o.worldBookSelectionMode == "character" ||
        o.worldBookSelectionMode == "merge" && o.worldBookAttachments.isEmpty()

    /** The books the session lists itself, once it keeps its own: what it showed, the character's included. */
    private fun ownList(o: ChatOverrides, character: CharacterCard?) =
        order(o.worldBookSelectionMode, o.worldBookAttachments, character?.attachedWorldBookIds.orEmpty())

    internal fun order(mode: String, attachments: List<WorldBookAttachment>, inherited: List<String>): List<WorldBookAttachment> {
        val kept = attachments.distinctBy { it.worldBookId }
        val byId = kept.associateBy { it.worldBookId }
        val explicit = if (mode == "character") emptyList() else kept
        if (mode == "session") return explicit
        return (explicit + inherited.map { byId[it] ?: WorldBookAttachment(it) }).distinctBy { it.worldBookId }
    }

    /** Takes book [id] off the session. A global book is excluded from it; one only the book itself names is not handled here. */
    fun unmount(o: ChatOverrides, character: CharacterCard?, id: String, global: Boolean): ChatOverrides {
        val own = ownList(o, character)
        val detached = if (own.any { it.worldBookId == id })
            o.copy(worldBookSelectionMode = "session", worldBookAttachments = own.filterNot { it.worldBookId == id }) else o
        return if (global) detached.copy(worldBookGlobalExclusions = (o.worldBookGlobalExclusions + id).distinct()) else detached
    }

    /** Puts book [id] on the session (or lets a global one back in). */
    fun mount(o: ChatOverrides, character: CharacterCard?, id: String): ChatOverrides {
        if (id in o.worldBookGlobalExclusions) return o.copy(worldBookGlobalExclusions = o.worldBookGlobalExclusions - id)
        val own = ownList(o, character)
        if (own.any { it.worldBookId == id }) return o
        return o.copy(worldBookSelectionMode = "session", worldBookAttachments = own + WorldBookAttachment(id))
    }

    /** Back to following the character's books. */
    fun follow(o: ChatOverrides): ChatOverrides = o.copy(worldBookSelectionMode = "merge", worldBookAttachments = emptyList())
}

/** Preview the same book order that will be read for the selected speaker. */
@Composable
fun SessionWorldBooksPage(core: SimpleTavernCore, chatId: String, onClose: () -> Unit) {
    key(core, chatId) { SessionBookEditor(core, chatId, onClose) }
}
