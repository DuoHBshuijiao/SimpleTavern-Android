package com.simpletavern.app.stage.pages

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.ui.Glyph
import com.simpletavern.app.ui.IconAction
import com.simpletavern.app.ui.Line
import com.simpletavern.core.api.SessionBookDraft
import com.simpletavern.core.api.SessionBookSnapshot
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.data.BookListing
import com.simpletavern.core.model.*
import kotlinx.coroutines.*

internal fun <T> List<T>.moveBook(index: Int, offset: Int): List<T> = toMutableList().apply {
    if (index in indices && index + offset in indices) add(index + offset, removeAt(index))
}

@Composable
internal fun BookOrderRow(
    index: Int, name: String, detail: String, up: Boolean, down: Boolean, move: (Int) -> Unit,
    remove: (() -> Unit)? = null, open: (() -> Unit)? = null,
) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        val action = if (open == null) Modifier else Modifier.clip(RoundedCornerShape(10.dp))
            .clickable(role = Role.Button, onClickLabel = "查看挂载选项", onClick = open)
        Column(Modifier.weight(1f).then(action).heightIn(min = 48.dp).padding(vertical = 8.dp, horizontal = 4.dp)) {
            BasicText("${index + 1}. $name", style = Ledger.body, maxLines = 2, overflow = TextOverflow.Ellipsis)
            BasicText(detail, style = Ledger.note, modifier = Modifier.padding(top = 3.dp))
        }
        if (up) Box(Modifier.rotate(180f)) { IconAction(R.drawable.ic_arrow_down, "上移$name") { move(-1) } }
        if (down) IconAction(R.drawable.ic_arrow_down, "下移$name") { move(1) }
        else if (up) Spacer(Modifier.width(48.dp))
        if (remove != null) IconAction(R.drawable.ic_x, "移除$name", action = remove)
        if (open != null) IconAction(R.drawable.ic_ellipsis, "$name 的挂载选项", action = open)
    }
}

/** Search metadata only; never deserialize all the world-book entries just to choose a title. */
@Composable
internal fun BookPicker(
    books: List<BookListing>, onAdd: (BookListing) -> Unit, onClose: () -> Unit,
    onEdit: ((BookListing) -> Unit)? = null,
) {
    var term by remember { mutableStateOf("") }
    val results = remember(books, term) { books.filter { it.name.contains(term.trim(), ignoreCase = true) } }
    val focus = LocalFocusManager.current
    LaunchedEffect(Unit) { focus.clearFocus() }
    BackHandler(onBack = onClose)
    Box(Modifier.fillMaxSize().background(Ledger.paper)
        .clickable(remember { MutableInteractionSource() }, indication = null) {}, contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 720.dp).fillMaxSize().systemBarsPadding().imePadding()
            .padding(horizontal = 18.dp).pageEntrance()) {
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Line("添加世界书", Ledger.title, Modifier.weight(1f))
                LedgerButton("返回", onClick = onClose)
            }
            LedgerField("搜索书名", term, { term = it }, hint = "输入名称", singleLine = true)
            if (results.isEmpty()) LedgerNote(if (books.isEmpty()) "没有可以添加的世界书。" else "没有匹配的世界书。")
            LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(vertical = 10.dp)) {
                items(results, key = { it.id }) { book ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            LedgerRow(book.name, listOfNotNull("全局".takeIf { book.globalActive },
                                "来自导入".takeIf { book.sourceNamespace != null }, "点按添加").joinToString(" · ")) {
                                onAdd(book)
                            }
                        }
                        if (onEdit != null) LedgerButton("编辑") { onEdit(book) }
                    }
                }
            }
        }
    }
}

/** Editing an inherited book freezes the visible speaker's explicit order for this chat. Global
 * and imported book-side activations stay dynamic until pinned or specifically removed. */
