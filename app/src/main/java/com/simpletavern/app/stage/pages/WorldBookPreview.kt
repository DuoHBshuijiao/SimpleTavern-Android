package com.simpletavern.app.stage.pages

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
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
import com.simpletavern.core.memory.WorldBookHit
import com.simpletavern.core.memory.WorldBookMatch
import com.simpletavern.core.memory.WorldBookMatcher
import com.simpletavern.core.model.ChatRole
import com.simpletavern.core.model.ContextMessage
import com.simpletavern.core.model.WorldBook
import com.simpletavern.core.model.WorldBookAttachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TEST_LIMIT = 16_384
private class Trial(val text: String, val splitLines: Boolean)
private enum class Filter(val label: String) { ALL("全部"), HIT("已触发"), MISS("未触发"), ISSUE("异常") }

private class Report(val matches: List<WorldBookMatch>, val depth: Int, val messageCount: Int) {
    val rows = mapOf(
        Filter.ALL to matches,
        Filter.HIT to matches.filter { it.triggered },
        Filter.MISS to matches.filterNot { it.triggered },
        Filter.ISSUE to matches.filter { it.hit?.problem != null || it.triggered && !it.injectable },
    )
    val usable = matches.count { it.injectable }
}

/** Operates on the caller's draft. No conversation history, model call or database write. */
@Composable
internal fun WorldBookPreview(
    core: SimpleTavernCore,
    books: List<WorldBook>,
    attachments: List<WorldBookAttachment> = emptyList(),
    singleEntry: Boolean = false,
    namespace: String? = null,
    onClose: () -> Unit,
) {
    val identity = remember(books, attachments, singleEntry, namespace) { Any() }
    key(identity) {
        val first = books.singleOrNull()
        val subtitle = if (singleEntry) first?.entries?.singleOrNull()?.title.orEmpty().ifBlank { "未命名条目" }
            else first?.name ?: "当前书单 · ${books.size} 本"
        val focus = LocalFocusManager.current
        val list = rememberLazyListState()
        val scope = rememberCoroutineScope()
        var text by remember { mutableStateOf("") }
        var splitLines by remember { mutableStateOf(!singleEntry) }
        var trial by remember { mutableStateOf<Trial?>(null) }
        var report by remember { mutableStateOf<Report?>(null) }
        var warning by remember { mutableStateOf<String?>(null) }
        var filter by remember { mutableStateOf(Filter.ALL) }
        fun reset() {
            trial = null
            report = null
            warning = null
            filter = Filter.ALL
        }
        LaunchedEffect(trial) {
            val request = trial ?: return@LaunchedEffect
            try {
                val depth = withContext(Dispatchers.IO) { core.worldBookScanDepth(namespace) }
                val next = withContext(Dispatchers.Default) {
                    val lines = if (request.splitLines) request.text.lines() else listOf(request.text)
                    val messages = lines.map { ContextMessage(ChatRole.user, it) }
                    Report(WorldBookMatcher.preview(books, messages, attachments, depth, singleEntry), depth, messages.size)
                }
                ensureActive()
                if (trial === request) {
                    report = next
                    // Anchor the header on the same layout pass that inserts the results.
                    list.requestScrollToItem(1)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (trial === request) warning = DataWords.readable(failure)
            }
        }
        val results = report
        val busy = trial != null && results == null && warning == null
        LedgerPage(if (singleEntry) "条目试匹配" else "世界书试匹配", subtitle.take(80), onClose, scrollContent = false) {
            LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 36.dp)) {
                item {
                    Column {
                        if (singleEntry) first?.entries?.singleOrNull()?.let {
                            LedgerNote(if (it.regex.isBlank()) "未填写正则" else "正则  ${it.regex.short(180)}")
                        }
                        LedgerField("测试文本", text, {
                            reset()
                            if (it.length <= TEST_LIMIT) text = it
                            else warning = "最多可输入 16,384 个字符，已保留原文。请缩短后重试。"
                        }, hint = "在此输入或粘贴，不会写入会话")
                        LedgerButtons {
                            LedgerButton("整段一条", selected = !splitLines) { if (splitLines) { reset(); splitLines = false } }
                            LedgerButton("每行一条", selected = splitLines) { if (!splitLines) { reset(); splitLines = true } }
                        }
                        LedgerNote(if (splitLines) "从旧到新，每行视为一条用户消息，空行也计入深度。"
                            else "按一条用户消息扫描，保留所有换行。")
                    }
                }
                item {
                    Column {
                        LedgerButtons {
                            LedgerButton(if (busy) "停止" else "试匹配", enabled = books.isNotEmpty(), selected = true) {
                                focus.clearFocus()
                                reset()
                                if (!busy) trial = Trial(text, splitLines)
                            }
                            LedgerButton("清空", enabled = text.isNotEmpty() || results != null || warning != null) {
                                reset()
                                text = ""
                                scope.launch { list.scrollToItem(0) }
                            }
                        }
                        if (busy) LedgerNote("正在试匹配…")
                        warning?.let { BasicText(it, style = Ledger.error) }
                        if (books.isEmpty()) LedgerNote("当前书单没有世界书。")
                        if (results != null) {
                            if (singleEntry) results.matches.singleOrNull()?.let { row ->
                                LedgerSection("原文试匹配")
                                val problem = row.editorHit?.problem
                                if (problem != null) BasicText(problem.message, style = Ledger.error)
                                else LedgerNote(row.editorHit?.description() ?: "请先填写正则")
                                LedgerNote("整段测试，不额外开启多行模式，也不检查启用状态。")
                            }
                            val hits = results.rows.getValue(Filter.HIT).size
                            LedgerSection(if (singleEntry) "发送时的触发规则" else "触发 ${hits} 条 · 可注入 ${results.usable} 条")
                            LedgerNote("${results.messageCount} 条测试消息 · 默认扫描 ${if (results.depth == 0) "0（全部触发）" else "${results.depth} 条"}")
                            if (results.matches.isEmpty()) LedgerNote("这份书单还没有条目。")
                            else if (!singleEntry) LedgerButtons {
                                results.rows.forEach { (mode, rows) ->
                                    if (mode != Filter.ISSUE || rows.isNotEmpty())
                                        LedgerButton("${mode.label} ${rows.size}", enabled = rows.isNotEmpty(), selected = filter == mode) {
                                            filter = mode
                                        }
                                }
                            }
                        }
                    }
                }
                if (results != null) {
                    items(results.rows.getValue(filter)) { row ->
                        MatchRow(row, singleEntry, books.size > 1)
                    }
                    item {
                        LedgerNote("仅测试输入文本。实际发送还会受历史截断、占位符替换和上下文预算影响。")
                        LedgerButtons { LedgerButton("回到测试文本") { scope.launch { list.scrollToItem(0) } } }
                    }
                }
            }
        }
    }
}

