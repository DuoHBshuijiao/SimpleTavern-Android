package com.simpletavern.app.stage.pages

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.ui.Glyph
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.AttachmentMimeTypes
import com.simpletavern.core.model.AttachmentRef
import kotlin.math.roundToInt
import kotlinx.coroutines.*

private sealed interface Preview {
    data object Loading : Preview
    data class Picture(val image: ImageBitmap) : Preview
    data class Text(val value: String) : Preview
    data class Failure(val reason: String) : Preview
}

@Composable
private fun preview(core: SimpleTavernCore, file: AttachmentRef, size: Int, attempt: Int = 0): Preview {
    var result by remember(core, file.id, size, attempt) { mutableStateOf<Preview>(Preview.Loading) }
    LaunchedEffect(core, file.id, size, attempt) {
        result = try {
            withContext(Dispatchers.IO) {
                if (Attachments.isImage(file)) {
                    val image = core.chatAttachmentPreviewFile(file.id)
                    // Share the EXIF-aware, concurrency-limited decoder with avatar previews.
                    Preview.Picture(readAvatar(size) { image.inputStream() }.asImageBitmap())
                } else Preview.Text(core.getChatAttachmentContent(file.id).text.orEmpty())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IllegalArgumentException) {
            Preview.Failure("图片损坏或格式无法识别。")
        } catch (e: Exception) {
            Preview.Failure(Attachments.problem(e))
        } catch (_: OutOfMemoryError) {
            Preview.Failure("可用内存不足，请稍后重试。")
        }
    }
    return result
}

@Composable
fun AttachmentThumbnail(core: SimpleTavernCore, file: AttachmentRef, modifier: Modifier = Modifier) {
    val image = if (Attachments.isImage(file)) preview(core, file, 224) else null
    Box(modifier.size(52.dp).clip(RoundedCornerShape(8.dp)).background(Ledger.field), contentAlignment = Alignment.Center) {
        if (image is Preview.Picture) Image(image.image, "缩略图 · ${file.displayName}", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Glyph(R.drawable.ic_files, if (image is Preview.Failure) Ledger.red else Ledger.muted, 20)
    }
}

@Composable
fun AttachmentsPage(core: SimpleTavernCore, title: String, files: List<AttachmentRef>, onClose: () -> Unit) {
    var opened by remember(files) { mutableStateOf(files.singleOrNull()) }
    val file = opened
    val scroll = androidx.compose.foundation.lazy.rememberLazyListState()
    if (file == null) {
        AttachmentSurface(title, "共 ${files.size} 个附件", onClose) {
            LazyColumn(Modifier.fillMaxSize(), state = scroll, contentPadding = PaddingValues(16.dp)) {
                if (files.isEmpty()) item { LedgerNote("这条消息没有附件。") }
                itemsIndexed(files, key = { index, item -> "$index-${item.id}" }) { _, item ->
                    FileEntry(item.displayName, item.details(), true, select = { opened = item }) {
                        AttachmentThumbnail(core, item)
                    }
                }
            }
        }
        return
    }

    var attempt by remember(file.id) { mutableIntStateOf(0) }
    AttachmentSurface(file.displayName, file.details(), onClose,
        back = if (files.size > 1) ({ opened = null }) else null,
        fullWidth = Attachments.isImage(file)) {
        if (!Attachments.isImage(file) && !AttachmentMimeTypes.isText(AttachmentMimeTypes.normalize(file.mimeType))) {
            LedgerNote("暂不支持预览此文件格式。", Modifier.padding(16.dp))
            return@AttachmentSurface
        }
        when (val media = preview(core, file, 2048, attempt)) {
            Preview.Loading -> LedgerNote("正在读取附件…", Modifier.padding(16.dp))
            is Preview.Failure -> Column(Modifier.padding(16.dp)) {
                BasicText(media.reason, style = Ledger.error)
                LedgerButtons { LedgerButton("重试") { attempt++ } }
            }
            is Preview.Picture -> ZoomImage(media.image, file.displayName)
            is Preview.Text -> TextPreview(media.value)
        }
    }
}

/** Keep the focal point under the fingers and clamp the translation to the fitted image, excluding letterboxing. */
internal data class ImagePosition(val scale: Float = 1f, val offset: Offset = Offset.Zero) {
    fun adjust(view: IntSize, image: IntSize, focus: Offset, pan: Offset, factor: Float): ImagePosition {
        if (view.width <= 0 || view.height <= 0 || !factor.isFinite()) return this
        val next = (scale * factor).coerceIn(1f, 6f)
        if (next == 1f) return ImagePosition()
        val center = Offset(view.width * .5f, view.height * .5f)
        val shifted = focus - center
        val target = shifted + (offset - shifted) * (next / scale) + pan
        val fit = minOf(view.width.toFloat() / image.width, view.height.toFloat() / image.height) * next
        val x = ((image.width * fit - view.width) / 2).coerceAtLeast(0f)
        val y = ((image.height * fit - view.height) / 2).coerceAtLeast(0f)
        return ImagePosition(next, Offset(target.x.coerceIn(-x, x), target.y.coerceIn(-y, y)))
    }
}

@Composable
private fun ColumnScope.ZoomImage(image: ImageBitmap, name: String) {
    val scope = rememberCoroutineScope()
    val dimensions = IntSize(image.width, image.height)
    var view by remember { mutableStateOf(IntSize.Zero) }
    var position by remember(image, view) { mutableStateOf(ImagePosition()) }
    var transition by remember { mutableStateOf<Job?>(null) }
    fun zoom(target: Float, focus: Offset = Offset(view.width * .5f, view.height * .5f)) {
        transition?.cancel()
        val start = position
        transition = scope.launch {
            animate(start.scale, target.coerceIn(1f, 6f), animationSpec = tween(160)) { value, _ ->
                position = start.adjust(view, dimensions, focus, Offset.Zero, value / start.scale)
            }
        }
    }
    Box(Modifier.weight(1f).fillMaxWidth().clipToBounds().onSizeChanged { view = it }
        .pointerInput(image, view) {
            detectTapGestures(onDoubleTap = { focus -> zoom(if (position.scale > 1f) 1f else 2.5f, focus) })
        }
        .pointerInput(image, view) {
            detectTransformGestures { focus, pan, scale, _ ->
                transition?.cancel()
                position = position.adjust(view, dimensions, focus, pan, scale)
            }
        }) {
        Image(image, name, Modifier.fillMaxSize().graphicsLayer {
            scaleX = position.scale
            scaleY = position.scale
            translationX = position.offset.x
            translationY = position.offset.y
        }, contentScale = ContentScale.Fit)
    }
    Row(Modifier.fillMaxWidth().background(Ledger.panel).padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        LedgerButton("缩小", enabled = position.scale > 1f) { zoom(position.scale / 1.5f) }
        BasicText("${(position.scale * 100).roundToInt()}%", style = Ledger.note)
        LedgerButton("放大", enabled = position.scale < 6f) { zoom(position.scale * 1.5f) }
        LedgerButton("还原", enabled = position.scale > 1f) { zoom(1f) }
    }
}

@Composable
private fun ColumnScope.TextPreview(content: String) {
    val pages = remember(content) {
        buildList {
            var start = 0
            while (start < content.length) {
                // Also bound the line count. A page containing thousands of newlines can exceed Android layout limits.
                var end = start
                var lines = 0
                while (end < content.length && end - start < 4096 && lines < 120) {
                    if (content[end++] == '\n') lines++
                }
                if (end < content.length && content[end].isLowSurrogate()) end--
                add(start until end)
                start = end
            }
        }
    }
    var index by remember(content) { mutableIntStateOf(0) }
    if (pages.isEmpty()) {
        LedgerNote("文件没有可显示的文字。", Modifier.padding(16.dp))
        return
    }
    key(index) {
        SelectionContainer(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp)) {
            BasicText(content.substring(pages[index]), style = Ledger.body)
        }
    }
    if (pages.size > 1) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically) {
        LedgerButton("上一页", enabled = index > 0) { index-- }
        LedgerNote("${index + 1} / ${pages.size}")
        LedgerButton("下一页", enabled = index < pages.lastIndex) { index++ }
    }
}
