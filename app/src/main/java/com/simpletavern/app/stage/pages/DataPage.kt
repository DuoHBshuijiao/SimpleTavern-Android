package com.simpletavern.app.stage.pages

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.Ledger
import com.simpletavern.app.stage.ledger.LedgerButton
import com.simpletavern.app.stage.ledger.LedgerButtons
import com.simpletavern.app.stage.ledger.LedgerField
import com.simpletavern.app.stage.ledger.LedgerNote
import com.simpletavern.app.stage.ledger.LedgerPage
import com.simpletavern.app.stage.ledger.LedgerRow
import com.simpletavern.app.stage.ledger.LedgerSection
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.BackupOptions
import com.simpletavern.core.model.ImportReport
import com.simpletavern.core.model.ImportTaskProgress
import com.simpletavern.core.model.NativeBackupPreflight
import com.simpletavern.core.model.NativeRestoreInspection
import com.simpletavern.core.model.NativeRestoreMode
import com.simpletavern.core.model.StError
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import java.time.LocalDate

/** What the import and backup page says about a run: the counts of an import report, a backup's size. */
object DataWords {
    fun importLine(r: ImportReport): String {
        if (r.cancelled) return "导入已取消。"
        val ok = r.items.filter { it.status == "converted" }.groupingBy { it.kind }.eachCount()
        val parts = listOf("character" to "角色", "chat" to "会话", "persona" to "身份", "preset" to "预设", "worldbook" to "世界书")
            .mapNotNull { (k, label) -> ok[k]?.let { "$label $it" } }
        val failed = r.items.count { it.status == "failed" }
        val head = if (r.success) "导入完成" else "导入没有成功"
        return "$head：" + parts.joinToString(" · ").ifBlank { "没有新内容" } + if (failed > 0) "；$failed 项失败" else ""
    }

    fun importProgress(p: ImportTaskProgress): String {
        val phase = when (p.phase) {
            "queued" -> "排队"
            "input" -> "读取压缩包"
            "done", "done_cleanup_pending" -> "收尾"
            else -> p.phase
        }
        return "正在导入… $phase ${(p.fraction * 100).toInt().coerceIn(0, 100)}%" + if (p.files > 0) " · ${p.files} 个文件" else ""
    }

    fun size(bytes: Long): String = when {
        bytes >= 1L shl 30 -> "%.1f GB".format(bytes / (1L shl 30).toDouble())
        bytes >= 1L shl 20 -> "%.1f MB".format(bytes / (1L shl 20).toDouble())
        else -> "${(bytes / 1024).coerceAtLeast(1)} KB"
    }

    /** What a restore would do, as the inspection counted it. */
    fun restorePlan(i: NativeRestoreInspection): List<String> = buildList {
        val insert = i.tables.sumOf { it.insertRows }
        val same = i.tables.sumOf { it.identicalRows }
        val clash = i.tables.sumOf { it.conflictingRows }
        add("新增 $insert 行，已有相同的 $same 行" + if (clash > 0) "，和现有不同的 $clash 行" else "")
        add("文件：新增 ${i.newFiles}，相同 ${i.identicalFiles}" + if (i.conflictingFiles > 0) "，不同 ${i.conflictingFiles}" else "")
        if (i.credentialsChecked) add("API key：新增 ${i.newCredentials}，相同 ${i.identicalCredentials}" + if (i.conflictingCredentials > 0) "，不同 ${i.conflictingCredentials}" else "")
        if (clash > 0 || i.conflictingFiles > 0) add(if (i.mode == NativeRestoreMode.ADD_MISSING) "不同的部分保留手机上现有的。" else "不同的部分用备份里的覆盖。")
    }

    fun readable(e: Throwable): String = (e as? StError)?.message ?: e.message ?: e.javaClass.simpleName
}

/**
 * Bringing data in and keeping it safe (features I01–I04): an import (a desktop ZIP or a RikkaHub backup, told
 * apart by the backend), a native backup written where the player picks, and restoring one. [onChanged] runs
 * after anything that changed the data, so the floor is read again.
 */
