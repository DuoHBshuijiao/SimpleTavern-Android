package com.simpletavern.app.stage.pages

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.ui.Glyph
import com.simpletavern.app.ui.IconAction
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.ChatRole
import com.simpletavern.core.model.PromptInjection
import com.simpletavern.core.model.QuickMessage
import com.simpletavern.core.model.StError
import kotlinx.coroutines.*
import java.time.Instant
import java.util.UUID

/** Keep the complete, immutable original for the core's conditional save and delete operations. */
private sealed class Snippet(val id: String, val name: String, val body: String) {
    class Message(val data: QuickMessage) : Snippet(data.id, data.name, data.content)
    class Injection(val data: PromptInjection) : Snippet(data.id, data.name, data.content)
    val label get() = name.ifBlank { "未命名" }

    suspend fun delete(core: SimpleTavernCore) {
        when (this) {
            is Message -> core.deleteQuickMessage(id, data)
            is Injection -> core.deletePromptInjection(id, data)
        }
    }
}

private data class Editing(val item: Snippet, val new: Boolean)
private data class SnippetRow(val item: Snippet, val bodyOffset: Int = -1)

private fun newText(injections: Boolean, source: Snippet? = null): Editing {
    val now = Instant.now().toString()
    val id = UUID.randomUUID().toString()
    val name = source?.let { "${it.label}（副本）" }.orEmpty()
    val item = if (injections) {
        val base = (source as? Snippet.Injection)?.data ?: PromptInjection(id, createdAt = now, updatedAt = now)
        Snippet.Injection(base.copy(id = id, name = name, createdAt = now, updatedAt = now))
    } else Snippet.Message(QuickMessage(id, name, source?.body.orEmpty(), now, now))
    return Editing(item, new = true)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TextLibrary(core: SimpleTavernCore, injections: Boolean, onPick: ((String) -> Unit)?, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val focus = LocalFocusManager.current
    val title = if (injections) "提示词注入" else "快捷消息"
    var list by remember { mutableStateOf<List<Snippet>?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var editing by remember { mutableStateOf<Editing?>(null) }
    var options by remember { mutableStateOf<Snippet?>(null) }
    var query by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scroll = rememberLazyListState()

    LaunchedEffect(core, injections, refresh) {
        try {
            list = withContext(Dispatchers.IO) {
                if (injections) core.listPromptInjections().map { Snippet.Injection(it) }
                else core.listQuickMessages().map { Snippet.Message(it) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = DataWords.readable(e)
        }
    }

    // Search full text away from composition. Only visible rows build and highlight their excerpt.
    val keyword = query.trim()
    var matches by remember(list, keyword) {
        mutableStateOf(if (keyword.isEmpty()) list?.map { SnippetRow(it) } else null)
    }
    LaunchedEffect(list, keyword) {
        val rows = list ?: return@LaunchedEffect
        if (keyword.isEmpty()) return@LaunchedEffect
        delay(120)
        matches = withContext(Dispatchers.Default) {
            rows.mapNotNull { row ->
                ensureActive()
                val offset = row.body.indexOf(keyword, ignoreCase = true)
                if (offset >= 0 || row.name.contains(keyword, ignoreCase = true)) SnippetRow(row, offset) else null
            }
        }
    }
    LaunchedEffect(keyword) { scroll.scrollToItem(0) }

    fun edit(next: Editing) {
        if (busy) return
        focus.clearFocus()
        notice = null
        error = null
        editing = next
    }
    fun perform(message: String? = null, onSuccess: () -> Unit = {}, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        notice = null
        error = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
                notice = message
                if (message != null) refresh++
                onSuccess()
            } catch (e: CancellationException) {
                throw e
            } catch (_: StError.Conflict) {
                error = "内容已变更，已刷新列表。请核对后重试。"
                refresh++
            } catch (e: Exception) {
                error = DataWords.readable(e)
            } finally {
                busy = false
            }
        }
    }

    val request = editing
    if (request != null) {
        SnippetEditor(core, request) { message ->
            editing = null
            notice = message
            refresh++
        }
        return
    }

    BackHandler { if (query.isNotEmpty()) query = "" else onClose() }
    Box(Modifier.fillMaxSize().background(Ledger.paper)
        .clickable(remember { MutableInteractionSource() }, indication = null) {}, contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 720.dp).fillMaxSize().systemBarsPadding().imePadding().pageEntrance()) {
            Row(Modifier.fillMaxWidth().background(Ledger.panel).padding(start = 18.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                BasicText(title, style = Ledger.title, modifier = Modifier.weight(1f), maxLines = 2)
                LedgerButton("新建", enabled = !busy, selected = true) { edit(newText(injections)) }
                BasicText("关闭", style = Ledger.action, modifier = Modifier.clickable(role = Role.Button, onClick = onClose).padding(14.dp))
            }
            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth()
                .background(Ledger.field, RoundedCornerShape(10.dp)).heightIn(min = 48.dp).padding(start = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Glyph(R.drawable.ic_search, size = 18)
                BasicTextField(query, { query = it }, Modifier.weight(1f).padding(horizontal = 8.dp)
                    .semantics { contentDescription = "搜索名称或正文" }, singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                    cursorBrush = SolidColor(Ledger.accent), textStyle = Ledger.body, decorationBox = { field ->
                        Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                            if (query.isEmpty()) BasicText("搜索名称或正文", style = Ledger.note)
                            field()
                        }
                    })
                if (query.isNotEmpty()) IconAction(R.drawable.ic_x, "清空搜索") { query = "" }
            }
            val rows = matches
            val hint = when {
                busy -> "正在处理…"
                rows == null -> if (error == null) "正在查找…" else ""
                keyword.isNotEmpty() -> "找到 ${rows.size} 项"
                injections -> "在角色设置中选择要使用的提示词。"
                onPick != null -> "点按插入草稿，长按编辑。"
                else -> "点按编辑，聊天时可直接插入草稿。"
            }
            if (hint.isNotEmpty()) LedgerNote(hint, Modifier.padding(horizontal = 14.dp))
            notice?.let { LedgerNote(it, Modifier.padding(horizontal = 14.dp)) }
            error?.let { reason ->
                Row(Modifier.padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                    BasicText(reason, style = Ledger.error, modifier = Modifier.weight(1f))
                    LedgerButton("刷新") { error = null; refresh++ }
                }
            }
            if (rows != null && rows.isEmpty()) {
                LedgerNote(if (keyword.isEmpty()) "还没有$title。点右上角「新建」添加第一条。" else "没有匹配项，请换个关键词。",
                    Modifier.padding(14.dp))
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = scroll, contentPadding = PaddingValues(10.dp, 4.dp, 10.dp, 28.dp)) {
                items(rows.orEmpty(), key = { it.item.id }) { (item, offset) ->
                    val inserting = item is Snippet.Message && onPick != null
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                        .combinedClickable(enabled = !busy, role = Role.Button,
                            onClickLabel = if (inserting) "插入草稿" else "编辑",
                            onLongClickLabel = "编辑",
                            onLongClick = { edit(Editing(item, false)) },
                            onClick = {
                                if (item is Snippet.Message && onPick != null) {
                                    perform(onSuccess = { onPick(item.body) }) {
                                        if (core.listQuickMessages().firstOrNull { it.id == item.id } != item.data)
                                            throw StError.Conflict("快捷消息已变更")
                                    }
                                } else edit(Editing(item, false))
                            }).padding(start = 8.dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            val color = Ledger.highlight
                            BasicText(remember(item, keyword, color) { SessionSearch.highlight(AnnotatedString(item.label), keyword, 0, color) },
                                style = Ledger.body, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (item is Snippet.Injection) {
                                val p = item.data
                                BasicText("${if (p.enabled) "已启用" else "已停用"} · ${AgentWords.where(p)} · 优先级 ${p.priority}",
                                    style = Ledger.note.copy(color = if (p.enabled) Ledger.accent else Ledger.muted),
                                    modifier = Modifier.padding(top = 2.dp))
                            }
                            BasicText(remember(item, keyword, color, offset) {
                                if (offset < 0) SessionSearch.preview(item.body, "", 0, color, around = 48)
                                else SessionSearch.preview(item.body, keyword, 0, color, around = 16, offset = offset)
                            },
                                style = Ledger.note, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 3.dp))
                        }
                        IconAction(R.drawable.ic_ellipsis, "${item.label}的更多操作") {
                            if (!busy) {
                                focus.clearFocus()
                                options = item
                            }
                        }
                    }
                }
            }
        }
        options?.let { item ->
            val impact = if (injections) "使用这条提示词的角色将不再注入它。" else "已发送的消息会保留。"
            OptionMenu(item.label, items = listOfNotNull(
                MenuItem("编辑") { edit(Editing(item, false)) },
                MenuItem("复制内容") { clipboard.setText(AnnotatedString(item.body)); notice = "已复制内容。" },
                MenuItem("创建副本") { edit(newText(injections, item)) },
                (item as? Snippet.Injection)?.data?.let { p ->
                    MenuItem(if (p.enabled) "停用提示词" else "启用提示词") {
                        perform(if (p.enabled) "已停用提示词。" else "已启用提示词。") {
                            core.savePromptInjection(p.copy(enabled = !p.enabled, updatedAt = Instant.now().toString()), p)
                        }
                    }
                },
                MenuItem("删除", detail = impact, danger = true, confirm = "确认删除「${item.label}」") {
                    perform("已删除。") { item.delete(core) }
                },
                MenuItem("取消") {}
            ), onDismiss = { options = null })
        }
    }
}

