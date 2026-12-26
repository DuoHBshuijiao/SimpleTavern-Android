@file:Suppress("DEPRECATION")

package com.simpletavern.app.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.stage.pages.AgentWords
import com.simpletavern.app.stage.session.CardProcess
import com.simpletavern.app.stage.session.ProcessBlock
import com.simpletavern.app.stage.session.ProcessBlock.ToolUse
import kotlinx.coroutines.delay
import org.json.JSONObject

/** Preserve the position of speech and reasoning, even between two batches without visible text. */
@Composable
internal fun ProcessRows(process: List<ProcessBlock>, live: Boolean) {
    var i = 0
    while (i < process.size) {
        when (val step = process[i++]) {
            is ProcessBlock.Said -> Markdown(step.text)
            is ProcessBlock.Thought -> Details("思考", step.text)
            is ToolUse -> {
                val start = i - 1
                while (i < process.size && (process[i] as? ToolUse)?.round == step.round) i++
                key(step.round, start) {
                    val end = i
                    val group = remember(process, start, end) { process.subList(start, end).filterIsInstance<ToolUse>() }
                    ToolBubble(group, live && end == process.size)
                }
            }
        }
    }
}

private val ToolUse.title get() = AgentWords.tool(name).ifBlank { "工具调用" }

internal enum class ToolState(val label: String, val alert: Boolean = false) {
    Waiting("等待结果"), Unfinished("未完成", true), Returned("已返回"),
    Failed("失败", true), Skipped("已跳过", true), Rejected("已拒绝", true), Ambiguous("无法匹配", true),
}

// Inspect small, structured execution receipts. File content and arbitrary shell stdout are data.
private fun receipt(raw: String?): JSONObject? {
    if (raw == null || raw.length > 32_768 || !raw.trimStart().startsWith('{')) return null
    if (raw.count { it == '{' || it == '[' } > 100) return null
    return runCatching { JSONObject(raw) }.getOrNull()
}

internal fun ToolUse.state(live: Boolean): ToolState {
    if (ambiguous) return ToolState.Ambiguous
    if (result == null) return if (live) ToolState.Waiting else ToolState.Unfinished
    val receipt = receipt(record)
    if (receipt?.opt("rejected") == true) return ToolState.Rejected
    if (receipt?.opt("cancelled") == true) return ToolState.Unfinished
    if (receipt?.opt("skipped") == true) return ToolState.Skipped
    if (receipt?.opt("isError") == true || receipt?.opt("ok") == false || receipt?.opt("timedOut") == true ||
        (receipt?.opt("exitCode") as? Number)?.toInt()?.let { it != 0 } == true) return ToolState.Failed
    if (name !in setOf("read_file", "workspace_read_file", "list_dir", "shell", "run_terminal", "bash")) {
        val reply = receipt(result)
        if (reply?.opt("ok") == false || reply?.opt("isError") == true) return ToolState.Failed
    }
    return ToolState.Returned
}

private fun ToolUse.hint(): String? {
    val args = receipt(arguments) ?: return null
    // Do not advertise full command lines, URLs with query strings, or file bodies in the summary.
    return when (name) {
        "read_file", "list_dir", "write_file", "create_file", "edit_file", "delete_file", "apply_patch",
        "workspace_read_file", "workspace_write_file", "workspace_create_file", "workspace_delete_file" ->
            (args.opt("path") as? String)?.trimEnd('/', '\\')?.substringAfterLast('/')?.substringAfterLast('\\')
        "web_search", "deepseek_web_search" -> args.opt("query") as? String
        else -> null
    }?.take(96)?.substringBefore('\n')?.takeIf { it.isNotBlank() }
}

private val ToolState.tint: Color @Composable get() = when {
    alert -> Ledger.red
    this == ToolState.Waiting -> Ledger.accent
    else -> Ledger.muted
}

