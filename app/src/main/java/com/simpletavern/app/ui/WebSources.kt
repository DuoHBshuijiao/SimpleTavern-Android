package com.simpletavern.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.stage.session.*
import kotlinx.coroutines.*

internal fun openWebAddress(context: Context, url: String): Boolean {
    val address = webAddress(url) ?: return false
    val uri = Uri.parse(address.toASCIIString())
    if (!uri.host.equals(address.host, ignoreCase = true)) return false
    return try {
        context.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
        true
    } catch (_: android.content.ActivityNotFoundException) { false }
    catch (_: SecurityException) { false }
}

@Composable
internal fun WebSources(steps: List<SearchStep>) {
    if (steps.isEmpty()) return
    key(steps) { SourcesChip(steps) }
}

@Composable
private fun SourcesChip(steps: List<SearchStep>) {
    val data by produceState<WebReferences?>(null) {
        value = withContext(Dispatchers.Default) { collectWebReferences(steps) }
    }
    var showing by remember { mutableStateOf(false) }
    val result = data ?: return
    val count = result.links.size
    val title = if (count > 0) "$count 个来源" else "联网记录"
    Row(Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp))
        .clickable(role = Role.Button, onClickLabel = "查看搜索来源") { showing = true }
        .padding(horizontal = 5.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Glyph(R.drawable.ic_globe, Ledger.accent, 17)
        BasicText(title, style = Ledger.action)
        result.links.firstOrNull()?.let {
            Line(it.host, Ledger.note, Modifier.weight(1f, fill = false))
        }
        Glyph(R.drawable.ic_chevron_right, Ledger.accent, 15)
    }
    if (showing) SourcesDialog(result) { showing = false }
}

@Composable
private fun SourcesDialog(data: WebReferences, close: () -> Unit) {
    var selected by remember { mutableIntStateOf(-1) }
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.safeDrawingPadding().padding(horizontal = 12.dp, vertical = 16.dp)
            .widthIn(max = 560.dp).fillMaxWidth().heightIn(max = 680.dp)
            .clip(RoundedCornerShape(20.dp)).background(Ledger.paper).padding(horizontal = 18.dp)) {
            Row(Modifier.padding(top = 10.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                BasicText("搜索来源", Modifier.weight(1f), Ledger.title)
                IconAction(R.drawable.ic_x, "关闭搜索来源", action = close)
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(Ledger.rule))
            LazyColumn(Modifier.weight(1f, fill = false), contentPadding = PaddingValues(bottom = 16.dp)) {
                if (data.queries.isNotEmpty()) item {
                    var reveal by remember { mutableStateOf(false) }
                    LedgerRow("搜索词 · ${data.queries.size}", if (reveal) data.queries.joinToString("\n") else
                        data.queries.first().take(80), picked = reveal) { reveal = !reveal }
                }
                if (data.incomplete) item { LedgerNote("部分记录已截断或无法安全显示。") }
                if (data.links.isEmpty()) item { LedgerNote("这次查询没有可打开的来源链接。") }
                itemsIndexed(data.links, key = { _, link -> link.url }) { index, link ->
                    SourceRow(link, index, selected == index) { selected = if (selected == index) -1 else index }
                }
            }
        }
    }
}

@Composable
private fun SourceRow(link: WebReference, index: Int, expanded: Boolean, toggle: () -> Unit) {
    val accent = Ledger.accent
    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).clip(RoundedCornerShape(10.dp))
        .clickable(role = Role.Button, onClickLabel = if (expanded) "收起来源" else "查看来源") { toggle() }
        .padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        BasicText((index + 1).toString(), Modifier.widthIn(min = 22.dp), style = Ledger.action)
        Column(Modifier.weight(1f)) {
            BasicText(link.title, style = Ledger.body, maxLines = if (expanded) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis)
            Line(link.host, Ledger.note, Modifier.padding(top = 4.dp))
        }
        Glyph(if (expanded) R.drawable.ic_chevron_down else R.drawable.ic_chevron_right, accent, 16)
    }
    AnimatedVisibility(expanded, enter = expandVertically(tween(180)) + fadeIn(tween(120)),
        exit = shrinkVertically(tween(140)) + fadeOut(tween(100))) {
        Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
            if (link.citations.isNotEmpty() || link.detail.isNotBlank()) {
                SelectionContainer {
                    Column(Modifier.fillMaxWidth().background(Ledger.field, RoundedCornerShape(10.dp)).padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (link.detail.isNotBlank()) BasicText(link.detail, style = Ledger.body)
                        if (link.citations.isNotEmpty()) {
                            BasicText("对应引文", style = Ledger.action)
                            link.citations.forEach { BasicText(it, style = Ledger.body) }
                        }
                    }
                }
            }
            SelectionContainer { BasicText(link.url, Modifier.padding(vertical = 10.dp), Ledger.note) }
            val clipboard = LocalClipboardManager.current
            val context = LocalContext.current
            var copied by remember { mutableStateOf(false) }
            var failed by remember { mutableStateOf(false) }
            LaunchedEffect(copied) { if (copied) { delay(1_600); copied = false } }
            LedgerButtons {
                LedgerButton("打开网页", selected = true) { failed = !openWebAddress(context, link.url) }
                LedgerButton(if (copied) "已复制" else "复制链接") {
                    clipboard.setText(AnnotatedString(link.url))
                    copied = true
                }
            }
            if (failed) BasicText("无法打开网页，可复制链接。", style = Ledger.error)
        }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(Ledger.rule))
}
