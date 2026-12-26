package com.simpletavern.app.stage.pages

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.ui.*
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.data.BookListing
import com.simpletavern.core.model.*
import kotlinx.coroutines.*

private data class BookForm(val start: WorldBook?)

internal fun bookProblem(error: Exception): String = when (error) {
    is StError.Conflict, is StError.Validation -> error.message?.takeIf { it.any { c -> c.code > 127 } }
        ?: DataWords.readable(error)
    is android.database.sqlite.SQLiteBlobTooBigException -> "本机无法读取这本书的全部内容。请尝试分为几本较小的书。"
    else -> DataWords.readable(error)
}

@Composable
internal fun BookSearch(value: String, placeholder: String, onChange: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().background(Ledger.field, RoundedCornerShape(12.dp)).padding(start = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Glyph(R.drawable.ic_search, size = 18)
        QueryField(value, placeholder, false, onChange, Modifier.weight(1f))
        if (value.isNotEmpty()) IconAction(R.drawable.ic_x, "清空搜索") { onChange("") }
    }
}

/** Keep a path back to search and settings even after moving an entry hundreds of rows. */
@Composable
internal fun BookRows(
    modifier: Modifier, state: LazyListState = rememberLazyListState(), gap: Int = 6,
    content: LazyListScope.() -> Unit,
) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val away by remember(state) { derivedStateOf { state.firstVisibleItemIndex > 1 } }
    Box(modifier.fillMaxWidth()) {
        LazyColumn(Modifier.fillMaxSize(), state = state,
            contentPadding = PaddingValues(bottom = 68.dp),
            verticalArrangement = Arrangement.spacedBy(gap.dp), content = content)
        AnimatedVisibility(away, Modifier.align(Alignment.BottomEnd), enter = fadeIn(tween(140)), exit = fadeOut(tween(100))) {
            Box(Modifier.padding(6.dp).background(Ledger.field, RoundedCornerShape(24.dp)).rotate(180f)) {
                IconAction(R.drawable.ic_arrow_down, "返回列表顶部", color = Ledger.accent) {
                    focus.clearFocus()
                    // Jump directly even across thousands of entries. The shortcut itself fades out.
                    scope.launch { state.scrollToItem(0) }
                }
            }
        }
    }
}

