package com.simpletavern.app.stage.session

import com.simpletavern.app.stage.scene.CardPrint.Suit
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.ChatRole

/**
 * Read-only access to sessions for the stage (dev-plan stage 2). Until the floor grid exists (stage 4) the
 * stage enters a session from a plain list of these.
 */
object SessionSource {
    class Entry(val id: String, val title: String, val character: String, val model: String, val messages: Long, val updatedAt: String)

    /** One message card: [number] is its position among the cards shown, from 1. */
    class Message(val number: Int, val suit: Suit, val markdown: String)

    suspend fun list(core: SimpleTavernCore): List<Entry> {
        val names = core.listCharacters().associate { it.id to it.name }
        val models = core.listPresets().associate { it.id to modelOf(it.configJson) }
        return core.listChats()
            .map {
                Entry(it.id, it.title, names[it.characterId].orEmpty(), it.overrides.presetId?.let(models::get).orEmpty(),
                    core.chats.messageCount(it.id), it.updatedAt)
            }
            .filter { it.messages > 0 }
            .sortedByDescending { it.updatedAt }
    }

    /**
     * The selected version of every message, oldest first, as the cards of the column. `pageMessages` pages
     * oldest first (its KDoc and `observeMessages`' say newest first; only `observeMessages` is).
     */
    suspend fun messages(core: SimpleTavernCore, chatId: String): List<Message> {
        val nodes = buildList {
            var offset = 0
            while (true) {
                val page = core.pageMessages(chatId, PAGE, offset)
                addAll(page)
                if (page.size < PAGE) break
                offset += PAGE
            }
        }
        var number = 0
        return nodes.mapNotNull { node ->
            val m = node.selected ?: return@mapNotNull null
            val suit = when (m.role) {
                ChatRole.user -> Suit.USER
                ChatRole.assistant -> Suit.CHARACTER
                ChatRole.system -> Suit.SYSTEM
                else -> return@mapNotNull null
            }
            Message(++number, suit, m.content)
        }
    }

    /** The model a preset's config names, read as the settings screen does. */
    private fun modelOf(configJson: String): String {
        val c = runCatching { org.json.JSONObject(configJson) }.getOrNull() ?: return ""
        return c.optString("model").ifBlank { c.optJSONObject("selectedModel")?.optString("modelId").orEmpty() }
            .ifBlank { c.optString("defaultModel") }
    }

    private const val PAGE = 500
}