@Composable
private fun MatchRow(row: WorldBookMatch, single: Boolean, showBook: Boolean) {
    val entry = row.entry
    val title = buildString {
        if (showBook) append(row.book.name.short(48)).append(" · ")
        append(entry.title.ifBlank { "未命名条目" }.short(64))
        append(if (row.triggered) " · 已触发" else " · 未触发")
    }
    val detail = buildString {
        when {
            !entry.enabled -> append("条目已停用")
            entry.constantActive -> append("常驻条目")
            entry.scanDepth == null && row.scanDepth == 0 -> append("默认深度为 0，所有启用条目均触发")
            entry.regex.isBlank() -> append("未填写正则")
            else -> {
                append(if (entry.scanDepth != null) "条目深度" else "整书深度")
                append(" ${row.scanDepth} · 实扫 ${row.scannedCount} 条")
                if (entry.scanDepth == 0) append("（仅匹配空串）")
                if (row.hit?.problem == null) append("\n").append(row.hit?.description())
            }
        }
        if (!single && entry.regex.isNotBlank()) append("\n正则  ").append(entry.regex.short(100))
        if (row.triggered) {
            append("\n")
            append(when {
                !row.hasBody -> "正文为空，不注入"
                !row.positionSupported -> "不支持此插入位置，不注入"
                entry.position == null -> "整书合并 · 插入深度 ${row.insertDepth}"
                entry.position == "before_system_prompt" -> "系统提示词之前"
                entry.position == "after_system_prompt" -> "系统提示词之后"
                entry.position == "top_of_chat" -> "对话开头"
                entry.position == "bottom_of_chat" -> "对话末尾"
                else -> "条目插入深度 ${row.insertDepth}"
            })
            if (row.injectable && entry.position != null) {
                val role = when (entry.position) {
                    "before_system_prompt", "after_system_prompt" -> ChatRole.system
                    else -> entry.role
                }
                append(" · ").append(when (role) {
                    ChatRole.system -> "系统"
                    ChatRole.user -> "用户"
                    ChatRole.assistant -> "角色"
                    else -> role.name
                }).append(" · 优先级 ${entry.priority}")
            }
            if (row.injectable) append("\n").append(entry.content.short(180))
        }
    }
    Column {
        LedgerRow(title, detail, picked = row.injectable)
        row.hit?.problem?.let {
            BasicText(it.message + if (row.triggered) "，该条目仍无条件触发" else "，已跳过", style = Ledger.error)
        }
    }
}

private fun String.short(max: Int): String = if (length <= max) this else
    take(if (this[max - 1].isHighSurrogate()) max - 1 else max) + "…"
private fun WorldBookHit.description(): String = sample?.let {
    if (it.isEmpty()) "匹配空串" else "匹配「${it.replace("\r", "\\r").replace("\n", "\\n")}」"
} ?: "无匹配"