@Composable
fun DataPage(core: SimpleTavernCore, onChanged: () -> Unit, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var line by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    fun work(start: String, block: suspend () -> String) {
        if (busy) return
        busy = true; line = start to false
        scope.launch {
            line = runCatching { block() }.fold({ it to false }, { DataWords.readable(it) to true })
            busy = false
        }
    }

    // --- import ---
    val pickImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        work("正在导入…") {
            // The progress flow keeps the last task's value; an old run is not shown as this one.
            val stale = core.observeImportTaskProgress().value?.taskId
            val watch = scope.launch {
                core.observeImportTaskProgress().filterNotNull().collect { p -> if (p.taskId != stale && busy) line = DataWords.importProgress(p) to false }
            }
            try { DataWords.importLine(core.runImport(uri)).also { onChanged() } } finally { watch.cancel() }
        }
    }

    // --- backup ---
    var withKeys by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    val pickBackup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        work("正在备份…") {
            val options = BackupOptions(includeCredentials = withKeys)
            core.exportBackup(uri, options, if (withKeys) password.toCharArray() else null)
            password = ""
            "备份好了" + if (withKeys) "，API key 用你设的密码加密在里面。" else "（不含 API key）。"
        }
    }

    // --- restore: pick, look inside, choose how, inspect, then restore ---
    var archive by remember { mutableStateOf<Uri?>(null) }
    var preflight by remember { mutableStateOf<NativeBackupPreflight?>(null) }
    var restorePassword by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf(NativeRestoreMode.ADD_MISSING) }
    var inspection by remember { mutableStateOf<NativeRestoreInspection?>(null) }
    val pickRestore = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        archive = null; preflight = null; inspection = null; restorePassword = ""
        work("正在读备份…") {
            preflight = core.preflightNativeBackup(uri)
            archive = uri
            "读好了，看下面。"
        }
    }

    LedgerPage("导入与备份", null, onClose) {
        line?.let { (t, bad) -> BasicText(t, style = if (bad) Ledger.error else Ledger.note, modifier = Modifier.padding(top = 6.dp)) }

        LedgerSection("导入")
        LedgerNote("桌面端导出的 ZIP，或 RikkaHub 的备份文件，会自动认出是哪一种。导入的角色、会话、身份、预设和世界书加进现有数据，不会覆盖。")
        LedgerButtons { LedgerButton("选文件导入…", enabled = !busy) { pickImport.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) } }

        LedgerSection("备份")
        LedgerNote("草稿文字和选区仅保存在本机。备份包含已导入的附件，包括还没发送的文件。")
        LedgerNote("把手机上的全部数据（会话、角色、记忆、附件、设置）存成一个文件，换机或出问题时用「恢复」读回来。")
        LedgerRow(if (withKeys) "带上 API key" else "不带 API key", "包含 API key 时需设置至少 12 位的密码，恢复时需要输入。", picked = withKeys) {
            if (!busy) {
                withKeys = !withKeys
                if (!withKeys) password = ""
            }
        }
        if (withKeys) LedgerField("备份密码", password, { if (!busy) password = it }, hint = "至少 12 位，请妥善保管", singleLine = true, password = true)
        LedgerButtons {
            LedgerButton("备份到…", enabled = !busy && (!withKeys || password.length >= 12)) {
                pickBackup.launch("SimpleTavern-备份-${LocalDate.now()}.zip")
            }
        }

        LedgerSection("恢复")
        LedgerNote("读回这个应用自己做的备份。先看一遍备份里有什么、会改动多少，确认了才写入。")
        LedgerButtons { LedgerButton("选备份文件…", enabled = !busy) { pickRestore.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) } }
        val pf = preflight
        val src = archive
        if (pf != null && src != null) {
            LedgerRow("备份于 ${pf.manifest.createdAt.take(16).replace('T', ' ')}", "解压后约 ${DataWords.size(pf.uncompressedBytes)}" + if (pf.manifest.credentialsIncluded) " · 带加密的 API key" else "")
            if (pf.manifest.credentialsIncluded) LedgerField("恢复密码", restorePassword, {
                if (!busy) { restorePassword = it; inspection = null }
            }, hint = "请输入备份时设置的密码", singleLine = true, password = true)
            LedgerRow(if (mode == NativeRestoreMode.ADD_MISSING) "【只补上手机上没有的】" else "只补上手机上没有的", "已有的不动，最稳妥") { mode = NativeRestoreMode.ADD_MISSING; inspection = null }
            LedgerRow(if (mode == NativeRestoreMode.REPLACE_INCLUDED) "【用备份覆盖】" else "用备份覆盖", "以备份为准，保留本机草稿") { mode = NativeRestoreMode.REPLACE_INCLUDED; inspection = null }
            val ins = inspection
            if (ins == null) LedgerButtons {
                LedgerButton("看看会改动什么", enabled = !busy && (!pf.manifest.credentialsIncluded || restorePassword.isNotEmpty())) {
                    work("正在比对…") {
                        inspection = core.inspectNativeRestore(src, restorePassword.ifEmpty { null }?.toCharArray(), mode)
                        "比对好了。"
                    }
                }
            } else {
                DataWords.restorePlan(ins).forEach { LedgerNote(it) }
                if (ins.blockingIssues > 0) {
                    LedgerNote("有 ${ins.blockingIssues} 处问题，这份备份现在恢复不了：" + ins.issues.filter { it.blocking }.take(3).joinToString("；") { it.code }, Modifier)
                } else LedgerButtons {
                    LedgerButton("恢复", danger = mode == NativeRestoreMode.REPLACE_INCLUDED, enabled = !busy) {
                        work("正在恢复…") {
                            val done = core.restoreNativeBackup(src, restorePassword.ifEmpty { null }?.toCharArray(), mode)
                            archive = null; preflight = null; inspection = null; restorePassword = ""
                            if (done.committed) onChanged()
                            if (done.committed) "恢复好了。" else done.error ?: "没有恢复成功。"
                        }
                    }
                }
            }
        }
    }
}
