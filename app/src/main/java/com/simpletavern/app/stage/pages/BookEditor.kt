@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.simpletavern.app.stage.pages

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.ui.*
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.api.WorldBookDeletion
import com.simpletavern.core.memory.ContextTokens
import com.simpletavern.core.memory.WorldBookMatcher
import com.simpletavern.core.model.*
import kotlinx.coroutines.*
import java.util.UUID

private fun freshId() = UUID.randomUUID().toString()
private val WorldBookEntry.label get() = title.ifBlank { regex.ifBlank { "未命名条目" } }.take(100)
private data class EntryLine(val entry: WorldBookEntry, val index: Int)

private fun freshBook() = WorldBook(freshId(), "", createdAt = "", updatedAt = "")

/** Only the book's Save action commits to Room. Nested forms edit a local copy. */
@Composable
internal fun BookEditorPage(core: SimpleTavernCore, start: WorldBook?, onClose: () -> Unit) {
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val holder = rememberSaveableStateHolder()
    val scroll = rememberLazyListState()
    val initial = remember(start) { start?.copy(entries = start.entries.sortedBy { it.orderIndex }) ?: freshBook() }
    var draft by remember(initial) { mutableStateOf(initial) }
    var editing by remember { mutableStateOf<WorldBookEntry?>(null) }
    var preview by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<WorldBookDeletion?>(null) }
    var expanded by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var conflict by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var reveal by remember { mutableStateOf<String?>(null) }
    var move by remember { mutableStateOf<WorldBookEntry?>(null) }

    fun work(action: suspend () -> Unit) {
        if (busy) return
        focus.clearFocus()
        busy = true
        error = null
        scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                error = bookProblem(e)
                conflict = e is StError.Conflict
            } finally { busy = false }
        }
    }
    fun save(copy: Boolean = false) {
        val current = draft
        if (current.name.isBlank()) {
            error = "请填写世界书名称"
            scope.launch { scroll.scrollToItem(0) }
            return
        }
        work {
            val target = if (!copy) current else freshBook().copy(name = "${current.name.trim()}（副本）",
                entries = current.entries.map { it.copy(id = freshId()) })
            core.commitWorldBook(if (copy) null else start, target)
            onClose()
        }
    }
    fun changeEntries(entries: List<WorldBookEntry>) {
        draft = draft.copy(entries = entries)
        error = null
    }
    fun moveEntry(entry: WorldBookEntry, target: Int) {
        val from = draft.entries.indexOfFirst { it.id == entry.id }
        if (from == -1 || target !in draft.entries.indices || from == target) return
        changeEntries(draft.entries.toMutableList().apply { add(target, removeAt(from)) })
        expanded = entry.id
        reveal = entry.id
    }
    val removal = deleting
    if (removal != null) {
        DeleteBookPage(removal, busy, error, onCancel = { deleting = null; error = null; conflict = false },
            confirm = {
                work {
                    core.deleteWorldBook(removal)
                    onClose()
                }
            })
        return
    }
    val item = editing
    if (item != null) {
        EntryEditor(core, draft, item, close = { editing = null }) { changed ->
            val index = draft.entries.indexOfFirst { it.id == item.id }
            changeEntries(if (index == -1) draft.entries + changed else
                draft.entries.toMutableList().apply { set(index, changed) })
            editing = null
            expanded = changed.id
            reveal = changed.id
        }
        return
    }
    if (preview) {
        WorldBookPreview(core, listOf(draft.copy(entries = draft.entries.mapIndexed { i, e -> e.copy(orderIndex = i) }))) {
            preview = false
        }
        return
    }
    val moving = move
    if (moving != null) {
        val index = draft.entries.indexOfFirst { it.id == moving.id }
        var input by remember(moving.id) { mutableStateOf((index + 1).toString()) }
        val target = input.toIntOrNull()
        LedgerPage("移动条目", moving.label, { move = null }) {
            LedgerField("移到第几条", input, { input = it }, singleLine = true, numeric = true)
            LedgerNote("当前为第 ${index + 1} 条，可移到 1 至 ${draft.entries.size}。")
            LedgerButtons {
                LedgerButton("移动", enabled = target != null && target in 1..draft.entries.size, selected = true) {
                    query = ""
                    moveEntry(moving, checkNotNull(target) - 1)
                    move = null
                }
                LedgerButton("取消") { move = null }
            }
        }
        return
    }

    val dirty = draft != initial
    val entries = draft.entries
    val term = query.trim()
    // The unfiltered list only allocates rows for items Compose actually requests. In
    // particular, do not empty the list for a frame after closing a preview or editor.
    val ordered = remember(entries) {
        object : AbstractList<EntryLine>() {
            override val size = entries.size
            override fun get(index: Int) = EntryLine(entries[index], index)
        }
    }
    val matches: List<EntryLine>? = if (term.isEmpty()) ordered else key(entries, term) {
        produceState<List<EntryLine>?>(null) {
            delay(100)
            value = withContext(Dispatchers.Default) {
                entries.mapIndexedNotNull { index, entry ->
                    ensureActive()
                    if (entry.title.contains(term, true) || entry.regex.contains(term, true) ||
                        entry.content.contains(term, true)) EntryLine(entry, index) else null
                }
            }
        }.value
    }
    LaunchedEffect(reveal, matches, entries) {
        if (reveal == null || matches == null) return@LaunchedEffect
        val position = matches.indexOfFirst { it.entry.id == reveal }
        if (position == -1 && term.isNotEmpty()) { query = ""; return@LaunchedEffect }
        if (position >= 0 && scroll.layoutInfo.visibleItemsInfo.none { it.key == "entry:" + reveal }) {
            scroll.scrollToItem(position + 1)
        }
        reveal = null
    }
    holder.SaveableStateProvider("book") {
        LedgerPage(if (start == null) "新建世界书" else "编辑世界书",
            if (busy) "正在处理…" else "${entries.size} 条" + if (dirty) " · 尚未保存" else "",
            { if (!busy) onClose() }, dirty = dirty && !busy, onSave = { save() }, scrollContent = false) {
            error?.let { message ->
                BasicText(message, Modifier.padding(bottom = 6.dp), style = Ledger.error, maxLines = 3)
                if (conflict) LedgerButtons {
                    LedgerButton("另存副本", enabled = !busy) { save(copy = true) }
                    LedgerNote("副本不自动挂载。")
                }
            }
            BookRows(Modifier.fillMaxSize(), scroll) {
                item("settings") {
                    Column {
                        LedgerField("世界书名称", draft.name, { if (!busy) { draft = draft.copy(name = it); error = null } },
                            singleLine = true, hint = "例如，北岸电台")
                        Spacer(Modifier.height(8.dp))
                        val scopeLabel = if (draft.sourceNamespace == null) "所有未排除本书的会话" else "同来源且未排除本书的会话"
                        LedgerRow("全局启用", if (draft.globalActive) "已开启 · $scopeLabel" else "已关闭 · 可在角色或会话中单独挂载",
                            draft.globalActive) { if (!busy) draft = draft.copy(globalActive = !draft.globalActive) }
                        LedgerButtons {
                            LedgerButton("新建条目", selected = true, enabled = !busy) {
                                focus.clearFocus()
                                editing = WorldBookEntry(freshId(), orderIndex = entries.size)
                            }
                            LedgerButton("整书试匹配", enabled = entries.isNotEmpty() && !busy) {
                                focus.clearFocus()
                                preview = true
                            }
                        }
                        if (entries.isNotEmpty()) BookSearch(query, "搜索标题、正则或正文") { query = it }
                        if (entries.isEmpty()) LedgerNote("可以先保存空书，也可以添加第一条设定。")
                        else if (matches == null) LedgerNote("正在查找…")
                        else if (matches.isEmpty()) LedgerNote("没有匹配的条目。")
                        else if (term.isNotEmpty()) LedgerNote("找到 ${matches.size} 条，保留原书序号。")
                    }
                }
                items(matches.orEmpty(), key = { "entry:" + it.entry.id }) { (entry, index) ->
                    BookEntryRow(entry, index, entries.size, expanded == entry.id, busy, term.isNotEmpty(),
                        modifier = Modifier.animateItem(placementSpec = tween(175)),
                        expand = {
                            focus.clearFocus()
                            expanded = if (expanded == entry.id) null else entry.id
                        },
                        edit = { focus.clearFocus(); editing = entry },
                        enable = {
                            changeEntries(entries.map { if (it.id == entry.id) it.copy(enabled = !it.enabled) else it })
                        },
                        shift = { moveEntry(entry, index + it) },
                        moveTo = { focus.clearFocus(); move = entry },
                        copy = {
                            val copy = entry.copy(id = freshId(), title = "${entry.title}（副本）", orderIndex = entries.size)
                            changeEntries(entries + copy)
                            expanded = copy.id
                            reveal = copy.id
                        },
                        remove = { changeEntries(entries.filterNot { it.id == entry.id }); expanded = null })
                }
                if (start != null) item("delete") {
                    LedgerButtons {
                        LedgerButton("删除世界书", danger = true, enabled = !busy) {
                            work { deleting = withContext(Dispatchers.IO) { core.previewWorldBookDeletion(start) } }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BookEntryRow(
    entry: WorldBookEntry, index: Int, size: Int, open: Boolean, busy: Boolean, filtered: Boolean,
    modifier: Modifier, expand: () -> Unit, edit: () -> Unit, enable: () -> Unit, shift: (Int) -> Unit,
    moveTo: () -> Unit, copy: () -> Unit, remove: () -> Unit,
) {
    var removing by remember(open) { mutableStateOf(false) }
    val tone by animateColorAsState(if (open) Ledger.highlight else Ledger.panel, tween(140), label = "查看条目")
    val tokens by produceState<Int?>(null, entry.content) {
        value = withContext(Dispatchers.Default) { ContextTokens.text(entry.content) }
    }
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(tone)) {
        Row(Modifier.fillMaxWidth().combinedClickable(enabled = !busy, role = Role.Button,
            onClickLabel = if (open) "收起条目" else "查看条目", onClick = expand, onLongClickLabel = "编辑条目", onLongClick = edit)
            .padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            BasicText("${index + 1}", style = Ledger.label.copy(color = if (entry.enabled) Ledger.accent else Ledger.muted))
            Column(Modifier.weight(1f)) {
                Line(entry.label, Ledger.body.copy(fontWeight = FontWeight.SemiBold,
                    color = if (entry.enabled) Ledger.ink else Ledger.muted))
                val mode = when {
                    !entry.enabled -> "已停用"
                    entry.constantActive -> "常驻"
                    entry.regex.isBlank() -> "未设关键词"
                    else -> "按关键词"
                }
                Line(mode + (tokens?.let { " · 正文约 $it token" } ?: ""), Ledger.note)
            }
            Glyph(if (open) R.drawable.ic_chevron_down else R.drawable.ic_chevron_right, size = 16)
        }
        AnimatedVisibility(open, enter = expandVertically(tween(155)) + fadeIn(tween(130)),
            exit = shrinkVertically(tween(130)) + fadeOut(tween(100))) {
            Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 6.dp)) {
                if (entry.regex.isNotBlank()) Line(entry.regex.take(250), Ledger.label.copy(color = Ledger.accent))
                BasicText(entry.content.take(800).ifBlank { "暂无正文" }, Modifier.padding(vertical = 6.dp),
                    style = Ledger.body, maxLines = 6, overflow = TextOverflow.Ellipsis)
                if (removing) {
                    LedgerConfirm("从草稿移除「${entry.label}」？保存整本书后生效。", "确认移除",
                        onYes = { if (!busy) remove() }, onNo = { removing = false })
                } else {
                    LedgerButtons {
                        LedgerButton("编辑", enabled = !busy, selected = true, onClick = edit)
                        LedgerButton(if (entry.enabled) "停用" else "启用", enabled = !busy, onClick = enable)
                        LedgerButton("复制", enabled = !busy, onClick = copy)
                        if (size > 1) {
                            if (!filtered) {
                                LedgerButton("上移", enabled = !busy && index > 0) { shift(-1) }
                                LedgerButton("下移", enabled = !busy && index + 1 < size) { shift(1) }
                            }
                            LedgerButton("移至…", enabled = !busy, onClick = moveTo)
                        }
                        LedgerButton("删除", danger = true, enabled = !busy) { removing = true }
                    }
                }
            }
        }
    }
}

@Composable
private fun DeleteBookPage(
    preview: WorldBookDeletion, busy: Boolean, error: String?, onCancel: () -> Unit, confirm: () -> Unit,
) {
    val book = preview.book
    LedgerPage("删除世界书", book.name, { if (!busy) onCancel() }, scrollContent = false) {
        BasicText("将永久删除 ${book.entries.size} 条设定及其关联。不会改写已经发送的消息。", style = Ledger.body)
        if (error != null) BasicText(error, Modifier.padding(top = 6.dp), style = Ledger.error)
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            item { LedgerSection("关联角色 · ${preview.characters.size}") }
            items(preview.characters, key = { "character:" + it.id }) { LedgerRow(it.name) }
            item { LedgerSection("关联会话 · ${preview.sessions.size}") }
            items(preview.sessions, key = { "chat:" + it.id }) { LedgerRow(it.name, it.reason) }
        }
        LedgerButtons {
            LedgerButton("取消", enabled = !busy, onClick = onCancel)
            LedgerButton("永久删除", danger = true, enabled = !busy && error == null, onClick = confirm)
        }
    }
}

private val bookPositions = linkedMapOf<String?, String>(
    null to "跟随世界书", "before_system_prompt" to "系统提示词之前", "after_system_prompt" to "系统提示词之后",
    "top_of_chat" to "对话开头", "bottom_of_chat" to "对话末尾", "at_depth" to "指定深度",
)
private val bookRoles = mapOf(ChatRole.system to "系统", ChatRole.user to "用户", ChatRole.assistant to "角色")

@Composable
private fun EntryEditor(
    core: SimpleTavernCore, book: WorldBook, original: WorldBookEntry,
    close: () -> Unit, apply: (WorldBookEntry) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val holder = rememberSaveableStateHolder()
    var draft by remember { mutableStateOf(original) }
    var depth by remember { mutableStateOf(original.scanDepth?.toString().orEmpty()) }
    var priority by remember { mutableStateOf(original.priority.toString()) }
    var insert by remember { mutableStateOf(original.injectDepth.toString()) }
    var extra by remember { mutableStateOf(original.position != null || original.scanDepth != null) }
    var full by remember { mutableStateOf(false) }
    var test by remember { mutableStateOf<WorldBookEntry?>(null) }
    var menu by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val dirty = draft != original || depth != original.scanDepth?.toString().orEmpty() ||
        insert != original.injectDepth.toString() || priority != original.priority.toString()

    fun prepare(matching: Boolean) {
        if (busy) return
        focus.clearFocus()
        val problem = when {
            depth.isNotBlank() && (depth.toIntOrNull() ?: -1) !in 0..500 -> "条目扫描深度应留空或填写 0 到 500"
            draft.position == "at_depth" && (insert.toIntOrNull() ?: -1) !in 1..500 &&
                insert != original.injectDepth.toString() -> "插入深度应为 1 到 500"
            draft.position != null && priority.toIntOrNull() == null -> "请填写整数优先级"
            else -> null
        }
        error = problem
        if (problem != null) return
        val current = draft.copy(title = draft.title.trim(), scanDepth = depth.toIntOrNull(),
            priority = priority.toIntOrNull() ?: original.priority, injectDepth = insert.toIntOrNull() ?: original.injectDepth)
        if (matching) { test = current; return }
        busy = true
        scope.launch {
            try {
                val checkRule = current.regex != original.regex || current.position != original.position ||
                    (!original.enabled && current.enabled)
                val invalid = if (!checkRule) null else withContext(Dispatchers.Default) { WorldBookMatcher.validationError(current) }
                if (invalid != null) error = invalid else apply(current)
            } finally { busy = false }
        }
    }
    val target = test
    if (target != null) {
        WorldBookPreview(core, listOf(book.copy(entries = listOf(target))), singleEntry = true) { test = null }
        return
    }
    if (full) {
        FullEditor(draft.label, draft.content, onDone = { draft = draft.copy(content = it); full = false },
            onClose = { full = false }, saveLabel = "写好了")
        return
    }
    holder.SaveableStateProvider("entry") {
        LedgerPage(if (book.entries.any { it.id == original.id }) "编辑条目" else "新建条目",
            error ?: "应用后请保存整本书", { if (!busy) close() }, dirty && !busy,
            onSave = { prepare(false) }, saveLabel = "应用") {
            LedgerField("标题", draft.title, { draft = draft.copy(title = it) }, singleLine = true)
            LedgerField("关键词（正则）", draft.regex, { draft = draft.copy(regex = it); error = null },
                hint = "例如，电台|暗号 或 /radio/iu", singleLine = true)
            LedgerButtons {
                LedgerButton("试匹配", enabled = !busy) { prepare(true) }
                LedgerButton(if (draft.enabled) "已启用" else "已停用", selected = draft.enabled) {
                    draft = draft.copy(enabled = !draft.enabled)
                }
                LedgerButton("常驻", selected = draft.constantActive) { draft = draft.copy(constantActive = !draft.constantActive) }
            }
            if (draft.constantActive && draft.enabled) LedgerNote("常驻条目无需命中关键词。")
            LedgerField("正文", draft.content, { draft = draft.copy(content = it) }, onExpand = {
                focus.clearFocus()
                full = true
            })
            LedgerRow("扫描与插入", bookPositions[draft.position] ?: "保留导入位置", extra) { extra = !extra }
            if (extra) {
                LedgerField("条目扫描深度", depth, { depth = it; error = null }, "留空跟随会话和默认值", singleLine = true, numeric = true)
                LedgerNote("单独设置时，只扫描用户和角色消息。设为 0 时只对空文本匹配。")
                LedgerRow("插入位置", bookPositions[draft.position] ?: draft.position) { focus.clearFocus(); menu = "插入位置" }
                if (draft.position == "at_depth")
                    LedgerField("插入深度", insert, { insert = it; error = null }, singleLine = true, numeric = true)
                if (draft.position != null) {
                    if (draft.position in setOf("at_depth", "top_of_chat", "bottom_of_chat"))
                        LedgerRow("发言方", bookRoles[draft.role]) { focus.clearFocus(); menu = "发言方" }
                    LedgerField("优先级", priority, { priority = it; error = null }, singleLine = true)
                    LedgerNote("同一位置优先放入数值较高的条目。")
                }
            }
        }
    }
    menu?.let { title ->
        OptionMenu(title, items = if (title == "插入位置") bookPositions.map { (position, name) ->
            MenuItem(name) { draft = draft.copy(position = position) }
        } else bookRoles.map { (role, name) ->
            MenuItem(name) { draft = draft.copy(role = role) }
        }) { menu = null }
    }
}
