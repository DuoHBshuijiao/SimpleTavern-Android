package com.simpletavern.app.stage.pages

import android.content.ActivityNotFoundException
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.ui.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.math.max

@Composable
private fun previewFrame(edit: BackgroundEdit): BackgroundFrame? {
    if (edit.inherit) return edit.global
    val style = edit.custom?.takeIf { it.image != null } ?: return null
    val source = edit.source ?: return null
    val cached = edit.softened?.takeIf { it.source === source }
    LaunchedEffect(source, style.blur) {
        try {
            if (cached?.style?.blur == style.blur) return@LaunchedEffect
            if (style.blur > 0) delay(55)
            val bitmap = softenBackground(source.bitmap, style.blur)
            if (edit.source === source && edit.custom?.blur == style.blur)
                edit.softened = BackgroundFrame(edit.target.key, style, source, bitmap)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            edit.custom = edit.custom?.copy(blur = 0)
            edit.warning = "无法模糊这张图片，已恢复原图。"
        }
    }
    return BackgroundFrame(edit.target.key, style, source, cached?.bitmap ?: source.bitmap)
}

@Composable
internal fun BackgroundPage(model: BackgroundModel, edit: BackgroundEdit) {
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) model.pick(edit, uri)
    }
    val frame = previewFrame(edit)
    var full by rememberSaveable(edit.target.key) { mutableStateOf(false) }
    val theme = if (ReaderPrefs.theme == "background") frame?.light != true else LocalDark.current
    val ready = !edit.busy && edit.original != null
    if (full && frame != null) {
        CompositionLocalProvider(LocalDark provides theme) {
            FullPreview(edit, frame) { full = false }
        }
        return
    }
    LedgerPage(edit.target.title, edit.target.scope, onClose = { model.close(edit) },
        dirty = ready && edit.dirty, onSave = { model.save(edit) }, scrollContent = false) {
        val preview: @Composable (Modifier) -> Unit = { modifier ->
            CompositionLocalProvider(LocalDark provides theme) {
                Sample(frame, modifier, expand = { full = true })
            }
        }
        val controls: @Composable (Modifier) -> Unit = { modifier ->
            Column(modifier.verticalScroll(rememberScrollState()).padding(top = 8.dp, bottom = 30.dp)) {
                if (edit.busy) LedgerNote("正在处理…")
                edit.warning?.let { BasicText(it, style = Ledger.error, modifier = Modifier.padding(4.dp)) }
                if (edit.personal) {
                    LedgerButtons {
                        LedgerButton("跟随全局", selected = edit.inherit, enabled = ready) { edit.inherit = true }
                        LedgerButton("单独设置", selected = !edit.inherit, enabled = ready) {
                            edit.inherit = false
                            if (edit.custom == null) edit.custom = BackgroundStyle()
                        }
                    }
                }
                val custom = edit.custom
                val hasImage = custom?.image != null && !edit.inherit
                LedgerButtons {
                    LedgerButton(if (hasImage) "更换图片" else "选择图片", enabled = ready, selected = !hasImage) {
                        try { picker.launch("image/*") }
                        catch (_: ActivityNotFoundException) { edit.warning = "未找到可用的图片选择器。" }
                    }
                    if (hasImage) LedgerButton("移除图片", danger = true, enabled = ready) { edit.remove() }
                }
                if (hasImage && edit.source != null) {
                    BackgroundSlider("不透明度", custom.opacity, 100, "%", ready,
                        onChange = { edit.custom = edit.custom?.copy(opacity = it) })
                    BackgroundSlider("模糊", custom.blur, 64, " px", ready,
                        onChange = { edit.custom = edit.custom?.copy(blur = it) })
                    LedgerButtons {
                        LedgerButton("全屏调整位置", enabled = ready && custom.opacity > 0) { full = true }
                        LedgerButton("重置", enabled = ready && custom != BackgroundStyle(custom.image)) {
                            edit.custom = BackgroundStyle(custom.image)
                        }
                    }
                } else if (edit.inherit) {
                    LedgerNote(if (frame == null) "全局当前为纯色。选图后会单独设置。" else "全局背景更换时，这里也会更新。")
                } else if (ready && !hasImage && edit.personal) {
                    LedgerNote("保留纯色，不受全局背景影响。")
                }
                if (ready) LedgerNote("图片仅保存在本机，不会随消息发送。")
            }
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            when {
                maxWidth >= 540.dp && maxHeight < maxWidth -> Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    preview(Modifier.weight(.44f).fillMaxHeight().padding(bottom = 16.dp))
                    controls(Modifier.weight(.56f))
                }
                else -> Column {
                    val height = (this@BoxWithConstraints.maxHeight * .38f).coerceAtMost(294.dp)
                    preview(Modifier.fillMaxWidth().height(height))
                    controls(Modifier.weight(1f).fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun Sample(frame: BackgroundFrame?, modifier: Modifier, expand: () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    val visible = frame?.visible == true
    BoxWithConstraints(modifier.clip(shape).background(Ledger.paper).border(1.dp, Ledger.rule, shape)
        .then(if (visible) Modifier.clickable(role = Role.Button, onClickLabel = "全屏预览", onClick = expand) else Modifier)) {
        if (frame != null) PageWallpaper(frame)
        val scale = LocalDensity.current.fontScale
        val spacious = maxHeight >= 158.dp * scale && maxWidth >= 228.dp * scale
        if (!visible) {
            BasicText(if (frame == null) "纯色背景" else "背景已透明", Modifier.align(Alignment.Center), Ledger.note)
        } else if (spacious) {
            BasicText("到海边了。", Modifier.align(Alignment.BottomStart).padding(16.dp)
                .background(Ledger.bubble, RoundedCornerShape(4.dp, 16.dp, 16.dp, 16.dp)).padding(14.dp, 11.dp), Ledger.body)
        }
        if (visible) Box(Modifier.align(Alignment.TopEnd).padding(10.dp)
            .background(Ledger.panel, RoundedCornerShape(11.dp))) {
            IconAction(R.drawable.ic_expand, "全屏预览", Ledger.ink, expand)
        }
    }
}

internal fun BackgroundFrame.panned(viewport: IntSize, delta: Offset): BackgroundStyle {
    val scale = max(viewport.width.toFloat() / bitmap.width, viewport.height.toFloat() / bitmap.height)
    fun move(value: Float, shift: Float, overflow: Float) =
        if (overflow < 1f) value else (value - shift / overflow).coerceIn(0f, 1f)
    return style.copy(x = move(style.x, delta.x, bitmap.width * scale - viewport.width),
        y = move(style.y, delta.y, bitmap.height * scale - viewport.height))
}

@Composable
private fun FullPreview(edit: BackgroundEdit, frame: BackgroundFrame, done: () -> Unit) {
    BackHandler(onBack = done)
    val latest by rememberUpdatedState(frame)
    Box(Modifier.fillMaxSize().background(Ledger.paper).clickable { }) {
        val drag = if (edit.inherit) Modifier else Modifier.pointerInput(frame.bitmap) {
            detectDragGestures { change, delta ->
                change.consume()
                edit.custom?.let { edit.custom = latest.copy(style = it).panned(size, delta) }
            }
        }
        PageWallpaper(frame, drag)
        Column(Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(12.dp)
            .background(Ledger.panel, RoundedCornerShape(18.dp))
            .verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            if (!edit.inherit) LedgerNote("拖动图片调整位置")
            LedgerButtons {
                if (!edit.inherit) LedgerButton("恢复居中", enabled = frame.style.x != .5f || frame.style.y != .5f) {
                    edit.custom = frame.style.copy(x = .5f, y = .5f)
                }
                LedgerButton("完成", selected = true, onClick = done)
            }
        }
    }
}
