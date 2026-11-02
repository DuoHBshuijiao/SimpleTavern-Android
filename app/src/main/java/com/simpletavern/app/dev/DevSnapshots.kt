package com.simpletavern.app.dev

import android.content.Context
import android.database.sqlite.SQLiteException
import android.util.Log
import com.simpletavern.core.data.db.AppDatabase
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Snapshots of the app's data for testing: save the lot, play, break things, load it back.
 *
 * A snapshot is the database (written with `VACUUM INTO`, a consistent copy even while the app runs; older SQLite
 * gets a checkpoint and a file copy) plus the
 * backend's file tree `files/st`, without the parts that are not data: stored keys (`credentials`, and the
 * encrypted prefs, which are outside `files/st` anyway), sandboxes, backups, logs and staging folders. Loading
 * one, or wiping the data, cannot happen under an open database, so it is written down as pending, the process
 * restarts ([DevRestart]), and [applyPending] does it before the backend opens anything.
 */
object DevSnapshots {
    class Snapshot(val id: String, val time: Instant, val note: String, val chats: Int, val bytes: Long)

    /** Folders under `files/st` that a snapshot leaves alone, both when saving and when loading. */
    private val KEEP = setOf("credentials", "sandboxes", "backups", "logs", "import_staging", "import_inputs", "copy_inputs", "speech_staging")
    private const val DB = "simpletavern.db"

    private fun root(context: Context) = context.getDir("dev_snapshots", Context.MODE_PRIVATE)
    private fun pendingFile(context: Context) = File(root(context), "pending.json")
    private fun stDir(context: Context) = File(context.filesDir, "st")

    fun list(context: Context): List<Snapshot> =
        root(context).listFiles().orEmpty().filter { it.isDirectory }.mapNotNull { dir ->
            val meta = runCatching { JSONObject(File(dir, "meta.json").readText()) }.getOrNull() ?: return@mapNotNull null
            Snapshot(dir.name, Instant.parse(meta.getString("time")), meta.optString("note"), meta.optInt("chats"), meta.optLong("bytes"))
        }.sortedByDescending { it.time }

    /** Saves a snapshot now; [chats] is only for the label. Call off the main thread. */
    fun create(context: Context, note: String, chats: Int): Snapshot {
        val time = Instant.now()
        val id = ID.format(time.atZone(ZoneId.systemDefault()))
        val dir = File(root(context), id).also { it.deleteRecursively(); it.mkdirs() }
        try {
            val db = File(dir, DB)
            val open = AppDatabase.get(context).openHelper.writableDatabase
            try {
                open.execSQL("VACUUM INTO '${db.absolutePath.replace("'", "''")}'")
            } catch (e: SQLiteException) {
                // SQLite before 3.27 (Android 10 and older, JVM tests) has no VACUUM INTO: fold the log into the file
                // and copy that; fine while nothing is being written, which the bench is for.
                // (A cursor runs its statement only when a row is read.)
                open.query("PRAGMA wal_checkpoint(FULL)").use { it.moveToFirst() }
                val live = context.getDatabasePath(DB)
                live.copyTo(db, overwrite = true)
                // Whatever the checkpoint could not fold in yet goes along; SQLite replays it on opening.
                File(live.path + "-wal").takeIf { it.length() > 0 }?.copyTo(File(db.path + "-wal"), overwrite = true)
            }
            val st = File(dir, "st").also { it.mkdirs() }
            stDir(context).listFiles().orEmpty().filter { it.name !in KEEP }.forEach { it.copyRecursively(File(st, it.name), overwrite = true) }
            val bytes = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            File(dir, "meta.json").writeText(JSONObject().put("time", time.toString()).put("note", note).put("chats", chats).put("bytes", bytes).toString())
            Log.i(DevTools.TAG, "snapshot $id saved ($note, $chats chats, $bytes bytes)")
            return Snapshot(id, time, note, chats, bytes)
        } catch (e: Throwable) {
            dir.deleteRecursively()
            throw e
        }
    }

    fun delete(context: Context, id: String) {
        File(root(context), id).takeIf { it.parentFile == root(context) }?.deleteRecursively()
    }

    /** Asks the next start to load snapshot [id]; restart afterwards. */
    fun scheduleRestore(context: Context, id: String) {
        pendingFile(context).writeText(JSONObject().put("op", "restore").put("id", id).toString())
    }

    /** Asks the next start to clear all data (keys stay); restart afterwards. */
    fun scheduleWipe(context: Context) {
        pendingFile(context).writeText(JSONObject().put("op", "wipe").toString())
    }

    /** Before the backend opens: carries out a pending load or wipe. */
    fun applyPending(context: Context) {
        val file = pendingFile(context)
        if (!file.exists()) return
        val op = runCatching { JSONObject(file.readText()) }.getOrNull()
        file.delete()
        when (op?.optString("op")) {
            "restore" -> {
                val dir = File(root(context), op.optString("id"))
                if (!File(dir, DB).isFile) { Log.w(DevTools.TAG, "snapshot ${dir.name} is gone, nothing loaded"); return }
                clear(context)
                val live = context.getDatabasePath(DB).also { it.parentFile?.mkdirs() }
                File(dir, DB).copyTo(live, overwrite = true)
                File(dir, "$DB-wal").takeIf { it.isFile }?.copyTo(File(live.path + "-wal"), overwrite = true)
                File(dir, "st").listFiles().orEmpty().forEach { it.copyRecursively(File(stDir(context), it.name), overwrite = true) }
                Log.i(DevTools.TAG, "snapshot ${dir.name} loaded")
            }
            "wipe" -> {
                clear(context)
                Log.i(DevTools.TAG, "data wiped")
            }
        }
    }

    /** Removes the database and everything in `files/st` but [KEEP]. */
    private fun clear(context: Context) {
        val db = context.getDatabasePath(DB)
        listOf("", "-wal", "-shm", "-journal").forEach { File(db.path + it).delete() }
        stDir(context).listFiles().orEmpty().filter { it.name !in KEEP }.forEach { it.deleteRecursively() }
    }

    private val ID = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
}
