package com.simpletavern.core.api

import com.simpletavern.core.data.ContentRepository
import com.simpletavern.core.data.ChatRepository
import com.simpletavern.core.data.WorldBookOrder
import com.simpletavern.core.memory.WorldBookMatcher
import kotlinx.serialization.json.*
import com.simpletavern.core.data.NativeJsonInput
import com.simpletavern.core.importer.WorldBookFileDecoder
import com.simpletavern.core.model.*
import java.time.Instant
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Each affected row is identified independently, even when two chats have the same title. */
data class WorldBookDeletion(
    val book: WorldBook,
    val characters: List<Link>,
    val sessions: List<Link>,
) {
    data class Link(val id: String, val name: String, val reason: String)
}

internal class WorldBookLibraryService(private val content: ContentRepository, private val chats: ChatRepository) {
    private fun settings(raw: String?): JsonObject =
        if (raw == null) JsonObject(emptyMap()) else NativeJsonInput.parse(raw) as? JsonObject
            ?: throw StError.Validation("无法读取世界书扫描设置")

    private fun depth(settings: JsonObject) =
        (settings["worldBookEntryScanDepthDefault"] as? JsonPrimitive)?.intOrNull?.coerceAtLeast(0) ?: 2

    suspend fun scanDepth(namespace: String?): Int = withContext(Dispatchers.IO) {
        depth(settings(if (namespace == null) content.getSettingsJson() else content.getSourceSettingsJson(namespace)))
    }

    /** Patch only this option. In particular, never replace model defaults or imported settings. */
    suspend fun saveDepth(expected: Int, value: Int) = content.transaction {
        if (value !in 0..500) throw StError.Validation("扫描深度应为 0 到 500")
        val current = settings(content.getSettingsJson())
        if (depth(current) != expected) throw StError.Conflict("默认扫描深度已变化，请重新打开后再修改")
        val updated = JsonObject(current + ("worldBookEntryScanDepthDefault" to JsonPrimitive(value)))
        content.saveSettingsJson(updated.toString(), Instant.now().toString())
    }

    private suspend fun requireUnchanged(original: WorldBook) {
        if (content.getWorldBook(original.id) != original) throw StError.Conflict("世界书已被修改或删除，未覆盖原书")
    }

    /** List direct bindings as well as those that would silently disappear through inheritance. */
    suspend fun deletionPreview(original: WorldBook): WorldBookDeletion = content.transaction {
        requireUnchanged(original)
        val id = original.id
        val cards = content.listCharacters().filter { id in it.attachedWorldBookIds }.associateBy { it.id }
        val characters = cards.values.map { WorldBookDeletion.Link(it.id, it.name, "角色挂载") }.sortedBy { it.id }
        val meetings = chats.listSessions().mapNotNull { chat ->
            val o = chat.overrides
            val inherited = (if (chat.isGroup) chat.memberIds else listOf(chat.characterId)).any { it in cards }
            val direct = o.worldBookAttachments.any { it.worldBookId == id }
            val legacy = chat.id in original.sessionChatIds
            val excluded = id in o.worldBookGlobalExclusions
            val active = WorldBookOrder.applies(chat, if (inherited) listOf(id) else emptyList(), original)
            val reason = when {
                active && direct && o.worldBookSelectionMode != "character" -> "会话挂载"
                active && inherited && o.worldBookSelectionMode != "session" -> "跟随角色"
                active && original.globalActive -> "全局生效"
                active || legacy -> "书内关联"
                direct -> "保留的挂载设置"
                excluded -> "全局排除记录"
                else -> return@mapNotNull null
            }
            WorldBookDeletion.Link(chat.id, chat.title.ifBlank { "未命名会话" }, reason)
        }.sortedBy { it.id }
        WorldBookDeletion(original, characters, meetings)
    }