@Composable
private fun ToolBubble(calls: List<ToolUse>, live: Boolean) {
    val first = calls.first()
    val many = calls.size > 1
    val states = remember(calls, live) { calls.map { it.state(live) } }
    var open by rememberSaveable(first.round) { mutableStateOf(false) }
    var selected by remember(first.round) { mutableIntStateOf(-1) }
    var limit by remember(first.round) { mutableIntStateOf(6) }
    val summary = remember(calls) {
        calls.groupingBy { it.title }.eachCount().entries.joinToString("、") { (name, n) ->
            if (n > 1) "$name × $n" else name
        }
    }
    val problem = states.count { it.alert }
    val waiting = states.count { it == ToolState.Waiting }
    val status = when {
        !many -> states.first().label
        waiting > 0 -> "已返回 ${calls.size - waiting - problem}/${calls.size}"
        problem == 0 -> "全部返回"
        problem == 1 -> "1 项" + states.first { it.alert }.label
        else -> "$problem 项异常"
    }
    val shape = RoundedCornerShape(12.dp)
    val angle by animateFloatAsState(if (open) 90f else 0f, tween(150), label = "工具展开")
    Column(Modifier.fillMaxWidth().clip(shape).background(Ledger.panel).border(1.dp, Ledger.rule, shape)) {
        Column(Modifier.fillMaxWidth().clickable(role = Role.Button,
            onClickLabel = if (!many) "查看工具详情" else if (open) "收起工具调用" else "展开工具调用") {
            if (many) open = !open else selected = 0
        }.semantics { if (many) stateDescription = if (open) "已展开" else "已收起" }
            .heightIn(min = 50.dp).padding(horizontal = 11.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.Center) {
            val tall = androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.3f
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Glyph(R.drawable.ic_wrench, Ledger.accent, 17)
                Spacer(Modifier.width(8.dp))
                BasicText(if (many) "${calls.size} 项工具调用" else first.title, Modifier.weight(1f),
                    style = Ledger.action.copy(color = Ledger.ink, fontWeight = FontWeight.SemiBold),
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (!tall) BasicText(status, Modifier.widthIn(max = 96.dp).padding(start = 5.dp),
                    if (problem > 0) Ledger.error else Ledger.note)
                Box(Modifier.rotate(angle)) { Glyph(R.drawable.ic_chevron_right, size = 16) }
            }
            if (tall) BasicText(status, Modifier.padding(start = 25.dp, top = 3.dp),
                if (problem > 0) Ledger.error else Ledger.note)
            if (many && !open) Line(summary, Ledger.note, Modifier.padding(start = 25.dp, top = 3.dp))
        }
        AnimatedVisibility(open, enter = expandVertically(tween(170), expandFrom = Alignment.Top) + fadeIn(tween(120)),
            exit = shrinkVertically(tween(130), shrinkTowards = Alignment.Top) + fadeOut(tween(90))) {
            Column {
                Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp).height(1.dp).background(Ledger.rule))
                val count = minOf(calls.size, limit)
                repeat(count) { index ->
                    ToolLine(calls[index], states[index], index, count) { selected = index }
                }
                if (count < calls.size) LedgerButton("再显示 ${minOf(10, calls.size - count)} 项") { limit += 10 }
            }
        }
    }
    calls.getOrNull(selected)?.let { call ->
        ToolDialog(call, states[selected], selected + 1, calls.size) { selected = -1 }
    }
}

@Composable
private fun ToolLine(call: ToolUse, state: ToolState, index: Int, total: Int, inspect: () -> Unit) {
    val hint = remember(call) { call.hint() }
    val tint = state.tint
    val rule = Ledger.rule
    Row(Modifier.fillMaxWidth().clickable(onClickLabel = "查看第 ${index + 1} 项详情", role = Role.Button, onClick = inspect)
        .heightIn(min = 50.dp).drawBehind {
            val origin = Offset(19.5.dp.toPx(), size.height / 2)
            val radius = 5.dp.toPx()
            val width = 1.5.dp.toPx()
            if (index > 0) drawLine(rule, origin.copy(y = 0f), origin.copy(y = origin.y - radius), width)
            if (index + 1 < total) drawLine(rule, origin.copy(y = origin.y + radius), origin.copy(y = size.height), width)
            drawCircle(tint, radius, origin, style = Stroke(width))
            if (state == ToolState.Returned) {
                val corner = origin + Offset(-.5f.dp.toPx(), 1.6f.dp.toPx())
                drawLine(tint, origin + Offset(-2.4f.dp.toPx(), 0f), corner, width, StrokeCap.Round)
                drawLine(tint, corner, origin + Offset(2.2f.dp.toPx(), -1.6f.dp.toPx()), width, StrokeCap.Round)
            } else drawCircle(tint, 1.6.dp.toPx(), origin)
        }.padding(start = 36.dp, end = 11.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Line(call.title, Ledger.label.copy(color = Ledger.ink))
            hint?.let { Line(it, Ledger.note) }
        }
        BasicText(state.label, Modifier.padding(start = 6.dp), Ledger.note.copy(color = tint))
        Glyph(R.drawable.ic_chevron_right, size = 16)
    }
}

