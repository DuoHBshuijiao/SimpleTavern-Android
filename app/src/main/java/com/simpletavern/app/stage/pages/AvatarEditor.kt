package com.simpletavern.app.stage.pages

import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.ui.Avatar
import com.simpletavern.core.api.SimpleTavernCore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.math.roundToInt

private class Selection(val uri: Uri)

@Composable
internal fun AvatarEditor(name: String, path: String?, change: AvatarChange?, enabled: Boolean, onChange: (AvatarChange?) -> Unit) {
    var selection by remember { mutableStateOf<Selection?>(null) }
    var preview by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) selection = Selection(uri)
    }
    fun choose() = picker.launch(arrayOf("image/*"))
    val pending = (change as? AvatarChange.Replace)?.bitmap
    val hasAvatar = pending != null || (path != null && change != AvatarChange.Remove)
    LedgerSection("头像")
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (pending != null) {
            Image(pending.asImageBitmap(), "预览待保存的头像", Modifier.size(72.dp).clip(RoundedCornerShape(20.dp))
                .background(Ledger.field).clickable { preview = true })
        } else {
            Avatar(name, path.takeIf { hasAvatar }, 72)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            LedgerButtons {
                LedgerButton(if (hasAvatar) "更换头像" else "选择头像", enabled = enabled, onClick = ::choose)
                if (hasAvatar && change == null) LedgerButton("移除头像", enabled = enabled) { onChange(AvatarChange.Remove) }
                if (change != null) LedgerButton("撤销修改", enabled = enabled) { onChange(null) }
            }
        }
    }
    if (change != null) LedgerNote(if (change == AvatarChange.Remove) "保存后移除头像。" else "保存后使用新头像。")
    if (pending != null && preview) AvatarViewer(name, pending, failed = false) { preview = false }
    selection?.let { source ->
        key(source) {
            AvatarCropper(source.uri, onPick = ::choose, onDismiss = { selection = null }) {
                onChange(AvatarChange.Replace(it))
                selection = null
            }
        }
    }
}

@Composable
internal fun AvatarPreview(core: SimpleTavernCore, path: String, name: String, onDismiss: () -> Unit) {
    var bitmap by remember(path) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(path) { mutableStateOf(false) }
    LaunchedEffect(core, path) {
        try {
            val file = withContext(Dispatchers.IO) { core.getAvatarFile(path) }
            bitmap = readAvatar { file.inputStream() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    AvatarViewer(name, bitmap, failed, onDismiss)
}

private val fullscreen = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)

@Composable
private fun AvatarViewer(name: String, bitmap: Bitmap?, failed: Boolean, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = fullscreen) {
        Column(Modifier.fillMaxSize().background(Ledger.paper).systemBarsPadding().padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(name.ifBlank { "头像" }, Modifier.weight(1f), style = Ledger.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                LedgerButton("关闭", onClick = onDismiss)
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().clipToBounds(), contentAlignment = Alignment.Center) {
                if (bitmap == null) {
                    LedgerNote(if (failed) "头像无法打开，请检查图片是否仍在本机。" else "正在读取头像…")
                } else {
                    var scale by remember(bitmap, maxWidth, maxHeight) { mutableFloatStateOf(1f) }
                    var offset by remember(bitmap, maxWidth, maxHeight) { mutableStateOf(Offset.Zero) }
                    Image(bitmap.asImageBitmap(), "$name 的头像", Modifier.fillMaxSize()
                        .pointerInput(bitmap, maxWidth, maxHeight) {
                            detectTapGestures(onDoubleTap = { scale = if (scale <= 1f) 2f else 1f; offset = Offset.Zero })
                        }
                        .pointerInput(bitmap, maxWidth, maxHeight) {
                            detectTransformGestures { center, pan, zoom, _ ->
                                val next = (scale * zoom).coerceIn(1f, 5f)
                                val focus = center - Offset(size.width / 2f, size.height / 2f)
                                val moved = (offset - focus) * (next / scale) + focus + pan
                                val fit = minOf(size.width.toFloat() / bitmap.width, size.height.toFloat() / bitmap.height) * next
                                val maxX = ((fit * bitmap.width - size.width) / 2f).coerceAtLeast(0f)
                                val maxY = ((fit * bitmap.height - size.height) / 2f).coerceAtLeast(0f)
                                offset = Offset(moved.x.coerceIn(-maxX, maxX), moved.y.coerceIn(-maxY, maxY))
                                scale = next
                            }
                        }
                        .graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y },
                        contentScale = ContentScale.Fit)
                }
            }
        }
    }
}