@Composable
fun WorldBookLibraryPage(core: SimpleTavernCore, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var refresh by remember { mutableIntStateOf(0) }
    var books by remember { mutableStateOf<List<BookListing>?>(null) }
    var depth by remember { mutableStateOf<Int?>(null) }
    var editing by remember { mutableStateOf<BookForm?>(null) }
    var setting by remember { mutableStateOf<Int?>(null) }
    var query by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scroll = rememberLazyListState()
    // The opening query reads metadata only. Keep counts for visited rows, never retain a library of bodies.
    val counts = remember(refresh) { mutableStateMapOf<String, Int>() }
    LaunchedEffect(refresh) {
        try {
            books = withContext(Dispatchers.IO) { core.listBookBindings() }
            depth = core.worldBookScanDepth()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = bookProblem(e) }
    }

    fun work(action: suspend () -> Unit) {
        if (busy) return
        focus.clearFocus()
        error = null
        notice = null
        busy = true
        scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = bookProblem(e) }
            finally { busy = false }
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        work {
            val result = withContext(Dispatchers.IO) {
                core.importWorldBook(uri, uri.lastPathSegment?.substringAfterLast('/') ?: "世界书.json")
            }
            val book = result.worldBook
            query = ""
            notice = "已导入「${book.name}」共 ${book.entries.size} 条，尚未挂载。" +
                if (result.warnings.isEmpty()) "" else "部分插入位置不支持，已使用默认位置。"
            refresh++
            scroll.scrollToItem(0)
        }
    }
    val form = editing
    if (form != null) {
        BookEditorPage(core, form.start) { editing = null; refresh++ }
        return
    }
    val current = setting
    if (current != null) {
        DefaultScanDepth(core, current) { committed ->
            // Publish the committed value in the same frame that restores the library.
            // Saving one preference does not invalidate the book list or visible counts.
            if (committed != null) depth = committed else refresh++
            setting = null
        }
        return
    }

    val rows = remember(books, query) { books.orEmpty().filter { it.name.contains(query.trim(), ignoreCase = true) } }
    LaunchedEffect(query) { if (scroll.firstVisibleItemIndex > 0) scroll.scrollToItem(0) }
    LedgerPage("世界书", if (busy) "正在处理…" else books?.let { "共 ${it.size} 本" },
        { if (!busy) onClose() }, scrollContent = false) {
        BookSearch(query, "搜索书名") { query = it }
        BookRows(Modifier.weight(1f), scroll) {
            item("controls") {
                Column {
                    LedgerButtons {
                        LedgerButton("新建世界书", enabled = !busy, selected = true) {
                            focus.clearFocus()
                            notice = null
                            editing = BookForm(null)
                        }
                        LedgerButton("导入 JSON", enabled = !busy) {
                            focus.clearFocus()
                            pick.launch(arrayOf("application/json", "text/plain", "*/*"))
                        }
                    }
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp))
                        .clickable(role = Role.Button, enabled = !busy && depth != null) {
                            focus.clearFocus()
                            setting = depth
                        }.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Line("默认扫描深度", Ledger.body, Modifier.weight(1f))
                        Line(depth?.let { if (it == 0) "常驻" else "最近 $it 条" } ?: "读取中", Ledger.action)
                        Glyph(R.drawable.ic_chevron_right, size = 16)
                    }
                    notice?.let { LedgerNote(it) }
                    error?.let { message ->
                        BasicText(message, style = Ledger.error)
                        LedgerButton("重新读取") { error = null; refresh++ }
                    }
                    if (rows.isEmpty() && error == null) LedgerNote(when {
                        books == null -> "正在读取书库…"
                        query.isNotBlank() -> "没有匹配的世界书。"
                        else -> "新建一本书，或导入 SimpleTavern、SillyTavern 的世界书 JSON。保存后可在角色卡或会话设置中挂载。"
                    })
                }
            }
            items(rows, key = { "book:" + it.id }) { book ->
                val count = counts[book.id]
                if (count == null) LaunchedEffect(book.id, refresh) {
                    delay(120) // Do not fetch bodies while flinging past a long list.
                    try {
                        counts[book.id] = withContext(Dispatchers.IO) { core.getWorldBook(book.id).entries.size }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { counts[book.id] = -1 }
                }
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Ledger.panel)
                    .clickable(enabled = !busy, role = Role.Button) {
                        work { editing = BookForm(withContext(Dispatchers.IO) { core.getWorldBook(book.id) }) }
                    }.padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.size(38.dp).background(if (book.globalActive) Ledger.highlight else Ledger.field,
                        RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
                        Glyph(R.drawable.ic_book, if (book.globalActive) Ledger.accent else Ledger.muted)
                    }
                    Column(Modifier.weight(1f)) {
                        Line(book.name.ifBlank { "未命名世界书" }, Ledger.body.copy(fontWeight = FontWeight.SemiBold))
                        val status = when {
                            book.globalActive && book.sourceNamespace != null -> "同来源全局"
                            book.globalActive -> "全局"
                            book.sourceNamespace != null -> "来源书库"
                            else -> "按需挂载"
                        }
                        val size = when (count) { null -> ""; -1 -> " · 条目读取失败"; else -> " · $count 条" }
                        Line(status + size, if (book.globalActive) Ledger.note.copy(color = Ledger.accent) else Ledger.note)
                    }
                    Glyph(R.drawable.ic_chevron_right, size = 16)
                }
            }
        }
    }
}

@Composable
private fun DefaultScanDepth(core: SimpleTavernCore, previous: Int, close: (Int?) -> Unit) {
    var text by remember { mutableStateOf(previous.toString()) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LedgerPage("默认扫描深度", "本机世界书", { if (!busy) close(null) }, dirty = !busy && text != previous.toString(),
        onSave = {
            val value = text.toIntOrNull()
            if (value == null || value !in 0..500) error = "请输入 0 到 500 之间的整数"
            else if (!busy) {
                busy = true
                scope.launch {
                    try {
                        core.saveWorldBookScanDepth(previous, value)
                        close(value)
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = bookProblem(e); busy = false }
                }
            }
        }) {
        LedgerField("回看消息条数", text, { text = it; error = null }, singleLine = true, numeric = true)
        error?.let { BasicText(it, style = Ledger.error) }
        LedgerNote("默认回看最近 2 条消息。条目可单独设置，其次采用会话对这本书的设置。导入会话沿用来源设置。")
        if (text.toIntOrNull() == 0) BasicText("设为 0 后，沿用默认深度的已启用条目无需命中关键词就会生效，可能增加用量。",
            Modifier.padding(vertical = 8.dp), style = Ledger.body)
        LedgerButtons { LedgerButton("恢复默认值") { text = "2"; error = null } }
    }
}