/** Long responses remain plain selectable text. Only visible chunks are measured. */
@Composable
private fun ToolDialog(call: ToolUse, state: ToolState, index: Int, count: Int, dismiss: () -> Unit) {
    Dialog(dismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.safeDrawingPadding().padding(horizontal = 12.dp, vertical = 16.dp)
            .widthIn(max = 560.dp).fillMaxWidth().heightIn(max = 680.dp)
            .clip(RoundedCornerShape(20.dp)).background(Ledger.paper).padding(horizontal = 18.dp)) {
            Row(Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Line(call.title, Ledger.section.copy(color = Ledger.ink))
                    BasicText(if (count > 1) "第 $index / $count 项 · ${state.label}" else state.label,
                        style = Ledger.note.copy(color = state.tint))
                }
                IconAction(R.drawable.ic_x, "关闭工具详情", action = dismiss)
            }
            Box(Modifier.padding(top = 10.dp).fillMaxWidth().height(1.dp).background(Ledger.rule))
            LazyColumn(Modifier.weight(1f, fill = false), contentPadding = PaddingValues(bottom = 18.dp)) {
                item {
                    SelectionContainer {
                        BasicText(call.name, Modifier.fillMaxWidth().padding(top = 10.dp),
                            style = Ledger.note.copy(fontFamily = FontFamily.Monospace))
                    }
                }
                payload("调用参数", call.arguments, "没有参数")
                when (state) {
                    ToolState.Ambiguous -> item { LedgerNote("调用标识缺失或重复，无法确认对应的结果。") }
                    ToolState.Unfinished -> item { LedgerNote("此轮已结束，没有收到这项调用的结果。") }
                    ToolState.Waiting -> item { LedgerNote("正在等待工具返回结果。") }
                    else -> payload("返回结果", call.result.orEmpty(), "结果为空")
                }
            }
        }
    }
}

private fun LazyListScope.payload(title: String, raw: String, empty: String) {
    item {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicText(title, Modifier.weight(1f), Ledger.label.copy(color = Ledger.ink))
            if (raw.length in 1..65_536) {
                var copied by remember { mutableStateOf(false) }
                val clipboard = LocalClipboardManager.current
                LaunchedEffect(copied) { if (copied) { delay(1_600); copied = false } }
                BasicText(if (copied) "已复制" else "复制", Modifier.clickable(role = Role.Button, onClickLabel = "复制$title") {
                    clipboard.setText(AnnotatedString(raw))
                    copied = true
                }.padding(12.dp, 14.dp), Ledger.action)
            }
        }
    }
    if (raw.isBlank()) item { LedgerNote(empty) }
    else {
        val formatted = if (title == "调用参数" && raw.length <= 8192 && receipt(raw) != null)
            CardProcess.formatted(raw) else raw
        val ends = toolChunkEnds(formatted)
        items(ends.size) { i ->
            val start = ends.getOrNull(i - 1) ?: 0
            val last = i == ends.lastIndex
            val top = if (i == 0) 10.dp else 0.dp
            val bottom = if (last) 10.dp else 0.dp
            SelectionContainer {
                BasicText(formatted.substring(start, ends[i]), Modifier.fillMaxWidth()
                    .background(Ledger.field, RoundedCornerShape(top, top, bottom, bottom))
                    .padding(12.dp, top, 12.dp, bottom), Ledger.note.copy(color = Ledger.ink, fontFamily = FontFamily.Monospace))
            }
        }
    }
}

internal fun toolChunkEnds(text: String): List<Int> = buildList {
    var start = 0
    while (start < text.length) {
        var end = (start + 1536).coerceAtMost(text.length)
        if (end != text.length) {
            val newline = text.substring(end - 256, end).lastIndexOf('\n')
            if (newline >= 0) end = end - 256 + newline + 1
            else if (text[end - 1].isHighSurrogate()) end--
        }
        add(end)
        start = end
    }
}
