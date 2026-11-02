package com.simpletavern.app.dev

import android.content.Context
import android.net.Uri
import android.util.Log
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.ImportReport
import java.io.File
import java.util.zip.ZipFile

/**
 * The test data a reset goes back to: a desktop export, picked once with the file picker and kept inside the app.
 * Only an export with its keys removed (tools/testdata/strip-keys.py) is accepted.
 */
object DevTestData {
    private fun root(context: Context) = context.getDir("dev_testdata", Context.MODE_PRIVATE)
    fun file(context: Context) = File(root(context), "test-data.zip")
    private fun pendingFile(context: Context) = File(root(context), "import.pending")

    /** Matches a key field with a value in it. */
    private val KEY_FIELD = Regex("\"(apiKey|api_key|accessKey|secretKey|secret|password|token)\"\\s*:\\s*\"[^\"]+\"")
    private val KEY_SHAPED = Regex("sk-[A-Za-z0-9_-]{16,}|AIza[0-9A-Za-z_-]{30,}")

    /** Copies the picked export in; refuses one that is not a ZIP or still holds a key. */
    fun adopt(context: Context, uri: Uri) {
        val tmp = File(root(context), "incoming.zip")
        try {
            context.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "读不到这个文件" }
                tmp.outputStream().use { input.copyTo(it) }
            }
            val withKey = try {
                ZipFile(tmp).use { z ->
                    z.entries().asSequence().filter { it.name.endsWith(".json") }.firstOrNull { e ->
                        val text = z.getInputStream(e).bufferedReader().readText()
                        KEY_FIELD.containsMatchIn(text) || KEY_SHAPED.containsMatchIn(text)
                    }?.name
                }
            } catch (e: java.util.zip.ZipException) {
                throw IllegalArgumentException("不是 ZIP 文件")
            }
            require(withKey == null) { "这份数据里还有 API key（$withKey），先用 strip-keys.py 去掉" }
            tmp.copyTo(file(context), overwrite = true)
        } finally {
            tmp.delete()
        }
    }

    /** Imports the kept export into the current data (merging). */
    suspend fun importNow(context: Context, core: SimpleTavernCore): ImportReport {
        pendingFile(context).delete()
        val zip = file(context)
        require(zip.isFile) { "还没有选测试数据" }
        val report = core.runImport(zip)
        Log.i(DevTools.TAG, "test data imported: success=${report.success}, ${report.items.size} items")
        DevTools.ensurePreset(core)
        return report
    }

    /** A reset: wipe at the next start ([DevSnapshots.scheduleWipe]), then import there. */
    fun scheduleReset(context: Context) {
        DevSnapshots.scheduleWipe(context)
        pendingFile(context).writeText("1")
    }

    fun importPending(context: Context) = pendingFile(context).exists() && file(context).isFile
}
