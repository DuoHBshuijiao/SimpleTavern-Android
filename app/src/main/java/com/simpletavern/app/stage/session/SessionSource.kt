package com.simpletavern.app.stage.session

import com.simpletavern.app.stage.scene.TableScene
import com.simpletavern.core.api.SimpleTavernCore
import java.time.Instant
import java.time.OffsetDateTime
import kotlin.math.ln

/**
 * The sessions the stage can open (their cards are [LiveSession]'s), and how they lie on the floor: a row per
 * character, its sessions newest first ([rows]).
 */
object SessionSource {
    class Entry(
        val id: String,
        val title: String,
        val character: String,
        val characterId: String,
        val model: String,
        val messages: Long,
        /** When it was last played, in epoch milliseconds (0 when unknown). */
        val playedAt: Long,
    )

    /** What lies on the floor: the [rows], and every session newest first ([entries]). */
    class Table(val entries: List<Entry>, val rows: List<TableScene.Row>, val rowEntries: List<List<Entry>>)

    /**
     * Reads the floor. Rows go by when their character was last played, but only the first time: given the
     * [order] the floor has now (character ids), rows keep their places and new characters come after, so a
     * session dealt or played never sends the floor off to another row under the finger.
     */
    suspend fun list(core: SimpleTavernCore, order: List<String>? = null): Table {
        val characters = core.listCharacters()
        val names = characters.associate { it.id to it.name }
        val models = core.listPresets().associate { it.id to modelOf(it.configJson) }
        val entries = core.listChats()
            .map {
                // The session's own model (the model panel's choice), else its preset's.
                val own = runCatching { org.json.JSONObject(it.overrides.paramsJson ?: "{}").text("model") }.getOrDefault("")
                Entry(it.id, it.title, names[it.characterId].orEmpty(), it.characterId, own.ifBlank { it.overrides.presetId?.let(models::get).orEmpty() },
                    core.chats.messageCount(it.id), epochOf(it.updatedAt))
            }
            .filter { it.messages > 0 }
            .sortedByDescending { it.playedAt }
        val now = System.currentTimeMillis()
        // Characters with sessions first, the most recently played first; then those never played.
        val byCharacter = entries.groupBy { it.characterId }
        val fresh = byCharacter.keys.toList() + characters.map { it.id }.filter { it !in byCharacter }
        val ids = if (order == null) fresh else order.filter { it in fresh } + fresh.filter { it !in order }
        val rowEntries = ids.map { byCharacter[it].orEmpty() }
        val rows = ids.mapIndexed { i, id ->
            val sessions = rowEntries[i]
            val last = sessions.maxOfOrNull { it.playedAt } ?: 0L
            TableScene.Row(
                characterId = id,
                name = names[id] ?: sessions.firstOrNull()?.character?.ifBlank { null } ?: "无名",
                hue = hueOf(id),
                wear = wearOf(now, last),
                sessions = sessions.map { TableScene.Deck(it.id, it.title, TableScene.cardsFor(it.messages), wearOf(now, it.playedAt), footerOf(it, now)) },
                footer = listOfNotNull(if (sessions.isEmpty()) "还没有开过局" else "${sessions.size} 局", if (last > 0) dayOf(last, now) else null).let { listOf(it.joinToString(" · ")) },
            )
        }
        return Table(entries, rows, rowEntries)
    }

    /** The small print at the foot of [e]'s back: how long, when last played; its model under that. */
    fun footerOf(e: Entry, now: Long = System.currentTimeMillis()): List<String> =
        listOf(listOfNotNull("${e.messages} 张", if (e.playedAt > 0) dayOf(e.playedAt, now) else null).joinToString(" · "), e.model).filter { it.isNotBlank() }

    /** A day as the back prints it: 今天, 昨天, or the date (with the year once it is another year's). */
    private fun dayOf(at: Long, now: Long): String {
        val zone = java.time.ZoneId.systemDefault()
        val d = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        return when {
            d == today -> "今天"
            d == today.minusDays(1) -> "昨天"
            d.year == today.year -> "${d.monthValue}月${d.dayOfMonth}日"
            else -> "${d.year}年${d.monthValue}月${d.dayOfMonth}日"
        }
    }

    /**
     * How dull a deck's gilt is (scene-spec §3) for one last played at [at]: bright for a few days, oxidising
     * over months; a deck never played is half dull.
     */
    private fun wearOf(now: Long, at: Long): Float {
        if (at <= 0L) return 0.5f
        val days = ((now - at) / 86_400_000f).coerceAtLeast(0f)
        return (ln(1f + days / 3f) / ln(1f + 240f / 3f)).coerceIn(0f, 1f)
    }

    /** A steady hue for a character's backs: one of a few muted inks, picked by its id. */
    private fun hueOf(id: String): Int = HUES[Math.floorMod(id.hashCode(), HUES.size)]

    private val HUES = intArrayOf(
        0xFFB0526A.toInt(), 0xFF5A7FB0.toInt(), 0xFF6FA07A.toInt(), 0xFFB08A4E.toInt(), 0xFF8A62B0.toInt(), 0xFF4E9AA6.toInt(),
    )

    /** Timestamps come both as `…Z` and with an offset (imported ones). */
    private fun epochOf(s: String): Long =
        runCatching { OffsetDateTime.parse(s).toInstant().toEpochMilli() }.recoverCatching { Instant.parse(s).toEpochMilli() }.getOrDefault(0L)

    /** The model a preset's config names, read as the settings screen does. */
    private fun modelOf(configJson: String): String {
        val c = runCatching { org.json.JSONObject(configJson) }.getOrNull() ?: return ""
        return c.text("model").ifBlank { c.optJSONObject("selectedModel")?.text("modelId").orEmpty() }
            .ifBlank { c.text("defaultModel") }
    }
}

/** A text field of [this], blank when missing or JSON null (org.json's optString gives "null" for that). */
internal fun org.json.JSONObject.text(key: String): String = if (isNull(key)) "" else optString(key)
