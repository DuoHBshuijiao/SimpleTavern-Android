package com.simpletavern.app.stage.pages

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import android.webkit.MimeTypeMap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.ui.Glyph
import com.simpletavern.app.ui.IconAction
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.data.MessageAttachmentReader
import com.simpletavern.core.model.AttachmentMimeTypes
import com.simpletavern.core.model.AttachmentRef
import com.simpletavern.core.model.StError
import java.io.FileNotFoundException
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object Attachments {
    /** Copy while the picker grant is valid. No persistent permission or external URI is needed afterwards. */
    suspend fun import(core: SimpleTavernCore, context: Context, chatId: String, uri: Uri): AttachmentRef =
        withContext(Dispatchers.IO) {
            if (uri.scheme != "content") throw StError.Validation("请从系统文件选择器重新选择文件。")
            val resolver = context.contentResolver
            try {
                val label = try {
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                        if (!cursor.moveToFirst()) return@use null
                        val size = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (size >= 0 && !cursor.isNull(size) && cursor.getLong(size) > MessageAttachmentReader.MAX_UPLOAD_FILE_BYTES)
                            throw StError.Validation("单个附件不能超过 256 MB。")
                        val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (column >= 0) cursor.getString(column) else null
                    }
                } catch (_: IllegalArgumentException) {
                    null // Some document providers do not implement DISPLAY_NAME.
                } catch (_: UnsupportedOperationException) {
                    null
                }
                val name = (label?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment.orEmpty())
                    .substringAfterLast('/').substringAfterLast('\\').filterNot(Char::isISOControl).trim().ifBlank { "附件" }
                val mime = resolveType(name, try { resolver.getType(uri) } catch (_: UnsupportedOperationException) { null })
                if (!supported(mime)) throw StError.Unsupported("暂不支持这种附件，请选择其他文件。")
                core.importChatAttachment(chatId, uri, name, mime)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw StError.Validation(problem(e))
            }
        }

    fun mimeOf(name: String): String = when (val suffix = name.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "txt", "log" -> "text/plain"
        "md" -> "text/markdown"
        "json" -> "application/json"
        "xml" -> "application/xml"
        "html", "htm" -> "text/html"
        "" -> "application/octet-stream"
        else -> AttachmentMimeTypes.fromFilename(name)
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(suffix)?.let(AttachmentMimeTypes::normalize)
            ?: "application/octet-stream"
    }

    internal fun resolveType(name: String, reported: String?): String {
        val normalized = AttachmentMimeTypes.normalize(reported.orEmpty())
        return normalized.takeIf(::supported) ?: mimeOf(name)
    }

    internal fun supported(mime: String) = AttachmentMimeTypes.isText(mime) || AttachmentMimeTypes.isBinary(mime)
    fun isImage(a: AttachmentRef) = AttachmentMimeTypes.normalize(a.mimeType).startsWith("image/")

    /** File provider and OS failures may contain private host paths. Only show the actionable part. */
    internal fun problem(error: Exception): String {
        val message = error.message.orEmpty()
        return when {
            error is SecurityException || error is AccessDeniedException ||
                error is ErrnoException && error.errno in setOf(OsConstants.EPERM, OsConstants.EACCES) ->
                "没有读取权限，请重新选择文件并允许访问。"
            error is FileNotFoundException || error is NoSuchFileException || error is StError.NotFound ||
                error is ErrnoException && error.errno == OsConstants.ENOENT ->
                "文件已移动或删除，请重新选择。"
            "size limit" in message -> "附件过大，请选择较小的文件。"
            "attachment is empty" in message -> "文件为空，请选择其他文件。"
            "invalid attachment filename" in message -> "文件名过长或包含无效字符，请重命名后重试。"
            "requires a file upload" in message -> "文件超出本地预览范围。"
            "UTF-8" in message -> "无法读取文字，请将文件另存为 UTF-8 后重试。"
            "changed during export" in message -> "文件内容已变化，请刷新后重新选择。"
            error is StError.Cancelled -> "已取消添加。"
            error is StError && message.any { it in '一'..'鿿' } -> message
            else -> "读取失败，请确认文件可用且设备有足够的存储空间。"
        }
    }
}

internal val AttachmentRef.displayName: String get() = originalName?.takeIf(String::isNotBlank) ?: filename
internal fun fileSize(bytes: Long) = if (bytes < 1024) "$bytes B" else DataWords.size(bytes)
internal fun AttachmentRef.details() = listOfNotNull(mimeType, size?.let(::fileSize),
    width?.let { w -> height?.let { "$w × $it" } }).joinToString(" · ")