internal class BookPlan(
    val snapshot: SessionBookSnapshot, val draft: SessionBookDraft, ownerId: String?,
) {
    val owner = snapshot.owners.firstOrNull { it.id == ownerId } ?: snapshot.owners.firstOrNull()
    val order = SessionBooks.order(draft.mode, draft.attachments, owner?.attached.orEmpty())
    val active = snapshot.effective(owner?.id, draft)
    private val visibleIds = active.mapTo(mutableSetOf()) { it.id }
    private val ownIds = order.map { it.worldBookId }
    val movable = ownIds.filter { it in visibleIds }
    val more = snapshot.books.filter { it.id !in visibleIds }
    val unknown = ownIds.filter { it !in snapshot.index }
    val custom = draft.mode == "session" || draft.attachments.isNotEmpty()
    private val chat = snapshot.chat
    private val attachments = draft.attachments.asReversed().associateBy { it.worldBookId }

    fun entry(id: String) = attachments[id] ?: WorldBookAttachment(id)

    fun origins(book: BookListing) = listOfNotNull(
        "会话".takeIf { draft.mode != "character" && book.id in attachments },
        "角色".takeIf { draft.mode != "session" && book.id in owner?.attached.orEmpty() },
        "全局".takeIf { book.globalFor(chat) && book.id !in draft.exclusions },
        "书内关联".takeIf { book.linkedTo(chat) && book.id !in draft.removedLinks },
    ).joinToString(" · ")

    fun move(id: String, offset: Int): SessionBookDraft {
        val index = movable.indexOf(id)
        val other = movable.getOrNull(index + offset) ?: return draft
        if (index == -1) return draft
        val from = ownIds.indexOf(id)
        val to = ownIds.indexOf(other)
        return draft.copy(mode = "session", attachments = order.moveBook(from, to - from))
    }

    fun configure(next: WorldBookAttachment): SessionBookDraft {
        val id = next.worldBookId
        val changed = if (id in ownIds) order.map { if (it.worldBookId == id) next else it } else order + next
        return draft.copy(mode = "session", attachments = changed, removedLinks = draft.removedLinks - id)
    }

    fun add(book: BookListing): SessionBookDraft = when {
        book.globalFor(chat) && book.id in draft.exclusions -> draft.copy(exclusions = draft.exclusions - book.id)
        book.id in draft.removedLinks -> draft.copy(removedLinks = draft.removedLinks - book.id)
        else -> configure(entry(book.id))
    }

    fun remove(id: String): SessionBookDraft {
        val book = snapshot.index[id]
        val explicit = id in ownIds
        return draft.copy(
            mode = if (explicit) "session" else draft.mode,
            attachments = if (explicit) order.filterNot { it.worldBookId == id } else draft.attachments,
            exclusions = if (book?.globalFor(chat) == true) (draft.exclusions + id).distinct() else draft.exclusions,
            removedLinks = if (book?.linkedTo(chat) == true) draft.removedLinks + id else draft.removedLinks,
        )
    }
}

private sealed class BookPanel {
    class Edit(val book: WorldBook?) : BookPanel()
    class Try(val books: List<WorldBook>) : BookPanel()
    class Depth(val book: BookListing) : BookPanel()
    data object Add : BookPanel()
}

