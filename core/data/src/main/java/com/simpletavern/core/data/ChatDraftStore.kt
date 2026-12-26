package com.simpletavern.core.data

import androidx.room.withTransaction
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.data.db.SourceBlobEntity
import com.simpletavern.core.model.*
import kotlinx.serialization.Serializable
import java.time.Instant
import java.util.UUID

/** Local only. Reuse the versioned blob store so message append and draft delivery commit together. */
class ChatDraftStore(private val db: AppDatabase) {
    companion object {
        const val NAMESPACE = "local:composer:v1"
        fun key(chatId: String) = "$NAMESPACE:$chatId"
    }

    @Serializable
    private data class Record(val lease: String, val revision: Long, val draft: ChatDraft, val delivered: String? = null)

    private suspend fun read(id: String): Record? {
        val row = db.imports().getBlob(key(id)) ?: return null
        if (row.namespace != NAMESPACE || (row.sourcePath.isNotEmpty() && row.sourcePath != id)) throw StError.Conflict("draft identity mismatch")
        return Jsonx.decodeOrNull<Record>(row.contentJson) ?: throw StError.Validation("unreadable local draft")
    }

    private suspend fun put(id: String, record: Record) {
        val json = Jsonx.encode(record)
        // Stay below the Android cursor window, including JSON escaping and UTF-8 text.
        if (json.toByteArray().size > 1536 * 1024) throw StError.Validation("local draft too large")
        // Index only non-empty drafts. The library can show a badge without reading private text.
        val active = with(record.draft) { !current.empty || alternatives.isNotEmpty() || expanded != null || pending != null }
        db.imports().upsertBlob(SourceBlobEntity(key(id), NAMESPACE, if (active) id else "", json, Instant.now().toString()))
    }

    /** Opening fences off delayed writes from a previous activity or a replaced chat. */
    suspend fun open(id: String): DraftSession? = db.withTransaction {
        if (db.chats().get(id) == null) throw StError.NotFound("chat")
        val previous = read(id)?.draft ?: ChatDraft()
        if (previous.pending != null && db.tasks().activeGenerationForChat(id).isNotEmpty()) return@withTransaction null
        val session = DraftSession(id, UUID.randomUUID().toString(), previous.recoverPending())
        put(id, Record(session.lease, 0, session.initial))
        session
    }

    suspend fun save(session: DraftSession, revision: Long, value: ChatDraft) = db.withTransaction {
        val stored = read(session.chatId)
        if (stored?.lease != session.lease) throw StError.Conflict("draft session changed")
        if (revision <= stored.revision) return@withTransaction
        // The user can type again while the generation worker is committing the previous send.
        val draft = if (value.pending != null && value.pending?.token == stored.delivered) value.copy(pending = null) else value
        put(session.chatId, stored.copy(revision = revision, draft = draft))
    }

    /** Null leaves the decision pending. Never infer delivery just because a message looks similar. */
    suspend fun delivered(session: DraftSession, token: String): Boolean? = db.withTransaction {
        val row = read(session.chatId)
        when {
            row == null || row.lease != session.lease -> null
            row.delivered == token -> true
            row.draft.pending?.token != token -> null
            db.tasks().activeGenerationForChat(session.chatId).isNotEmpty() -> null
            else -> false
        }
    }

    /** Only called inside ChatRepository.appendNode's transaction. */
    internal suspend fun consume(chatId: String, token: String, message: MessageCandidate) {
        val record = read(chatId) ?: throw StError.Conflict("draft no longer exists")
        val pending = record.draft.pending
        if (pending == null || pending.token != token || (message.role != ChatRole.user && !message.isSystemInput) ||
            pending.value.text.trim() != message.content.trim() ||
            pending.value.files.map { it.id }.sorted() != (message.images + message.attachments).map { it.id }.sorted()
        ) throw StError.Conflict("draft changed before delivery")
        put(chatId, record.copy(draft = record.draft.copy(pending = null), delivered = token))
    }

    internal suspend fun delete(id: String) = db.imports().deleteBlob(key(id))
}
