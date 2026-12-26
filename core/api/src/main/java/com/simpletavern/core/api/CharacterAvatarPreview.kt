package com.simpletavern.core.api

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import com.simpletavern.core.model.StError
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The UI displays the same immutable pixels that will be saved. No URI, card fields or source chunks. */
class CharacterAvatarPreview private constructor(val bitmap: Bitmap) {
    internal suspend fun encode(): ByteArray = withContext(Dispatchers.Default) {
        if (bitmap.isRecycled) throw StError.Validation("头像预览已失效，请重新选择。")
        val output = ByteArrayOutputStream()
        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) throw StError.Validation("无法保存头像。")
        ensureActive()
        output.toByteArray()
    }

    companion object {
        private val decodeLock = Mutex()
        private const val MAX_EDGE = 8192
        private const val MAX_PIXELS = 24_000_000L
        private const val AVATAR_EDGE = 1536

        internal suspend fun prepare(draft: CharacterCardImportDraft): CharacterAvatarPreview =
            withContext(Dispatchers.Default) {
                val bytes = draft.pngBytes
                if (bytes == null || draft.preview.sourceFormat != "png" || !draft.preview.hasEmbeddedAvatar)
                    throw StError.Validation("这张角色卡没有内嵌头像。")
                decodeLock.withLock {
                    val edge = validateImage(bytes)
                    var sample = 1
                    while (edge > sample * AVATAR_EDGE) sample *= 2
                    val options = BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                        inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
                    }
                    ensureActive()
                    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: damaged()
                    if (bitmap.isMutable || bitmap.width !in 1..AVATAR_EDGE || bitmap.height !in 1..AVATAR_EDGE) {
                        bitmap.recycle()
                        damaged()
                    }
                    CharacterAvatarPreview(bitmap)
                }
            }

        private fun damaged(): Nothing = throw StError.Validation("角色卡中的头像不完整或已损坏。")

        /** A valid zlib trailer alone cannot rule out missing scanlines. Include the filter byte per row. */
        private fun scanlineBytes(header: ByteBuffer, width: Int, height: Int): Long {
            val depth = header.get().toInt()
            val channels = when (header.get().toInt()) {
                0, 3 -> 1
                2 -> 3
                4 -> 2
                6 -> 4
                else -> damaged()
            }
            if (depth !in setOf(1, 2, 4, 8, 16) || header.short.toInt() != 0) damaged()
            fun pass(x: Int, y: Int, dx: Int, dy: Int): Long {
                if (width <= x || height <= y) return 0L
                val columns = (width - x + dx - 1) / dx
                val rows = (height - y + dy - 1) / dy
                return ((columns * channels * depth + 7L) / 8L + 1) * rows
            }
            return when (header.get().toInt()) {
                0 -> pass(0, 0, 1, 1)
                // Adam7's seven independently packed passes.
                1 -> pass(0, 0, 8, 8) + pass(4, 0, 8, 8) + pass(0, 4, 4, 8) + pass(2, 0, 4, 4) +
                    pass(0, 2, 2, 4) + pass(1, 0, 2, 2) + pass(0, 1, 1, 2)
                else -> damaged()
            }
        }

        // The card decoder deliberately accepts a readable tEXt chunk even when the image is incomplete.
        // BitmapFactory can also return partial pixels. Check the image envelope and IDAT stream first.
        private suspend fun validateImage(bytes: ByteArray): Int {
            val data = ByteBuffer.wrap(bytes)
            if (bytes.size < 45 || data.long != 0x89504e470d0a1a0aUL.toLong()) damaged()
            if (data.int != 13 || data.int != 0x49484452) damaged() // IHDR
            val width = data.int
            val height = data.int
            if (width <= 0 || height <= 0) damaged()
            if (maxOf(width, height) > MAX_EDGE || width.toLong() * height > MAX_PIXELS)
                throw StError.Validation("头像过大，请使用单边不超过 8192 像素、总计不超过 2400 万像素的图片。")
            val expectedBytes = scanlineBytes(data, width, height)
            val crc = CRC32()
            val inflater = Inflater()
            val buffer = ByteArray(32 * 1024)
            val context = currentCoroutineContext()
            try {
                data.position(8)
                while (data.remaining() >= 12) {
                    context.ensureActive()
                    val size = data.int
                    if (size < 0 || size > data.remaining() - 8) damaged()
                    val type = data.int
                    val offset = data.position()
                    data.position(offset + size)
                    val checksum = data.int
                    if (type and 0x20000000 == 0) { // critical image chunks
                        crc.reset()
                        crc.update(bytes, offset - 4, size + 4)
                        if (crc.value.toInt() != checksum) damaged()
                    }
                    when (type) {
                        0x49484452 -> if (offset != 16) damaged()
                        0x49444154 -> { // IDAT
                            inflater.setInput(bytes, offset, size)
                            while (!inflater.needsInput() && !inflater.finished()) {
                                context.ensureActive()
                                val count = inflater.inflate(buffer)
                                if (inflater.bytesWritten > expectedBytes ||
                                    count == 0 && !inflater.finished() && !inflater.needsInput()) damaged()
                            }
                            if (inflater.remaining != 0) damaged()
                        }
                        0x49454e44 -> { // IEND
                            if (size != 0 || !inflater.finished() || inflater.bytesWritten != expectedBytes) damaged()
                            return maxOf(width, height)
                        }
                    }
                }
                damaged()
            } catch (_: DataFormatException) {
                damaged()
            } finally {
                inflater.end()
            }
        }
    }
}