@Composable
internal fun SessionBookEditor(core: SimpleTavernCore, chatId: String, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val holder = rememberSaveableStateHolder()
    var loaded by remember { mutableStateOf<SessionBookSnapshot?>(null) }
    var draft by remember { mutableStateOf<SessionBookDraft?>(null) }
    var ownerId by remember { mutableStateOf<String?>(null) }
    var defaultDepth by remember { mutableIntStateOf(2) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var panel by remember { mutableStateOf<BookPanel?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var discard by remember { mutableStateOf(false) }
    fun work(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        notice = null
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = DataWords.readable(e) }
            finally { busy = false }
        }
    }
    LaunchedEffect(reload) {
        work {
            val fresh = core.readSessionBooks(chatId)
            defaultDepth = core.worldBookScanDepth(fresh.chat.sourceNamespace)
            val prior = loaded
            val changes = draft
            if (prior == null || changes == null || changes == prior.initial || discard) {
                loaded = fresh
                draft = fresh.initial
            } else {
                // The full book editor writes separately. Keep unsaved ordering and depth when it closes.
                val missing = prior.index.keys - fresh.index.keys
                if (!prior.sameBindings(fresh, missing))
                    throw StError.Conflict("挂载已在别处变化，当前草稿仍保留。")
                loaded = fresh
                draft = changes.without(missing).copy(removedLinks = changes.removedLinks.filterTo(mutableSetOf()) {
                    fresh.index[it]?.linkedTo(fresh.chat) == true
                })
                if (missing.isNotEmpty()) notice = "已移除书库中删除的书，其他挂载修改仍保留。"
            }
            discard = false
        }
    }
    val state = loaded
    val current = draft
    if (state == null || current == null) {
        LedgerPage("会话世界书", null, onClose) {
            LedgerNote(error ?: "正在读取世界书…")
            if (!busy && error != null) LedgerButton("重试") { reload++ }
        }
        return
    }
    val plan = remember(state, current, ownerId) { BookPlan(state, current, ownerId) }
    val dirty = current != state.initial
    fun change(next: SessionBookDraft) {
        if (busy) return
        draft = next
        notice = null
    }
    fun open(book: BookListing) {
        work { panel = BookPanel.Edit(withContext(Dispatchers.IO) { core.getWorldBook(book.id) }) }
    }
    when (val showing = panel) {
        is BookPanel.Edit -> {
            BookEditorPage(core, showing.book) { panel = null; reload++ }
            return
        }
        is BookPanel.Try -> {
            WorldBookPreview(core, showing.books, current.attachments, namespace = state.chat.sourceNamespace) { panel = null }
            return
        }
        is BookPanel.Depth -> {
            DepthEditor(showing.book.name, plan.entry(showing.book.id), defaultDepth, onApply = {
                change(plan.configure(it))
                panel = null
            }, close = { panel = null })
            return
        }
        BookPanel.Add -> {
            BookPicker(plan.more, onAdd = { change(plan.add(it)); panel = null }, onClose = { panel = null },
                onEdit = { panel = null; open(it) })
            return
        }
        null -> Unit
    }
    val save: () -> Unit = {
        work {
            val result = core.saveSessionBooks(state, current)
            loaded = result
            draft = result.initial
            notice = "已保存会话书单。"
        }
    }
    holder.SaveableStateProvider("books") {
        BookList(plan, defaultDepth, busy, dirty, error, notice, onClose, save,
            onRefresh = { discard = true; reload++ },
            chooseOwner = { ownerId = it }, change = { change(it) }, edit = { open(it) },
            show = { panel = it }, preview = {
                work {
                    val books = withContext(Dispatchers.IO) { plan.active.map { core.getWorldBook(it.id) } }
                    panel = BookPanel.Try(books)
                }
            })
    }
    if (busy) Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, indication = null) {})
}

