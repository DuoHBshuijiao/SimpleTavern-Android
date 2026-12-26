package com.simpletavern.app.stage.pages

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.FileProvider
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.AttachmentRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import kotlin.math.roundToInt

/** No grants are issued. The core reads the file synchronously during avatar import. */
class AvatarFileProvider : FileProvider() {
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Read-only avatar")
        return super.openFile(uri, mode) ?: throw FileNotFoundException("Avatar unavailable")
    }
}

internal sealed interface AvatarChange {
    data object Remove : AvatarChange
    class Replace(val bitmap: Bitmap) : AvatarChange

    /** A temporary PNG exists only during the call to the managed attachment importer. */
    suspend fun commit(
        context: Context,
        remove: suspend () -> Unit,
        uriForFile: (File) -> Uri = { FileProvider.getUriForFile(context, "${context.packageName}.avatar", it) },
        save: suspend (Uri) -> AttachmentRef,
    ): String? =
        withContext(Dispatchers.IO) {
            when (val change = this@AvatarChange) {
                Remove -> { remove(); null }
                is Replace -> {
                    val dir = File(context.cacheDir, "avatar-crop")
                    if (!dir.isDirectory && !dir.mkdirs()) throw IOException("无法创建头像缓存")
                    val temp = File.createTempFile("crop-", ".png", dir)
                    try {
                        temp.outputStream().buffered().use {
                            if (!change.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) throw IOException("头像编码失败")
                        }
                        currentCoroutineContext().ensureActive()
                        save(uriForFile(temp)).relativePath
                    } finally {
                        temp.delete()
                    }
                }
            }
        }
}

private val decoders = Semaphore(2)

internal fun avatarSample(width: Int, height: Int, limit: Int): Int {
    val edge = maxOf(width, height)
    require(minOf(width, height) > 0 && edge <= 131072 && limit > 0) { "图片尺寸无效" }
    var sample = 1
    while ((edge + sample - 1) / sample > limit) sample *= 2
    return sample
}

internal fun orientAvatar(bitmap: Bitmap, orientation: Int): Bitmap {
    val transform = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> transform.setScale(-1f, 1f)
        ExifInterface.ORIENTATION_ROTATE_180 -> transform.setRotate(180f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> transform.setScale(1f, -1f)
        ExifInterface.ORIENTATION_TRANSPOSE -> { transform.setRotate(90f); transform.postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_ROTATE_90 -> transform.setRotate(90f)
        ExifInterface.ORIENTATION_TRANSVERSE -> { transform.setRotate(-90f); transform.postScale(-1f, 1f) }
        ExifInterface.ORIENTATION_ROTATE_270 -> transform.setRotate(-90f)
        else -> return bitmap
    }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, transform, true)
}

/** Decode bounds before pixels. The image provider owns the original, including its EXIF metadata. */
internal suspend fun readAvatar(limit: Int = 1536, open: () -> InputStream): Bitmap = withContext(Dispatchers.IO) {
    decoders.withPermit {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, bounds) }
        val sample = avatarSample(bounds.outWidth, bounds.outHeight, limit)
        val orientation = try {
            open().use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
        } catch (_: IOException) {
            ExifInterface.ORIENTATION_NORMAL
        }
        ensureActive()
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = open().use { BitmapFactory.decodeStream(it, null, options) } ?: throw IOException("无法读取图片")
        val oriented = orientAvatar(decoded, orientation)
        if (oriented !== decoded) decoded.recycle()
        oriented
    }
}

internal suspend fun thumbnail(core: SimpleTavernCore, path: String): ImageBitmap? = try {
    val file = core.getAvatarFile(path)
    readAvatar(256) { file.inputStream() }.asImageBitmap()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

/** Offsets are expressed in fractions of the square, independent of the current screen orientation. */
internal data class AvatarFrame(
    val turns: Int = 0,
    val zoom: Float = 1f,
    val x: Float = 0f,
    val y: Float = 0f,
    val full: Boolean = false,
) {
    fun rotate() = copy(turns = (turns + 1) % 4, x = -y, y = x)
    fun center(fit: Boolean = false) = AvatarFrame(turns = turns, full = fit)

    fun gesture(width: Int, height: Int, scale: Float, dx: Float = 0f, dy: Float = 0f,
                focusX: Float = 0f, focusY: Float = 0f): AvatarFrame {
        if (full) return this
        val next = (zoom * scale).coerceIn(1f, 6f)
        val ratio = next / zoom
        val unit = next / minOf(width, height)
        val maxX = (((if (turns % 2 == 0) width else height) * unit - 1f) / 2f).coerceAtLeast(0f)
        val maxY = (((if (turns % 2 == 0) height else width) * unit - 1f) / 2f).coerceAtLeast(0f)
        return copy(zoom = next,
            x = ((x - focusX) * ratio + focusX + dx).coerceIn(-maxX, maxX),
            y = ((y - focusY) * ratio + focusY + dy).coerceIn(-maxY, maxY))
    }

    private fun span(bitmap: Bitmap) =
        if (full) maxOf(bitmap.width, bitmap.height).toFloat() else minOf(bitmap.width, bitmap.height) / zoom

    fun draw(canvas: Canvas, bitmap: Bitmap, side: Float) {
        val scale = side / span(bitmap)
        val matrix = Matrix().apply {
            setTranslate(-bitmap.width / 2f, -bitmap.height / 2f)
            postRotate(turns * 90f)
            postScale(scale, scale)
            postTranslate(side * (.5f + x), side * (.5f + y))
        }
        canvas.drawBitmap(bitmap, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
    }

    fun render(bitmap: Bitmap): Bitmap {
        val side = span(bitmap).roundToInt().coerceIn(1, 1024)
        val result = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        draw(Canvas(result), bitmap, side.toFloat())
        return result
    }
}
