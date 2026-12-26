package com.simpletavern.app.dev

import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.Ledger
import com.simpletavern.app.stage.ledger.LedgerButton
import com.simpletavern.app.stage.ledger.LedgerButtons
import com.simpletavern.app.stage.ledger.LedgerNote
import com.simpletavern.app.stage.ledger.LedgerPage
import com.simpletavern.app.stage.ledger.LedgerRow
import com.simpletavern.app.stage.ledger.LedgerSection
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.testing.fakes.FakeLlmServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The test bench (M0), the first ledger page: snapshots (save, load, delete), the test data (pick, import into
 * what is there, reset to it), and the fake model. Loading and resetting restart the app; both save a
 * snapshot first, so a mistake is one load away.
 */
@Composable
fun TestBench(core: SimpleTavernCore, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var snapshots by remember { mutableStateOf<List<DevSnapshots.Snapshot>>(emptyList()) }
    var open by remember { mutableStateOf<String?>(null) }
    var confirmReset by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    val data = DevTestData.file(context)
    LaunchedEffect(refresh) { snapshots = withContext(Dispatchers.IO) { DevSnapshots.list(context) } }

    /** Runs [block] off the main thread with [label] shown; its result (or error) becomes the message line. */
    fun run(label: String, block: suspend () -> String?) {
        if (working != null) return
        working = label
        message = null
        scope.launch {
            message = try {
                withContext(Dispatchers.IO) { block() }?.let { it to false }
            } catch (e: Throwable) {
                (e.message ?: e.javaClass.simpleName) to true
            }
            working = null
            refresh++
        }
    }
    suspend fun autoSave(note: String) {
        DevSnapshots.create(context, note, core.listChats().size)
        // Automatic snapshots pile up quickly; the five newest are kept.
        DevSnapshots.list(context).filter { it.note.startsWith("自动") }.drop(5).forEach { DevSnapshots.delete(context, it.id) }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) run("正在读取") { DevTestData.adopt(context, uri); "测试数据已收进应用" }
    }

    LedgerPage("测试台", "只在测试包里有 · 测之前先存一份，测坏了读档", onClose) {
        working?.let { BasicText("$it…", style = Ledger.note, modifier = Modifier.padding(top = 8.dp)) }
        message?.let { (text, bad) -> BasicText(text, style = if (bad) Ledger.error else Ledger.note, modifier = Modifier.padding(top = 8.dp)) }

        LedgerSection("存档")
        LedgerButtons {
            LedgerButton("存一份", enabled = working == null) {
                run("正在存档") { val s = DevSnapshots.create(context, "手动", core.listChats().size); "已存：${label(s)}" }
            }
        }
        if (snapshots.isEmpty()) LedgerNote("还没有存档。")
        for (s in snapshots) {
            LedgerRow(label(s), "${s.note} · ${s.chats} 个会话 · ${Formatter.formatShortFileSize(context, s.bytes)}", picked = open == s.id) {
                open = if (open == s.id) null else s.id
            }
            if (open == s.id) LedgerButtons {
                LedgerButton("读这份（会重启）", enabled = working == null) {
                    run("正在读档") {
                        autoSave("自动 · 读档前")
                        DevSnapshots.scheduleRestore(context, s.id)
                        withContext(Dispatchers.Main) { DevRestart.now(context) }
                        null
                    }
                }
                LedgerButton("删掉", danger = true, enabled = working == null) {
                    run("正在删除") { DevSnapshots.delete(context, s.id); open = null; "已删除" }
                }
            }
        }
        LedgerNote("存档包括全部会话、角色、预设和附件，不包括存着的 API key：读档不会动 key。")

        LedgerSection("测试数据")
        LedgerRow(
            if (data.isFile) "已收进应用：${Formatter.formatShortFileSize(context, data.length())}" else "还没有选测试数据",
            if (data.isFile) "收进时间 ${TIME.format(java.time.Instant.ofEpochMilli(data.lastModified()).atZone(ZoneId.systemDefault()))}"
            else "只接受去掉了 key 的桌面导出（tools/testdata/strip-keys.py 生成）",
        )
        LedgerButtons {
            LedgerButton("选择文件…", enabled = working == null) { picker.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) }
            LedgerButton("合并导入", enabled = working == null && data.isFile) {
                run("正在导入测试数据") {
                    autoSave("自动 · 导入前")
                    val report = DevTools.work("正在导入测试数据") { DevTestData.importNow(context, core) }
                    val problems = report.items.count { it.status != "converted" && it.status != "rolled_back" }
                    if (report.success) "导入完成：${report.items.size} 项" + (if (problems > 0) "，$problems 项有问题（见 logcat）" else "")
                    else throw IllegalStateException("导入失败，$problems 项有问题（见 logcat）")
                }
            }
            LedgerButton("重置为测试数据", danger = true, enabled = working == null && data.isFile) { confirmReset = !confirmReset }
        }
        if (confirmReset) {
            LedgerNote("重置会清空现在的全部会话和角色，再导入这份测试数据。会先自动存一份，存着的 key 不动。")
            LedgerButtons {
                LedgerButton("清空并重置（会重启）", danger = true, enabled = working == null) {
                    run("正在重置") {
                        autoSave("自动 · 重置前")
                        DevTestData.scheduleReset(context)
                        withContext(Dispatchers.Main) { DevRestart.now(context) }
                        null
                    }
                }
                LedgerButton("算了") { confirmReset = false }
            }
        }

        LedgerSection("假模型")
        val fake = DevTools.fake
        LedgerRow(
            if (fake.running) "运行中：127.0.0.1:${fake.boundPort}" else "没有运行",
            "已收到 ${fake.requests.size} 次请求",
        )
        LedgerNote("在会话的模型面板里选预设「${DevTools.PRESET_NAME}」，模型名决定它怎么回：")
        for (m in FakeLlmServer.Mode.entries) LedgerRow(m.model, m.label)
        LedgerNote("不连电脑、不花钱。电脑上的 tools/mock-llm 仍然可以照旧用（端口 8765）。")
    }
}

private fun label(s: DevSnapshots.Snapshot) = TIME.format(s.time.atZone(ZoneId.systemDefault()))

private val TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")