@Composable
private fun BookList(
    plan: BookPlan, defaultDepth: Int, busy: Boolean, dirty: Boolean, error: String?, notice: String?,
    close: () -> Unit, save: () -> Unit, onRefresh: () -> Unit, chooseOwner: (String) -> Unit,
    change: (SessionBookDraft) -> Unit, edit: (BookListing) -> Unit, show: (BookPanel) -> Unit, preview: () -> Unit,
) {
    val snapshot = plan.snapshot
    val draft = plan.draft
    val chat = snapshot.chat
    var selected by remember { mutableStateOf<BookListing?>(null) }
    var selecting by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    val label = when {
        busy -> "正在处理…"
        error != null -> error
        notice != null -> notice
        dirty -> "未保存 · ${plan.active.size} 本参与匹配"
        else -> chat.title
    }
    LedgerPage("会话世界书", label, { if (!busy) close() }, dirty = dirty && !busy, onSave = save, scrollContent = false) {
        BookRows(Modifier.fillMaxSize(), gap = 0) {
            item("setup") {
                Column {
                    if (error != null) {
                        BasicText(error, style = Ledger.error)
                        LedgerButtons { LedgerButton("重新载入") { if (dirty) refreshing = true else onRefresh() } }
                    }
                    when {
                        draft.mode == "session" -> {
                            LedgerRow("会话独立书单", "角色卡上的挂载调整不再影响本会话。")
                            LedgerButtons { LedgerButton("恢复角色继承") { change(draft.copy(mode = "merge", attachments = emptyList())) } }
                        }
                        plan.custom -> {
                            LedgerRow("会话与角色合并", "会话指定的书优先，重复书只匹配一次。")
                            LedgerButtons { LedgerButton("恢复角色继承") { change(draft.copy(mode = "merge", attachments = emptyList())) } }
                        }
                        else -> LedgerRow("继承角色书单", "调整顺序、深度或手动挂卸后，本会话会独立保存书单。")
                    }
                    if (chat.isGroup) {
                        val name = plan.owner?.name ?: "未找到成员"
                        LedgerRow("发言成员 · $name", if (draft.mode == "session") "全群共用当前顺序。" else
                            "点按切换预览。改为独立书单后，全群共用当前成员的书单。") { selecting = true }
                    }
                    LedgerButtons {
                        LedgerButton("添加世界书", enabled = plan.more.isNotEmpty()) { show(BookPanel.Add) }
                        LedgerButton("新建书") { show(BookPanel.Edit(null)) }
                        LedgerButton("试匹配", enabled = plan.active.isNotEmpty(), onClick = preview)
                    }
                    LedgerSection("匹配顺序 · ${plan.active.size} 本")
                    if (plan.active.isEmpty()) LedgerNote("还没有启用世界书。可以在这里新建，或从设置中的书库导入。")
                    else LedgerNote("点按书名设置深度或编辑整书。会话和角色挂载优先，全局及书内关联按书名补在后面。")
                }
            }
            itemsIndexed(plan.active, key = { _, book -> "book:" + book.id }) { i, book ->
                val entry = plan.entry(book.id)
                val scan = entry.scanDepth?.takeIf { it > 0 }?.toString() ?: defaultDepthLabel(defaultDepth)
                val details = plan.origins(book) + "\n扫描 $scan · 插入 ${entry.insertDepth}"
                BookOrderRow(i, book.name, details, i in 1 until plan.movable.size, i < plan.movable.lastIndex,
                    move = { change(plan.move(book.id, it)) }, open = { selected = book })
            }
            item("excluded") {
                Column {
                    plan.unknown.forEach { id ->
                        LedgerRow("无法读取的世界书", "已保留原挂载，点按移除") { change(plan.remove(id)) }
                    }
                    if (draft.exclusions.isNotEmpty()) {
                        LedgerSection("已排除的全局来源")
                        LedgerNote("仅排除全局启用。角色或会话明确挂载的书仍然参与匹配。")
                        draft.exclusions.forEach { id ->
                            LedgerRow(snapshot.index[id]?.name ?: "无法读取的世界书", "点按恢复全局来源") {
                                change(draft.copy(exclusions = draft.exclusions.filterNot { it == id }))
                            }
                        }
                    }
                    if (draft.removedLinks.isNotEmpty()) {
                        LedgerSection("将解除的书内关联")
                        draft.removedLinks.forEach { id ->
                            LedgerRow(snapshot.index[id]?.name ?: "已移除的世界书", "点按恢复本会话关联") {
                                change(draft.copy(removedLinks = draft.removedLinks - id))
                            }
                        }
                    }
                    LedgerNote("试匹配使用当前书单草稿。新建或编辑整书时单独保存，书库变更会影响其他会话。")
                }
            }
        }
    }
    if (refreshing) OptionMenu("放弃当前挂载草稿？", items = listOf(
        MenuItem("重新载入书单", danger = true, action = onRefresh), MenuItem("取消") {}
    ), onDismiss = { refreshing = false })
    else if (selecting) OptionMenu("按发言成员预览", items = snapshot.owners.map { owner ->
        MenuItem(owner.name, "角色挂载 ${owner.attached.size} 本") { chooseOwner(owner.id) }
    } + MenuItem("取消") {}, onDismiss = { selecting = false })
    selected?.let { book ->
        val explicit = book.id in plan.movable
        val global = book.globalFor(chat)
        val excluded = book.id in draft.exclusions
        val linked = book.linkedTo(chat) && book.id !in draft.removedLinks
        OptionMenu(book.name, plan.origins(book), listOfNotNull(
            MenuItem("设置深度", if (!explicit) "修改深度后会加入会话顺序。" else null) { show(BookPanel.Depth(book)) },
            if (!explicit) MenuItem("加入会话顺序", "可与其他会话挂载一起排序。") {
                change(plan.configure(plan.entry(book.id)))
            } else null,
            MenuItem("编辑整书", "编辑内容或全局启用状态，单独保存。") { edit(book) },
            if (global && (explicit || excluded)) MenuItem(if (excluded) "恢复全局来源" else "仅排除全局来源",
                "手动挂载和角色挂载仍会生效。") {
                change(draft.copy(exclusions = if (excluded) draft.exclusions - book.id else draft.exclusions + book.id))
            } else null,
            MenuItem(if (global && !explicit) "在当前会话排除" else "从会话卸下",
                when {
                    global -> "同时排除本会话的全局来源。"
                    linked -> "同时解除书内记录的本会话关联。"
                    else -> "保存后生效，不修改角色卡。"
                }, danger = true) { change(plan.remove(book.id)) },
            MenuItem("取消") {},
        ), onDismiss = { selected = null })
    }
}