@Composable
private fun SnippetEditor(core: SimpleTavernCore, request: Editing, close: (String?) -> Unit) {
    val source = request.item
    val initial = (source as? Snippet.Injection)?.data
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var name by remember { mutableStateOf(source.name) }
    var content by remember { mutableStateOf(TextFieldValue(source.body, TextRange(source.body.length))) }
    var expanded by remember { mutableStateOf<TextFieldValue?>(null) }
    var injection by remember { mutableStateOf(initial) }
    var depth by remember { mutableStateOf(initial?.injectDepth?.toString().orEmpty()) }
    var priority by remember { mutableStateOf(initial?.priority?.toString().orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    var conflict by remember { mutableStateOf(false) }
    var confirmCopy by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val changed = name != source.name || content.text != source.body || injection != initial ||
        initial != null && (priority != initial.priority.toString() || depth != initial.injectDepth.toString()) ||
        request.new && source.body.isNotEmpty()
    val type = if (initial == null) "快捷消息" else "提示词"
    val current = injection

    fun commit(message: String, write: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        deleting = false
        scope.launch {
            try {
                withContext(Dispatchers.IO) { write() }
                close(message)
            } catch (e: CancellationException) {
                throw e
            } catch (_: StError.Conflict) {
                conflict = true
                error = "原内容已更改或删除。你的编辑仍在这里，可以另存为副本。"
            } catch (e: Exception) {
                error = DataWords.readable(e)
            } finally {
                busy = false
            }
        }
    }

    fun save(copy: Boolean = false) {
        if (busy || conflict && !copy) return
        focus.clearFocus()
        val rank = priority.trim().toIntOrNull()
        val distance = depth.trim().toIntOrNull()
        error = when {
            current == null && name.isBlank() -> "请填写快捷消息名称。"
            content.text.isBlank() -> "请填写正文。"
            current?.position == "at_depth" && (distance == null || distance !in 1..1000) -> "消息深度需要填写 1 到 1000 的整数。"
            current != null && rank == null -> "优先级需要填写整数。"
            else -> null
        }
        if (error != null) return
        val fresh = copy || request.new
        val now = Instant.now().toString()
        val id = if (copy) UUID.randomUUID().toString() else source.id
        val title = name.trim().let { if (copy) it.ifEmpty { "未命名" } + "（副本）" else it }
        val body = content.text
        val done = if (copy) "已另存为副本。" else "已保存$type。"
        if (current != null) {
            val next = current.copy(id = id, name = title, content = body, priority = checkNotNull(rank),
                injectDepth = distance?.takeIf { it in 1..1000 } ?: current.injectDepth,
                createdAt = if (fresh) now else current.createdAt, updatedAt = now)
            commit(done) { core.savePromptInjection(next, if (fresh) null else initial) }
        } else {
            val original = (source as Snippet.Message).data
            val next = original.copy(id = id, name = title, content = body,
                createdAt = if (fresh) now else original.createdAt, updatedAt = now)
            commit(done) { core.saveQuickMessage(next, if (fresh) null else original) }
        }
    }

    val full = expanded
    if (full != null) {
        FullEditor(name.ifBlank { type }, initial = content.text, restored = full, onField = { expanded = it },
            saveLabel = "完成", onDone = { text ->
                content = full.copy(text = text, composition = null)
                expanded = null
            }, onClose = { expanded = null })
        return
    }

    LedgerPage((if (request.new) "新建" else "编辑") + type,
        if (busy) "正在保存…" else error ?: (if (current != null) AgentWords.where(current) else null),
        onClose = { if (!busy) close(null) }, dirty = changed && !busy,
        onSave = { if (conflict) confirmCopy = true else save() }) {
        if (conflict) {
            LedgerNote("副本将使用新名称，原有内容保持不变。")
            LedgerButtons { LedgerButton("另存为副本", enabled = !busy) { save(true) } }
        }
        LedgerField("名称", name, { if (!busy) name = it }, singleLine = true,
            hint = if (current == null) "例如，新角色资料" else "例如，叙述视角")
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BasicText("正文 · ${content.text.length} 字", style = Ledger.label, modifier = Modifier.weight(1f))
            BasicText("全屏编辑", style = Ledger.action, modifier = Modifier.clickable(enabled = !busy, role = Role.Button) {
                expanded = content.copy(composition = null)
            }.padding(horizontal = 8.dp, vertical = 14.dp))
        }
        BasicTextField(content, { if (!busy) content = it }, minLines = 4, maxLines = 9, enabled = !busy,
            textStyle = Ledger.body, cursorBrush = SolidColor(Ledger.ink),
            modifier = Modifier.fillMaxWidth().background(Ledger.field, RoundedCornerShape(10.dp)).padding(12.dp))
        if (current == null) LedgerNote("插入后仍可修改，点发送才会进入聊天记录。")
        else {
            LedgerNote("正文支持 {{char}} 和 {{user}}。在角色设置中选择这条提示词后生效。")
            LedgerRow(if (current.enabled) "已启用" else "已停用", "停用后所有角色都不再注入此内容。", picked = current.enabled) {
                if (!busy) injection = current.copy(enabled = !current.enabled)
            }
            LedgerSection("注入位置")
            PromptInjection.POSITIONS.forEach { position ->
                LedgerRow(AgentWords.position(position), picked = current.position == position) {
                    if (!busy) injection = current.copy(position = position)
                }
            }
            if (current.position == "at_depth") {
                LedgerField("倒数第几条消息之前", depth, { if (!busy) depth = it }, singleLine = true, numeric = true, hint = "1 到 1000")
            }
            if (current.position != "before_system_prompt" && current.position != "after_system_prompt") {
                LedgerSection("发言身份")
                listOf(ChatRole.user, ChatRole.assistant).forEach { role ->
                    LedgerRow(AgentWords.role(role), picked = current.role == role) {
                        if (!busy) injection = current.copy(role = role)
                    }
                }
            }
            LedgerField("优先级", priority, { if (!busy) priority = it }, singleLine = true)
            LedgerNote("相同位置的提示词按优先级从高到低排列。")
        }
        if (!request.new) {
            LedgerButtons {
                LedgerButton("删除$type", enabled = !busy && !conflict, danger = true) {
                    focus.clearFocus()
                    deleting = true
                }
            }
        }
    }
    if (confirmCopy) {
        OptionMenu("原内容已经变化", "另存后请在列表中查看副本。", listOf(
            MenuItem("确认另存") { save(true) }, MenuItem("取消") {}
        ), onDismiss = { confirmCopy = false })
    } else if (deleting) {
        val usage = if (current == null) "已发送的内容保留。" else "使用它的角色将停止注入这条提示词。"
        OptionMenu("删除「${source.label}」？", usage + if (changed) "未保存的修改也会丢失。" else "",
            listOf(MenuItem("确认删除", danger = true) { commit("已删除。") { source.delete(core) } }, MenuItem("取消") {}),
            onDismiss = { deleting = false })
    }
}
