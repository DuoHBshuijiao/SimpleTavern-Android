package com.simpletavern.app.stage.pages

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.Ledger
import com.simpletavern.app.stage.ledger.LedgerButton
import com.simpletavern.app.stage.ledger.LedgerButtons
import com.simpletavern.app.stage.ledger.LedgerNote
import com.simpletavern.app.stage.ledger.LedgerPage
import com.simpletavern.app.stage.ledger.LedgerRow
import com.simpletavern.app.stage.ledger.LedgerSection
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.llm.HttpLog
import com.simpletavern.core.llm.StreamedResponse
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The HTTP log (feature G10): the latest requests to the model since the app started, newest first, keys
 * masked. Each opens to its address, headers, body and the response, with a stream put back together into the
 * one response it amounts to; all selectable and copyable.
 */
@Composable
fun HttpLogPage(core: SimpleTavernCore, onClose: () -> Unit) {
    var reloads by remember { mutableIntStateOf(0) }
    val entries = remember(reloads) { core.httpLog() }
    var open by remember { mutableStateOf<HttpLog.Entry?>(null) }
    open?.let { e -> HttpEntryPage(e, onClose = { open = null }); return }
    LedgerPage("HTTP 日志", "最近 ${entries.size} 次请求，最多留 ${HttpLog.CAPACITY} 次", onClose) {
        LedgerNote("只记这次打开应用以来的请求，关掉应用就没了。API key 和登录凭据都已遮住。")
        LedgerButtons {
            LedgerButton("刷新") { reloads++ }
            LedgerButton("清空", danger = true, enabled = entries.isNotEmpty()) { core.clearHttpLog(); reloads++ }
        }
        if (entries.isEmpty()) LedgerNote("还没有请求。")
        entries.forEach { e ->
            LedgerRow(HttpWords.title(e), HttpWords.detail(e)) { open = e }
        }
    }
}

@Composable
private fun HttpEntryPage(e: HttpLog.Entry, onClose: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf<String?>(null) }
    val body = remember(e.id) { runCatching { JSONObject(e.requestBody).toString(2) }.getOrDefault(e.requestBody) }
    val events = remember(e.id) { e.response }
    val whole = remember(e.id) { StreamedResponse.assemble(events) }
    var showEvents by remember { mutableStateOf(false) }
    val shown = whole?.takeUnless { showEvents } ?: events
    LedgerPage(HttpWords.title(e), HttpWords.detail(e), onClose) {
        copied?.let { BasicText("已复制$it", style = Ledger.note, modifier = Modifier.padding(top = 6.dp)) }
        LedgerSection("地址")
        SelectionContainer { BasicText("${e.method} ${e.url}", style = Ledger.note) }
        LedgerSection("请求头")
        SelectionContainer { BasicText(e.requestHeaders.entries.joinToString("\n") { "${it.key}: ${it.value}" }, style = Ledger.note) }
        LedgerSection("请求体")
        LedgerButtons { LedgerButton("复制请求体") { clipboard.setText(AnnotatedString(body)); copied = "请求体" } }
        if (e.bodyCut) LedgerNote("请求体太长，只留了前面一部分。")
        SelectionContainer { BasicText(body.take(30_000) + if (body.length > 30_000) "\n…（页面上只显示前 30000 字，复制是全部）" else "", style = Ledger.note) }
        LedgerSection("返回")
        e.error?.let { BasicText(it, style = Ledger.error) }
        if (e.responseCut) LedgerNote("返回太长，只留了前面一部分。")
        if (whole != null) LedgerNote(if (showEvents) "原样收到的内容，流式的每行一个事件。" else "完整响应，流式返回已经拼好。")
        LedgerButtons {
            LedgerButton("复制返回", enabled = shown.isNotEmpty()) { clipboard.setText(AnnotatedString(shown)); copied = "返回" }
            if (whole != null) LedgerButton(if (showEvents) "看完整响应" else "看原始事件") { showEvents = !showEvents }
        }
        SelectionContainer { BasicText(shown.ifEmpty { "（没有内容）" }.take(30_000) + if (shown.length > 30_000) "\n…（页面上只显示前 30000 字，复制是全部）" else "", style = Ledger.note) }
    }
}

object HttpWords {
    private val time = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())

    fun title(e: HttpLog.Entry): String {
        val path = runCatching { java.net.URI(e.url).let { it.host + it.path } }.getOrDefault(e.url)
        return "${status(e)}  $path"
    }

    fun status(e: HttpLog.Entry): String = when {
        e.status != null -> e.status.toString()
        e.durationMs == null -> "进行中"
        else -> "失败"
    }

    fun detail(e: HttpLog.Entry): String = listOfNotNull(
        runCatching { time.format(Instant.parse(e.at)) }.getOrNull(),
        e.model,
        e.durationMs?.let { if (it >= 1000) "%.1f 秒".format(it / 1000.0) else "$it 毫秒" },
        e.error,
    ).joinToString(" · ")
}
