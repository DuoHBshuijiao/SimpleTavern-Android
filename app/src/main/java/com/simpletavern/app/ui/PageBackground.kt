package com.simpletavern.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.BiasAbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.simpletavern.app.stage.ledger.Ledger
import kotlinx.coroutines.*
import java.io.IOException

internal data class BackgroundFrame(
    val owner: String, val style: BackgroundStyle, val source: BackgroundPixels, val bitmap: Bitmap
) {
    val visible get() = style.opacity > 0 && source.opacity > 0f
    val light get() = visible && source.luminance >= .3f
}

internal class BackgroundEdit(val target: BackgroundTarget) {
    var original by mutableStateOf<BackgroundRecord?>(null)
    var custom by mutableStateOf<BackgroundStyle?>(null)
    var inherit by mutableStateOf(false)
    var global by mutableStateOf<BackgroundFrame?>(null)
    var source by mutableStateOf<BackgroundPixels?>(null)
    var draft: BackgroundDraft? = null
    var softened by mutableStateOf<BackgroundFrame?>(null)
    var busy by mutableStateOf(true)
    var warning by mutableStateOf<String?>(null)
    val style get() = if (inherit) null else custom
    val dirty get() = original?.let { it.broken || it.style != style } == true
    val personal get() = target != BackgroundTarget.Global

    fun remove() {
        inherit = false
        custom = if (personal) BackgroundStyle() else null
        warning = null
    }
}

internal class BackgroundModel(application: Application) : AndroidViewModel(application) {
    private val store = BackgroundStore(application)
    var edit by mutableStateOf<BackgroundEdit?>(null)
        private set
    var current by mutableStateOf<BackgroundFrame?>(null)
        private set
    var scopeKey by mutableStateOf<String?>(null)
        private set
    var revision by mutableIntStateOf(0)
        private set

    private suspend fun frame(target: BackgroundTarget, style: BackgroundStyle?): BackgroundFrame? {
        val image = style?.image ?: return null
        val cached = current?.takeIf { it.owner == target.key && it.style.image == image }
        val source = cached?.source ?: store.pixels(target, image)
        val bitmap = if (cached?.style?.blur == style.blur) cached.bitmap else softenBackground(source.bitmap, style.blur)
        return BackgroundFrame(target.key, style, source, bitmap)
    }

    suspend fun display(target: BackgroundTarget) {
        val result = try {
            val record = store.record(target)
            if (record.raw == null && target != BackgroundTarget.Global)
                frame(BackgroundTarget.Global, store.record(BackgroundTarget.Global).style)
            else frame(target, record.style)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null // A broken local override stays plain. Reopening its editor offers replacement or removal.
        }
        currentCoroutineContext().ensureActive()
        current = result
        scopeKey = target.key
    }

    fun open(target: BackgroundTarget) {
        if (edit != null) return
        val editor = BackgroundEdit(target)
        edit = editor
        viewModelScope.launch {
            try {
                val record = store.record(target)
                editor.original = record
                editor.custom = record.style
                editor.inherit = editor.personal && record.raw == null
                if (editor.personal) {
                    val global = BackgroundTarget.Global
                    editor.global = try { frame(global, store.record(global).style) }
                        catch (_: IOException) { null }
                }
                if (record.broken) editor.warning = "背景设置已损坏，保存可重置，也可重新选图。"
                editor.source = record.style?.image?.let { id ->
                    editor.softened = current?.takeIf { it.owner == target.key && it.style.image == id }
                    editor.softened?.source ?: store.pixels(target, id)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                editor.warning = if (editor.original == null) "无法读取背景设置，请稍后重试。"
                    else "无法读取图片，请重新选择或移除。"
            } finally {
                editor.busy = false
            }
        }
    }

    fun pick(editor: BackgroundEdit, uri: Uri) {
        if (edit !== editor || editor.busy || editor.original == null) return
        editor.busy = true
        viewModelScope.launch {
            try {
                val next = store.stage(editor.target, uri)
                val previous = editor.draft
                if (edit !== editor) {
                    next.discard()
                    return@launch
                }
                editor.draft = next
                editor.softened = null
                editor.source = next.pixels
                editor.custom = BackgroundStyle(next.id, editor.custom?.opacity ?: 30, editor.custom?.blur ?: 0)
                editor.inherit = false
                editor.warning = null
                previous?.discard()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                editor.warning = e.message?.takeIf { e is IOException && it.startsWith("背景") } ?: "无法打开图片，请重新选择。"
            } finally {
                editor.busy = false
            }
        }
    }

    fun save(editor: BackgroundEdit) {
        val original = editor.original ?: return
        if (edit !== editor || editor.busy || !editor.dirty) return
        editor.busy = true
        viewModelScope.launch {
            try {
                val style = editor.style
                val source = editor.source
                val applies = scopeKey == editor.target.key || (!editor.personal && current?.owner == editor.target.key)
                val prepared = when {
                    !applies -> null
                    editor.inherit -> editor.global
                    source != null && style?.image != null -> {
                        val blurred = editor.softened?.takeIf { it.source === source && it.style.blur == style.blur }
                        BackgroundFrame(editor.target.key, style, source,
                            blurred?.bitmap ?: softenBackground(source.bitmap, style.blur))
                    }
                    else -> null
                }
                store.commit(editor.target, original, style, editor.draft)
                if (applies) current = prepared
                revision++
                finish(editor)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                editor.warning = if (e.message?.startsWith("背景已在别处") == true) e.message else "保存失败，请检查存储空间后重试。"
                editor.busy = false
            }
        }
    }

    fun close(editor: BackgroundEdit) {
        if (edit === editor && !editor.busy) finish(editor)
    }

    private fun finish(editor: BackgroundEdit) {
        edit = null
        editor.draft?.let { viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) { it.discard() } }
    }

    fun forget(target: BackgroundTarget) {
        viewModelScope.launch {
            try {
                val record = store.record(target)
                if (record.raw != null) store.commit(target, record, null, null)
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) { /* Deletion of the chat itself has already succeeded. */ }
        }
    }

    override fun onCleared() {
        edit?.let { finish(it) }
    }
}

internal val LocalHasBackdrop = staticCompositionLocalOf { false }

@Composable
internal fun Modifier.captionSurface(): Modifier = if (LocalHasBackdrop.current)
    background(Ledger.paper.copy(alpha = .9f), RoundedCornerShape(7.dp)).padding(horizontal = 6.dp, vertical = 2.dp)
else this

@Composable
internal fun PageWallpaper(frame: BackgroundFrame, modifier: Modifier = Modifier, fade: Boolean = false) {
    val image = remember(frame.bitmap) { frame.bitmap.asImageBitmap() }
    val transition = remember(frame.style.image) { Animatable(if (fade) 0f else 1f) }
    LaunchedEffect(transition) { if (fade) transition.animateTo(1f, tween(175)) }
    val style = frame.style
    Image(image, contentDescription = null,
        modifier = modifier.fillMaxSize().graphicsLayer { alpha = transition.value * style.opacity / 100f },
        contentScale = ContentScale.Crop, alignment = BiasAbsoluteAlignment(style.x * 2 - 1, style.y * 2 - 1))
}
