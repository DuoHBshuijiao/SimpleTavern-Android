package com.simpletavern.core.api

import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.room.withTransaction
import java.io.File
import java.io.IOException
import com.simpletavern.core.data.StoragePaths
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.data.db.AttachmentEntity
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** How many attachment files a cleaning found or removed. */
data class AttachmentCleanReport(val files: Int, val bytes: Long)

/**
 * Removes attachment files nothing uses any more (feature I13), such as those left by deleted sessions. A file
 * counts as used if its id or path appears in any text of any table, so one sent again from another session, an
 * avatar or a speech clip stays without this having to know each place that can hold one. Files from the last day
 * stay too: one picked for a message still being written is not in any message yet.
 */
internal class AttachmentCleaner(private val db: AppDatabase, private val paths: StoragePaths) {
    /** [everything] also counts files that belong to no session (exports, voice previews). */
    suspend fun find(everything: Boolean): AttachmentCleanReport = withContext(Dispatchers.IO) { report(unused(everything)) }

    suspend fun clean(everything: Boolean): AttachmentCleanReport = withContext(Dispatchers.IO) {
        val candidates = unused(everything)
        if (candidates.isEmpty()) return@withContext AttachmentCleanReport(0, 0)
        val columns = textColumns()
        val removed = mutableListOf<AttachmentEntity>()
        for (row in candidates) db.withTransaction {
            // A draft may have acquired an old attachment while the initial scan was in flight.
            if (db.attachments().get(row.id) != row || columns.any { (table, column) -> mentioned(table, column, row) })
                return@withTransaction
            val file = managedPath(row) ?: return@withTransaction
            val bytes = file.length()
            if (file.exists() && (!file.isFile || !file.delete())) return@withTransaction
            db.attachments().delete(row.id)
            removed.add(row.copy(size = bytes))
        }
        report(removed)
    }

    private fun managedPath(row: AttachmentEntity): File? = try {
        val root = paths.attachments.canonicalFile
        val child = root.resolve(row.relativePath)
        child.takeIf { it.absoluteFile == it.canonicalFile && it.path.startsWith(root.path + File.separator) &&
            (!it.exists() || it.isFile) }
    } catch (_: IOException) { null }

    private fun report(rows: List<AttachmentEntity>) =
        AttachmentCleanReport(rows.size, rows.sumOf { row -> row.size ?: paths.attachmentFile(row.relativePath).length() })

    private suspend fun unused(everything: Boolean): List<AttachmentEntity> {
        val cutoff = Instant.now().minus(1, ChronoUnit.DAYS)
        val old = db.attachments().all().filter { row ->
            (everything || row.chatId != null) && runCatching { Instant.parse(row.createdAt).isBefore(cutoff) }.getOrDefault(false)
        }
        if (old.isEmpty()) return emptyList()
        // Most files are simply on a message: reading those first leaves only the few left over for the slow search.
        val onMessages = HashSet<String>()
        db.query(SimpleSQLiteQuery("SELECT imagesJson, attachmentsJson FROM message_candidates WHERE imagesJson <> '[]' OR attachmentsJson <> '[]'")).use { c ->
            while (c.moveToNext()) for (i in 0..1) ATTACHMENT_ID.findAll(c.getString(i).orEmpty()).forEach { onMessages += it.groupValues[1] }
        }
        val rest = old.filter { it.id !in onMessages }
        if (rest.isEmpty()) return emptyList()
        val columns = textColumns()
        return rest.filter { row -> managedPath(row) != null && columns.none { (table, column) -> mentioned(table, column, row) } }
    }

    private fun mentioned(table: String, column: String, row: AttachmentEntity): Boolean =
        db.query(SimpleSQLiteQuery("SELECT EXISTS(SELECT 1 FROM \"$table\" WHERE instr(\"$column\", ?) > 0 OR instr(\"$column\", ?) > 0)",
            arrayOf(row.id, row.relativePath))).use { c -> c.moveToFirst() && c.getInt(0) != 0 }

    /** Every text column of every ordinary table but the attachments' own (a full-text index only repeats its source). */
    private fun textColumns(): List<Pair<String, String>> {
        val tables = db.query(SimpleSQLiteQuery("SELECT name, sql FROM sqlite_master WHERE type = 'table'")).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0) to c.getString(1).orEmpty()) }
        }
        val virtual = tables.filter { (_, sql) -> sql.startsWith("CREATE VIRTUAL", ignoreCase = true) }.map { it.first }
        return tables.map { it.first }.filter { name ->
            name != "attachments" && name != "room_master_table" && name != "android_metadata" && !name.startsWith("sqlite_") &&
                virtual.none { name == it || name.startsWith(it + "_") }
        }.flatMap { table ->
            db.query(SimpleSQLiteQuery("PRAGMA table_info(\"$table\")")).use { c ->
                val name = c.getColumnIndexOrThrow("name")
                val type = c.getColumnIndexOrThrow("type")
                buildList { while (c.moveToNext()) if (c.getString(type).equals("TEXT", ignoreCase = true)) add(table to c.getString(name)) }
            }
        }
    }

    private companion object {
        val ATTACHMENT_ID = Regex("\"id\"\\s*:\\s*\"([^\"]+)\"")
    }
}
