package com.simpletavern.app.ui

import android.content.Context
import android.net.Uri
import com.simpletavern.core.model.CharacterCard
import com.simpletavern.core.model.ChatSession
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

internal data class BackgroundTarget(val key: String, val title: String, val scope: String) {
    companion object {
        val Global = BackgroundTarget("global", "页面背景", "主页与默认会话")
        fun character(card: CharacterCard) = BackgroundTarget(
            "character:${card.id.length}:${card.id}:${card.sourceNamespace.orEmpty()}", "角色背景", "${card.name} · 所有单聊"
        )
        fun group(chat: ChatSession) = BackgroundTarget(
            "group:${chat.id.length}:${chat.id}:${chat.sourceNamespace.orEmpty()}", "群聊背景", chat.title.ifBlank { "当前群聊" }
        )
    }
}

// A null record inherits. An explicit record with no image opts out even if the global image changes.
internal data class BackgroundStyle(
    val image: String? = null,
    val opacity: Int = 30,
    val blur: Int = 0,
    val x: Float = .5f,
    val y: Float = .5f,
) {
    init {
        require(image == null || UUID.fromString(image).toString() == image)
        require(opacity in 0..100 && blur in 0..64 && x in 0f..1f && y in 0f..1f)
    }
}

internal data class BackgroundRecord(val raw: String?, val style: BackgroundStyle?) {
    val broken get() = raw != null && style == null
}

internal data class BackgroundDraft(val id: String, val pixels: BackgroundPixels, val file: File) {
    suspend fun discard() = withContext(NonCancellable + Dispatchers.IO) { file.delete() }
}

/** One small, atomically replaced record owns each image. No picker URI or source metadata is retained. */
internal class BackgroundStore(private val context: Context) {
    private companion object {
        val lock = Mutex()
        val cleaned = mutableSetOf<File>()
        val generated = Regex("([0-9a-f]{64})-([0-9a-f-]{36})\\.(pending|png|writing)")
    }

    private fun folder(): File {
        val root = context.noBackupFilesDir.resolve("page-art-v1")
        if (!root.isDirectory && !root.mkdirs()) throw IOException("无法打开背景目录")
        // Recover interrupted imports and replaced images once per process, before creating any drafts.
        if (cleaned.add(root)) {
            root.listFiles()?.forEach { file ->
                val (key, id, ext) = generated.matchEntire(file.name)?.destructured ?: return@forEach
                if (ext != "png" || runCatching {
                        val record = read(root.resolve("$key.json"))
                        !record.broken && record.style?.image != id
                    }.getOrDefault(false)
                ) file.delete()
            }
        }
        return root
    }

    private fun prefix(target: BackgroundTarget): String =
        MessageDigest.getInstance("SHA-256").digest(target.key.toByteArray()).joinToString("") {
            (it.toInt() and 255).toString(16).padStart(2, '0')
        }

    private fun read(file: File): BackgroundRecord {
        if (!file.exists()) return BackgroundRecord(null, null)
        val raw = file.readText()
        val style = runCatching {
            val json = JSONObject(raw)
            BackgroundStyle(json.optString("image").takeIf { it.isNotEmpty() }, json.getInt("opacity"),
                json.getInt("blur"), json.getDouble("x").toFloat(), json.getDouble("y").toFloat())
        }.getOrNull()
        return BackgroundRecord(raw, style)
    }

    suspend fun record(target: BackgroundTarget) = withContext(Dispatchers.IO) {
        lock.withLock { read(folder().resolve("${prefix(target)}.json")) }
    }

    suspend fun stage(target: BackgroundTarget, uri: Uri): BackgroundDraft {
        val id = UUID.randomUUID().toString()
        var pending: File? = null
        try {
            return withContext(Dispatchers.IO) {
                val file = lock.withLock { folder().resolve("${prefix(target)}-$id.pending") }
                pending = file
                BackgroundDraft(id, importBackground(context, uri, file), file)
            }
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) { pending?.delete() }
            throw error
        }
    }

    suspend fun pixels(target: BackgroundTarget, image: String): BackgroundPixels = withContext(Dispatchers.IO) {
        require(UUID.fromString(image).toString() == image)
        val file = lock.withLock { folder().resolve("${prefix(target)}-$image.png") }
        loadBackground(file)
    }

    suspend fun commit(target: BackgroundTarget, expected: BackgroundRecord, style: BackgroundStyle?, draft: BackgroundDraft?) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val root = folder()
                val key = prefix(target)
                val file = root.resolve("$key.json")
                val current = read(file)
                if (current != expected) throw IOException("背景已在别处更改，请退出后重新打开")
                val old = current.style?.image
                val image = style?.image
                val changed = image != null && image != old
                val dest = root.resolve("$key-$image.png")
                if (changed && (draft == null || draft.id != image || draft.file != root.resolve("$key-$image.pending") ||
                        !draft.file.isFile || dest.exists())) throw IOException("请重新选择图片")
                if (!changed && image != null && !dest.isFile) throw IOException("背景文件已丢失，请重新选择图片")
                if (style == null) {
                    if (file.exists() && !file.delete()) throw IOException("无法移除背景")
                } else {
                    val temp = root.resolve("$key-${UUID.randomUUID()}.writing")
                    val json = JSONObject().put("image", image).put("opacity", style.opacity).put("blur", style.blur)
                        .put("x", style.x.toDouble()).put("y", style.y.toDouble()).toString()
                    try {
                        temp.outputStream().use { it.write(json.toByteArray()); it.fd.sync() }
                        if (changed && !draft!!.file.renameTo(dest)) throw IOException("背景图片保存失败")
                        try {
                            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                        } catch (e: IOException) {
                            if (changed) dest.renameTo(draft!!.file)
                            throw IOException("背景设置保存失败", e)
                        }
                    } finally {
                        temp.delete()
                    }
                }
                if (old != image && old != null) root.resolve("$key-$old.png").delete()
                if (current.broken) root.listFiles()?.forEach {
                    if (it.name.startsWith("$key-") && it.extension == "png" && it != dest && generated.matches(it.name)) it.delete()
                }
                Unit
            }
        }
}
