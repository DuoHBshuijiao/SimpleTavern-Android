package com.simpletavern.app.stage.pages

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import kotlinx.coroutines.launch
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.simpletavern.app.stage.ledger.Ledger
import com.simpletavern.app.stage.ledger.LedgerNote
import com.simpletavern.app.stage.ledger.LedgerPage
import com.simpletavern.app.stage.ledger.LedgerSection
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.AttachmentRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Files the player sends (features F03, F05): copied into the app's own storage as they are picked. */
object Attachments {
    /** Copies [uri] into session [chatId]'s attachments, under its own name and type. */
    suspend fun import(core: SimpleTavernCore, context: Context, chatId: String, uri: Uri): AttachmentRef = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val name = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "附件"
        val mime = resolver.getType(uri) ?: mimeOf(name)
        core.importChatAttachment(chatId, uri, name, mime)
    }

    /** A type from the name, for providers that do not say. */
    fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"; "jpg", "jpeg" -> "image/jpeg"; "webp" -> "image/webp"; "gif" -> "image/gif"
        "txt", "log" -> "text/plain"; "md" -> "text/markdown"; "json" -> "application/json"; "csv" -> "text/csv"
        "pdf" -> "application/pdf"
        else -> "application/octet-stream"
    }

    fun isImage(a: AttachmentRef) = a.mimeType.startsWith("image/")

    /** [bytes] as an image no wider than [maxSide] pixels on its long side. */
    fun decode(bytes: ByteArray, maxSide: Int = 1600): ImageBitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > maxSide) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
    }
}

/** What was sent with a card (feature F04): its images shown, its text files read, the rest named. */
@Composable
fun AttachmentsPage(core: SimpleTavernCore, title: String, files: List<AttachmentRef>, onClose: () -> Unit) {
    LedgerPage(title, "${files.size} 个附件", onClose) {
        files.forEach { a -> AttachmentView(core, a) }
    }
}

@Composable
private fun AttachmentView(core: SimpleTavernCore, a: AttachmentRef) {
    var image by remember(a.id) { mutableStateOf<ImageBitmap?>(null) }
    var text by remember(a.id) { mutableStateOf<String?>(null) }
    var failed by remember(a.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(a.id) {
        runCatching {
            withContext(Dispatchers.IO) {
                val media = core.getChatAttachmentContent(a.id)
                val bytes = media.base64?.let { Base64.decode(it, Base64.DEFAULT) }
                if (Attachments.isImage(a) && bytes != null) Attachments.decode(bytes) to null else null to (media.text ?: bytes?.takeIf { a.mimeType.startsWith("text/") }?.toString(Charsets.UTF_8))
            }
        }.onSuccess { (i, t) -> image = i; text = t }.onFailure { failed = DataWords.readable(it) }
    }
    LedgerSection(a.originalName ?: a.filename)
    LedgerNote(listOfNotNull(a.mimeType, a.size?.let { DataWords.size(it) }, a.width?.let { w -> a.height?.let { "$w × $it" } }).joinToString(" · "))
    when {
        failed != null -> BasicText(failed!!, style = Ledger.error)
        image != null -> Image(image!!, a.filename, contentScale = ContentScale.FillWidth, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
        text != null -> BasicText(text!!.take(20_000), style = Ledger.body, modifier = Modifier.padding(vertical = 6.dp))
        else -> LedgerNote(if (Attachments.isImage(a) || a.mimeType.startsWith("text/")) "正在读…" else "这种文件在这里看不了，模型那边能读到。")
    }
}

/**
 * Files sent before, in any session, to send again (feature F06): newest first, images as small pictures. A
 * tap puts one in this message by reference, not a copy ([onPick]).
 */
@Composable
fun ReuseFilesPage(core: SimpleTavernCore, chatId: String, onPick: (AttachmentRef) -> Unit, onClose: () -> Unit) {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var files by remember { mutableStateOf<List<AttachmentRef>?>(null) }
    var line by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        runCatching { withContext(Dispatchers.IO) { core.listRecentChatAttachments(120) } }
            .onSuccess { files = it }.onFailure { line = DataWords.readable(it); files = emptyList() }
    }
    LedgerPage("用过的附件", files?.let { "${it.size} 个，新的在前" }, onClose) {
        line?.let { BasicText(it, style = Ledger.error, modifier = Modifier.padding(top = 6.dp)) }
        val list = files
        when {
            list == null -> LedgerNote("正在读…")
            list.isEmpty() -> LedgerNote("还没有发过附件。")
            else -> list.forEach { a ->
                Row(Modifier.fillMaxWidth().clickable(enabled = !busy) {
                    busy = true
                    scope.launch {
                        runCatching { withContext(Dispatchers.IO) { core.reuseChatAttachment(chatId, a.id) } }
                            .onSuccess(onPick).onFailure { line = DataWords.readable(it) }
                        busy = false
                    }
                }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (Attachments.isImage(a)) Thumb(core, a)
                    androidx.compose.foundation.layout.Column(Modifier.padding(start = 10.dp)) {
                        BasicText(a.originalName ?: a.filename, style = Ledger.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        BasicText(listOfNotNull(a.mimeType, a.size?.let { DataWords.size(it) }).joinToString(" · "), style = Ledger.note)
                    }
                }
            }
        }
    }
}

@Composable
private fun Thumb(core: SimpleTavernCore, a: AttachmentRef) {
    var image by remember(a.id) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(a.id) {
        image = runCatching {
            withContext(Dispatchers.IO) { core.getChatAttachmentContent(a.id).base64?.let { Attachments.decode(Base64.decode(it, Base64.DEFAULT), 240) } }
        }.getOrNull()
    }
    image?.let { Image(it, a.filename, contentScale = ContentScale.Crop, modifier = Modifier.size(64.dp)) }
        ?: androidx.compose.foundation.layout.Box(Modifier.size(64.dp).background(Ledger.ink.copy(alpha = 0.08f)))
}

/**
 * Over the keyboard while the input card is written (features F03, F05): what goes with the message, each
 * removable, and 「附件」 to add one.
 */
@Composable
fun AttachmentBar(files: List<AttachmentRef>, busy: Boolean, onAdd: () -> Unit, onReuse: () -> Unit, onQuick: () -> Unit, onRemove: (AttachmentRef) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Chip(if (busy) "正在放进来…" else "＋ 附件", onClick = if (busy) null else onAdd)
        if (!busy) Chip("用过的…", onClick = onReuse)
        if (!busy) Chip("快捷…", onClick = onQuick)
        files.forEach { f -> Chip("${f.originalName ?: f.filename}  ×") { onRemove(f) } }
    }
}

@Composable
private fun Chip(label: String, onClick: (() -> Unit)?) {
    BasicText(
        label,
        style = TextStyle(fontFamily = FontFamily.Serif, fontSize = 13.sp, color = Color(0xFFE9E1CF)),
        maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .background(Color(0xE015120F), RoundedCornerShape(18.dp))
            .border(1.dp, Color(0x66C9A354), RoundedCornerShape(18.dp))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 14.dp, vertical = 9.dp),
    )
}