    suspend fun delete(preview: WorldBookDeletion) = content.transaction {
        if (deletionPreview(preview.book) != preview) throw StError.Conflict("关联内容已变化，请重新核对删除范围")
        content.deleteWorldBook(preview.book.id, preview.book.updatedAt)
    }

    /** The store serializes a whole book into one row. A failed read-back must roll the write back. */
    private suspend fun store(book: WorldBook) {
        content.saveWorldBook(book)
        if (content.getWorldBook(book.id) != book) throw StError.Conflict("无法完整保存这本世界书")
    }

    suspend fun commit(original: WorldBook?, draft: WorldBook): WorldBook {
        val entries = withContext(Dispatchers.Default) {
            if (draft.id.isBlank() || draft.name.isBlank()) throw StError.Validation("请填写世界书名称")
            val seen = hashSetOf<String>()
            val before = original?.entries?.associateBy { it.id }.orEmpty()
            draft.entries.mapIndexed { index, entry ->
                if (entry.id.isBlank() || !seen.add(entry.id)) throw StError.Validation("第 ${index + 1} 条的标识无效或重复")
                // Allow renaming, reordering or disabling a legacy book with unsupported rules.
                val old = before[entry.id]
                if (old?.regex != entry.regex || old.position != entry.position || (!old.enabled && entry.enabled)) {
                    WorldBookMatcher.validationError(entry)?.let {
                        throw StError.Validation("第 ${index + 1} 条，$it")
                    }
                }
                entry.copy(orderIndex = index)
            }
        }
        return content.transaction {
            val now = Instant.now().toString()
            if (original == null) {
                if (content.getWorldBook(draft.id) != null) throw StError.Conflict("这本世界书已经存在")
            } else {
                if (original.id != draft.id) throw StError.Conflict("待保存的世界书与原书不一致")
                requireUnchanged(original)
            }
            // Session bindings and import metadata are owned by their respective services.
            val base = original ?: WorldBook(draft.id, draft.name, createdAt = now, updatedAt = now)
            base.copy(name = draft.name.trim(), entries = entries, globalActive = draft.globalActive, updatedAt = now)
                .also { store(it) }
        }
    }

    suspend fun importFile(source: File): WorldBookImportResult {
        val text = withContext(Dispatchers.IO) {
            if (!source.isFile) throw StError.NotFound("worldbook input missing")
            source.inputStream().use { NativeJsonInput.read(it, WorldBookFileDecoder.MAX_INPUT_BYTES) }
        }
        return importJson(text, source.name)
    }

    suspend fun importJson(text: String, filename: String): WorldBookImportResult {
        val result = withContext(Dispatchers.Default) { WorldBookFileDecoder.decode(text, filename) }
        content.transaction { store(result.worldBook) }
        return result
    }

    suspend fun attach(characterId: String, worldBookId: String, expectedUpdatedAt: String): CharacterCard = content.transaction {
        val character = character(characterId, expectedUpdatedAt)
        content.getWorldBook(worldBookId) ?: throw StError.NotFound("worldbook")
        if (worldBookId in character.attachedWorldBookIds) return@transaction character
        character.copy(attachedWorldBookIds = character.attachedWorldBookIds + worldBookId,
            updatedAt = Instant.now().toString()).also { content.saveCharacter(it) }
    }

    suspend fun detach(characterId: String, worldBookId: String, expectedUpdatedAt: String): CharacterCard = content.transaction {
        val character = character(characterId, expectedUpdatedAt)
        if (worldBookId !in character.attachedWorldBookIds) return@transaction character
        character.copy(attachedWorldBookIds = character.attachedWorldBookIds - worldBookId,
            updatedAt = Instant.now().toString()).also { content.saveCharacter(it) }
    }

    private suspend fun character(id: String, expectedUpdatedAt: String): CharacterCard {
        val current = content.getCharacter(id) ?: throw StError.NotFound("character")
        if (current.updatedAt != expectedUpdatedAt) throw StError.Conflict("character changed since it was read")
        return current
    }
}