@Composable
private fun AvatarCropper(uri: Uri, onPick: () -> Unit, onDismiss: () -> Unit, onApply: (Bitmap) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var frame by remember { mutableStateOf(AvatarFrame()) }
    var failed by remember { mutableStateOf(false) }
    var rendering by remember { mutableStateOf(false) }
    LaunchedEffect(uri) {
        try {
            bitmap = readAvatar { context.contentResolver.openInputStream(uri) ?: throw IOException() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    Dialog(onDismissRequest = { if (!rendering) onDismiss() }, properties = fullscreen) {
        Column(Modifier.fillMaxSize().background(Ledger.paper).systemBarsPadding().padding(12.dp)) {
            val image = bitmap
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                LedgerButton("取消", enabled = !rendering, onClick = onDismiss)
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    BasicText("裁剪头像", style = Ledger.section, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                LedgerButton("应用", enabled = image != null && !failed && !rendering, selected = true) {
                    if (image != null && !rendering) {
                        rendering = true
                        val captured = frame
                        scope.launch {
                            try {
                                onApply(withContext(Dispatchers.Default) { captured.render(image) })
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                failed = true
                            } finally {
                                rendering = false
                            }
                        }
                    }
                }
            }
            if (image == null || failed) {
                Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                    LedgerNote(if (failed) "无法处理这张图片，原头像已保留。" else "正在读取图片…")
                    LedgerButton("重新选择", onClick = onPick)
                }
                return@Column
            }
            val crop: @Composable (Modifier) -> Unit = { modifier ->
                Canvas(modifier.clipToBounds().background(Ledger.field).semantics { contentDescription = "头像裁剪范围" }
                    .pointerInput(image) {
                        detectTransformGestures { center, pan, zoom, _ ->
                            val side = size.width.toFloat().coerceAtLeast(1f)
                            frame = frame.gesture(image.width, image.height, zoom, pan.x / side, pan.y / side,
                                center.x / side - .5f, center.y / side - .5f)
                        }
                    }) {
                    drawIntoCanvas { frame.draw(it.nativeCanvas, image, size.width) }
                    if (!frame.full) for (fraction in listOf(1f / 3, 2f / 3)) {
                        val d = size.width * fraction
                        drawLine(Color.White.copy(alpha = .45f), Offset(d, 0f), Offset(d, size.height), 1.dp.toPx())
                        drawLine(Color.White.copy(alpha = .45f), Offset(0f, d), Offset(size.width, d), 1.dp.toPx())
                    }
                }
            }
            val controls: @Composable (Modifier) -> Unit = { modifier ->
                Column(modifier.verticalScroll(rememberScrollState())) {
                    LedgerNote(if (frame.full) "保留全图，留白区域透明。" else "拖动定位，双指缩放 · ${(frame.zoom * 100).roundToInt()}%")
                    LedgerButtons {
                        LedgerButton("重选", enabled = !rendering, onClick = onPick)
                        LedgerButton("旋转") { frame = frame.rotate() }
                        LedgerButton("全图", selected = frame.full) { frame = frame.center(!frame.full) }
                        LedgerButton("放大", enabled = !frame.full && frame.zoom < 6f) { frame = frame.gesture(image.width, image.height, 1.25f) }
                        LedgerButton("缩小", enabled = !frame.full && frame.zoom > 1f) { frame = frame.gesture(image.width, image.height, .8f) }
                        LedgerButton("重置") { frame = AvatarFrame() }
                    }
                }
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(top = 10.dp), contentAlignment = Alignment.Center) {
                if (maxWidth > maxHeight && maxWidth >= 400.dp) {
                    val side = minOf(maxHeight, maxWidth * .55f, 520.dp)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        crop(Modifier.size(side))
                        controls(Modifier.weight(1f).padding(start = 14.dp))
                    }
                } else {
                    val side = minOf(maxWidth, maxHeight * .58f, 520.dp)
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        crop(Modifier.size(side))
                        controls(Modifier.widthIn(max = 520.dp).weight(1f, fill = false).padding(top = 8.dp))
                    }
                }
            }
        }
    }
}
