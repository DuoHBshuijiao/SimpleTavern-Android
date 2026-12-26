package com.simpletavern.app.ui

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.IntBuffer
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Relative luminance of visible sRGB pixels, weighted by alpha. Opacity is the mean alpha. */
internal data class BackgroundPixels(val bitmap: Bitmap, val luminance: Float, val opacity: Float)

private const val MAX_FILE_BYTES = 32L * 1024 * 1024
private const val MAX_EDGE = 2560
private const val MAX_PIXELS = 3_200_000
private val decoder = Mutex()
private val blurWorker = Mutex()
private class BackgroundError(message: String) : IOException(message)

private suspend inline fun <T> imageOperation(block: () -> T): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    currentCoroutineContext().ensureActive()
    if (failure is BackgroundError) throw failure
    throw IOException("背景图片读取失败，请重新选择本地图片", failure)
} catch (_: OutOfMemoryError) {
    throw BackgroundError("背景图片占用内存过多，请换一张较小的图片")
}

/** The caller owns the empty staging file and publishes it only after confirmation. */
internal suspend fun importBackground(context: Context, uri: Uri, target: File): BackgroundPixels =
    withContext(Dispatchers.IO) {
        decoder.withLock {
            imageOperation {
                if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority.isNullOrBlank())
                    throw BackgroundError("背景图片需要从本地选择")
                if (target.exists() && (!target.isFile || target.length() != 0L))
                    throw BackgroundError("背景图片暂存文件已被占用")
                // Read the grant exactly once. Even a provider that changes its data between opens
                // cannot swap in larger dimensions. The store cleans interrupted drafts on startup.
                var written = false
                var owned: BackgroundPixels? = null
                try {
                    val source = context.contentResolver.openInputStream(uri)
                        ?: throw BackgroundError("背景图片无法打开，请重新选择")
                    source.use { input ->
                        target.outputStream().use { output ->
                            val buffer = ByteArray(32 * 1024)
                            var bytes = 0L
                            while (true) {
                                ensureActive()
                                val count = input.read(buffer)
                                if (count < 0) break
                                if (count == 0) throw BackgroundError("背景图片内容不完整")
                                bytes += count
                                if (bytes > MAX_FILE_BYTES) throw BackgroundError("背景图片不能超过 32 MiB")
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                    val pixels = readPixels(target)
                    owned = pixels
                    ensureActive()
                    // Truncate the private draft before saving pixels. Only the new PNG is published.
                    target.outputStream().use { file ->
                        file.buffered().use { output ->
                            if (!pixels.bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                                throw BackgroundError("背景图片保存失败")
                            output.flush()
                            file.fd.sync()
                        }
                    }
                    ensureActive()
                    written = true
                    pixels
                } finally {
                    if (!written) {
                        owned?.bitmap?.recycle()
                        target.delete()
                    }
                }
            }
        }
    }

internal suspend fun loadBackground(file: File): BackgroundPixels = withContext(Dispatchers.IO) {
    decoder.withLock { imageOperation { readPixels(file) } }
}

private suspend fun readPixels(file: File): BackgroundPixels {
    if (!file.isFile || file.length() !in 1..MAX_FILE_BYTES) throw BackgroundError("背景图片丢失或大小无效")
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    file.inputStream().use { BitmapFactory.decodeStream(it, null, bounds) }
    if (bounds.outMimeType !in setOf("image/jpeg", "image/png", "image/webp"))
        throw BackgroundError("背景图片无法识别，请选择 JPEG、PNG 或 WebP")
    val sample = backgroundSample(bounds.outWidth, bounds.outHeight)
    // Some Android decoders return a bitmap with missing rows for a truncated image.
    RandomAccessFile(file, "r").use { input ->
        val size = input.length()
        val complete = size >= 12 && when (bounds.outMimeType) {
            "image/png" -> {
                input.seek(size - 12)
                input.readInt() == 0 && input.readInt() == 0x49454e44 && input.readInt() == 0xae426082.toInt()
            }
            "image/webp" -> {
                input.seek(4)
                Integer.reverseBytes(input.readInt()).toLong() + 8 == size
            }
            else -> {
                input.seek(size - 2)
                input.readUnsignedShort() == 0xffd9
            }
        }
        if (!complete) throw BackgroundError("背景图片内容不完整，请换一张图片")
    }
    currentCoroutineContext().ensureActive()
    val orientation = try {
        file.inputStream().use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
    } catch (_: IOException) {
        ExifInterface.ORIENTATION_NORMAL
    }
    val options = BitmapFactory.Options().apply {
        inSampleSize = sample
        inScaled = false
        inPreferredConfig = Bitmap.Config.ARGB_8888
        inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
    }
    currentCoroutineContext().ensureActive()
    val decoded = file.inputStream().use { BitmapFactory.decodeStream(it, null, options) }
        ?: throw BackgroundError("背景图片解码失败，请换一张图片")
    var owned = decoded
    var ready = false
    try {
        currentCoroutineContext().ensureActive()
        owned = normalize(decoded, orientation)
        if (owned !== decoded) decoded.recycle()
        val result = measure(owned)
        ready = true
        return result
    } finally {
        if (!ready) owned.recycle()
    }
}

/** Bound the first allocation, including very wide or very tall photos. */
internal fun backgroundSample(width: Int, height: Int): Int {
    if (width !in 1..32768 || height !in 1..32768 || width.toLong() * height > 128_000_000L)
        throw BackgroundError("背景图片尺寸无效或过大，请先缩小图片")
    var sample = 1
    while (true) {
        val w = (width + sample - 1) / sample
        val h = (height + sample - 1) / sample
        if (maxOf(w, h) <= 4096 && w * h <= 4_800_000) return sample
        sample *= 2
    }
}

private fun normalize(image: Bitmap, orientation: Int): Bitmap {
    val width = image.width
    val height = image.height
    val scale = minOf(1.0, MAX_EDGE.toDouble() / maxOf(width, height),
        sqrt(MAX_PIXELS.toDouble() / (width.toLong() * height)))
    val w = (width * scale).toInt().coerceAtLeast(1)
    val h = (height * scale).toInt().coerceAtLeast(1)
    if (w == width && h == height && orientation !in 2..8 && image.config == Bitmap.Config.ARGB_8888) return image
    // Combine the EXIF transform and final resize instead of allocating a full-size rotated copy.
    val matrix = Matrix().apply {
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { setRotate(90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { setRotate(-90f); postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> setRotate(-90f)
        }
        preScale(w.toFloat() / width, h.toFloat() / height)
    }
    return Bitmap.createBitmap(image, 0, 0, width, height, matrix, true)
}

private val linearChannel = DoubleArray(256) {
    val value = it / 255.0
    if (value <= .04045) value / 12.92 else ((value + .055) / 1.055).pow(2.4)
}

private suspend fun measure(image: Bitmap): BackgroundPixels {
    val width = image.width
    val height = image.height
    val buffer = IntArray(width * 16)
    var alpha = 0L
    var light = 0.0
    for (y in 0 until height step 16) {
        currentCoroutineContext().ensureActive()
        val lines = minOf(height - y, 16)
        image.getPixels(buffer, 0, width, 0, y, width, lines)
        for (i in 0 until width * lines) {
            val pixel = buffer[i]
            val a = pixel ushr 24
            alpha += a
            light += a * (.2126 * linearChannel[(pixel ushr 16) and 255] +
                .7152 * linearChannel[(pixel ushr 8) and 255] + .0722 * linearChannel[pixel and 255])
        }
    }
    return BackgroundPixels(image, (light / alpha.coerceAtLeast(1)).toFloat(), alpha / (255f * width * height))
}

/**
 * Works from the decoded original at every slider position. The caller may still be drawing it.
 * Three separable box filters approximate a Gaussian, including on Android 8. A larger radius can
 * be evaluated at a lower resolution. Each pass uses a rolling sum with clamped edges.
 */
internal suspend fun softenBackground(image: Bitmap, radius: Int): Bitmap {
    require(radius in 0..64)
    currentCoroutineContext().ensureActive()
    if (radius == 0) return image
    return withContext(Dispatchers.Default) {
        blurWorker.withLock {
            imageOperation {
                // Leave room for rounding within the 800k budget. Avoid turning narrow panoramas
                // into a one-pixel strip whose aspect ratio changes with each slider position.
                val detail = maxOf(5.0 / radius, 32.0 / minOf(image.width, image.height))
                val scale = minOf(1.0, detail, sqrt(796_000.0 / (image.width.toLong() * image.height)))
                val w = (image.width * scale).roundToInt().coerceAtLeast(1)
                val h = (image.height * scale).roundToInt().coerceAtLeast(1)
                ensureActive()
                val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                var ready = false
                try {
                    Canvas(result).drawBitmap(image, null, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
                    ensureActive()
                    // Raw ARGB_8888 storage is premultiplied. Averaging all four channels together
                    // preserves the colour of translucent edges instead of mixing in transparent black.
                    val stride = result.rowBytes / 4
                    val data = IntArray(stride * h)
                    val temp = IntArray(w * h)
                    result.copyPixelsToBuffer(IntBuffer.wrap(data))
                    val sigma = radius * scale
                    // A box of radius r contributes variance r * (r + 1) / 3 on each axis.
                    val low = ((sqrt(1 + 4 * sigma * sigma) - 1) / 2).toInt()
                    val wider = (3 * (sigma * sigma - low * (low + 1)) / (2 * (low + 1))).roundToInt()
                        .coerceIn(if (low == 0) 1 else 0, 3)
                    repeat(3) { step ->
                        val r = low + if (step < wider) 1 else 0
                        if (r > 0) {
                            val span = 2 * r + 1
                            val average = IntArray(255 * span + 1) { (it + r) / span }
                            blurAndTranspose(data, stride, temp, h, w, h, r, average)
                            blurAndTranspose(temp, h, data, stride, h, w, r, average)
                        }
                    }
                    ensureActive()
                    result.copyPixelsFromBuffer(IntBuffer.wrap(data))
                    ensureActive()
                    ready = true
                    result
                } finally {
                    if (!ready) result.recycle()
                }
            }
        }
    }
}

private suspend fun blurAndTranspose(
    source: IntArray, sourceStride: Int, output: IntArray, outputStride: Int,
    width: Int, height: Int, radius: Int, average: IntArray,
) {
    val context = currentCoroutineContext()
    for (y in 0 until height) {
        if (y % 8 == 0) context.ensureActive()
        val first = y * sourceStride
        var a = 0
        var b = 0
        var c = 0
        var d = 0
        for (offset in -radius..radius) {
            val value = source[first + offset.coerceIn(0, width - 1)]
            a += value ushr 24
            b += value ushr 16 and 255
            c += value ushr 8 and 255
            d += value and 255
        }
        for (x in 0 until width) {
            output[x * outputStride + y] = (average[a] shl 24) or (average[b] shl 16) or
                (average[c] shl 8) or average[d]
            val add = source[first + minOf(width - 1, x + radius + 1)]
            val remove = source[first + maxOf(0, x - radius)]
            a += (add ushr 24) - (remove ushr 24)
            b += (add ushr 16 and 255) - (remove ushr 16 and 255)
            c += (add ushr 8 and 255) - (remove ushr 8 and 255)
            d += (add and 255) - (remove and 255)
        }
    }
}