private fun defaultDepthLabel(value: Int) = if (value == 0) "默认常驻" else "默认 $value"

@Composable
private fun DepthEditor(
    title: String, start: WorldBookAttachment, defaultDepth: Int, onApply: (WorldBookAttachment) -> Unit, close: () -> Unit,
) {
    val original = start.scanDepth?.takeIf { it > 0 }?.toString().orEmpty()
    var scan by remember { mutableStateOf(original) }
    var insert by remember { mutableStateOf(start.insertDepth.toString()) }
    var issue by remember { mutableStateOf<String?>(null) }
    LedgerPage("设置深度", issue ?: title, close, dirty = scan != original || insert != start.insertDepth.toString(), onSave = {
        val scans = scan.trim().toIntOrNull()
        val depth = insert.trim().toIntOrNull()
        when {
            scan.isNotBlank() && (scans == null || scans !in 1..500) -> issue = "扫描深度应为 1 到 500，或留空。"
            depth == null || depth !in 1..500 -> issue = "插入深度应为 1 到 500。"
            else -> onApply(start.copy(scanDepth = scans, insertDepth = depth))
        }
    }) {
        LedgerNote("保存到当前挂载草稿，返回书单后统一保存。")
        LedgerField("扫描深度", scan, { scan = it; issue = null }, singleLine = true, numeric = true, hint = "留空沿用${defaultDepthLabel(defaultDepth)}")
        LedgerNote("检查最近几条消息。条目自身指定的深度优先。")
        LedgerField("插入深度", insert, { insert = it; issue = null }, singleLine = true, numeric = true)
        LedgerNote("适用于未指定位置的条目。1 表示插入到最后一条消息之前。")
        LedgerButtons { LedgerButton("恢复默认") { scan = ""; insert = "5"; issue = null } }
    }
}