/** Ledger header with a bounded body so only visible attachment rows open files. */
@Composable
internal fun AttachmentSurface(
    title: String, detail: String?, close: () -> Unit,
    back: (() -> Unit)? = null, fullWidth: Boolean = false,
    body: @Composable ColumnScope.() -> Unit,
) {
    BackHandler { (back ?: close)() }
    Box(Modifier.fillMaxSize().background(Ledger.paper)
        .clickable(remember { MutableInteractionSource() }, indication = null) {}, contentAlignment = Alignment.TopCenter) {
        Column(Modifier.then(if (fullWidth) Modifier else Modifier.widthIn(max = 720.dp))
            .fillMaxSize().systemBarsPadding().imePadding().pageEntrance()) {
            Row(Modifier.fillMaxWidth().background(Ledger.panel).padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (back != null) IconAction(R.drawable.ic_arrow_left, "返回上一级", action = back)
                Column(Modifier.weight(1f).padding(start = 6.dp)) {
                    BasicText(title, style = Ledger.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    detail?.let { BasicText(it, style = Ledger.note, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                }
                BasicText("关闭", style = Ledger.action, modifier = Modifier.clickable(role = Role.Button, onClick = close).padding(14.dp))
            }
            body()
        }
    }
}

@Composable
internal fun FileEntry(
    name: String, detail: String, enabled: Boolean, select: () -> Unit,
    preview: (() -> Unit)? = null, icon: @Composable () -> Unit,
) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(enabled = enabled, role = Role.Button, onClick = select)
        .heightIn(min = 60.dp).padding(horizontal = 4.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
        icon()
        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            BasicText(name, style = if (enabled) Ledger.body else Ledger.body.copy(color = Ledger.muted),
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            BasicText(detail, style = Ledger.note, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (preview != null) IconAction(R.drawable.ic_expand, "预览$name", action = preview)
        else if (enabled) Glyph(R.drawable.ic_chevron_right, size = 16)
    }
}

/** Reuse the managed id. Reading the preview does not add a file to the draft. */
@Composable
fun ReuseFilesPage(
    core: SimpleTavernCore, chatId: String, onPick: (AttachmentRef) -> Unit, onClose: () -> Unit,
    attached: List<AttachmentRef> = emptyList(),
) {
    val scope = rememberCoroutineScope()
    var files by remember(core) { mutableStateOf(emptyList<AttachmentRef>()) }
    var loading by remember { mutableStateOf(true) }
    var more by remember { mutableStateOf(true) }
    var offset by remember { mutableIntStateOf(0) }
    var retry by remember { mutableIntStateOf(0) }
    var problem by remember { mutableStateOf<String?>(null) }
    var selecting by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<AttachmentRef?>(null) }
    LaunchedEffect(core, offset, retry) {
        loading = true
        problem = null
        try {
            val batch = withContext(Dispatchers.IO) { core.listRecentChatAttachments(121, offset) }
            files = (files + batch.take(120)).distinctBy { it.id }
            more = batch.size > 120
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            problem = Attachments.problem(e)
        } finally {
            loading = false
        }
    }
    val filtered = remember(files, query) {
        val keyword = query.trim()
        if (keyword.isEmpty()) files else files.filter { it.displayName.contains(keyword, true) }
    }
    val duplicates = remember(files) {
        buildMap {
            files.groupBy { it.displayName }.values.filter { it.size > 1 }.forEach { matches ->
                matches.forEachIndexed { index, file -> put(file.id, "同名 ${index + 1}/${matches.size}") }
            }
        }
    }
    val scroll = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(query) { scroll.scrollToItem(0) }
    val selected = preview
    if (selected != null) {
        AttachmentsPage(core, "预览附件", listOf(selected)) { preview = null }
        return
    }
    AttachmentSurface("用过的附件", "点选文件加入草稿", onClose) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = scroll, contentPadding = PaddingValues(16.dp, 6.dp, 16.dp, 32.dp)) {
            if (files.isNotEmpty()) item {
                LedgerField("按文件名查找", query, { query = it }, hint = "搜索已加载的附件", singleLine = true)
                Spacer(Modifier.height(8.dp))
            }
            if (filtered.isEmpty() && !loading && problem == null) item {
                LedgerNote(if (files.isEmpty()) "还没有可复用的附件。可以先从设备或工作区添加文件。" else "已加载的附件中没有匹配项。")
            }
            items(filtered, key = { it.id }) { file ->
                val added = attached.any { it.id == file.id }
                val canView = Attachments.isImage(file) || AttachmentMimeTypes.isText(AttachmentMimeTypes.normalize(file.mimeType))
                val detail = listOfNotNull(duplicates[file.id], if (added) "已添加" else file.details()).joinToString(" · ")
                FileEntry(file.displayName, detail, !selecting && !added,
                    select = {
                        if (!selecting) {
                            selecting = true
                            scope.launch {
                                try {
                                    val ref = withContext(Dispatchers.IO) { core.reuseChatAttachment(chatId, file.id) }
                                    onPick(ref)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    problem = Attachments.problem(e)
                                } finally {
                                    selecting = false
                                }
                            }
                        }
                    },
                    preview = if (canView && !selecting) ({ preview = file }) else null,
                ) { AttachmentThumbnail(core, file, Modifier.size(52.dp)) }
            }
            if (loading) item { LedgerNote("正在读取附件…") }
            else if (more && problem == null) item {
                LedgerButton("加载更早的附件") {
                    if (!loading) {
                        loading = true
                        offset += 120
                    }
                }
            }
        }
        problem?.let { warning ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicText(warning, style = Ledger.error, modifier = Modifier.weight(1f))
                LedgerButton("刷新") { files = emptyList(); offset = 0; retry++ }
            }
        }
    }
}
