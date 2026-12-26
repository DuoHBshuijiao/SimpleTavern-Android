package com.simpletavern.app.ui

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import com.simpletavern.app.stage.ledger.Ledger
import com.simpletavern.app.stage.ledger.LedgerButton
import com.simpletavern.app.stage.ledger.LedgerButtons
import com.simpletavern.app.stage.ledger.LedgerNote
import com.simpletavern.app.stage.pages.ReaderPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption

private const val MAX_FONT_MIB = 32
private const val MAX_FONT_BYTES = MAX_FONT_MIB * 1024L * 1024L
private class InvalidFont(message: String) : IOException(message)

/** The source URI and its display name are never persisted. All I/O runs off the UI thread. */
internal class ReadingFontFile(private val target: File) {
    private fun checkFont(file: File) {
        val size = file.length()
        if (size > MAX_FONT_BYTES) throw InvalidFont("字体文件超过 $MAX_FONT_MIB MB，请选择较小的文件。")
        val valid = size >= 12 && RandomAccessFile(file, "r").use {
            val signature = it.readInt()
            val tables = it.readUnsignedShort()
            // Single-face TrueType (1.0 or 'true') or OpenType ('OTTO'), with a complete table directory.
            (signature == 0x00010000 || signature == 0x74727565 || signature == 0x4f54544f) &&
                tables > 0 && 12L + tables * 16L <= size
        }
        if (!valid) throw InvalidFont("请选择完整的 TTF 或 OTF 字体文件。")
    }

    fun <T : Any> load(decode: (File) -> T?): T? {
        if (!target.exists()) return null
        checkFont(target)
        return decode(target) ?: throw InvalidFont("无法加载已保存的字体，请重新选择。")
    }

    fun <T : Any> install(input: InputStream, decode: (File) -> T?): T {
        var pending: File? = null
        try {
            val temp = input.use { source ->
                val staging = File.createTempFile("reading-", ".tmp", target.parentFile)
                pending = staging
                staging.outputStream().use { output ->
                    val buffer = ByteArray(32 * 1024)
                    var total = 0L
                    while (true) {
                        val n = source.read(buffer)
                        if (n < 0) break
                        if (n == 0) throw IOException("Empty font stream read")
                        total += n
                        if (total > MAX_FONT_BYTES) throw InvalidFont("字体文件超过 $MAX_FONT_MIB MB，请选择较小的文件。")
                        output.write(buffer, 0, n)
                    }
                }
                staging
            }
            checkFont(temp)
            val result = decode(temp) ?: throw InvalidFont("Android 无法读取这款字体，请换一个文件。")
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return result
        } finally {
            pending?.delete()
        }
    }

    fun remove() { Files.deleteIfExists(target.toPath()) }
}

/** One app-private font shared by every message and reading view. Only one operation may publish at a time. */
private object ReadingFontCache {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    var ready by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var family by mutableStateOf<FontFamily?>(null)
    var invalidCopy by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)

    private fun decode(file: File): FontFamily? = Typeface.Builder(file).build()?.let { FontFamily(it) }

    fun update(context: Context, source: Uri? = null, remove: Boolean = false) {
        if (busy || (ready && source == null && !remove)) return
        val app = context.applicationContext
        busy = true
        error = null
        scope.launch {
            try {
                family = withContext(Dispatchers.IO) {
                    val file = ReadingFontFile(File(app.noBackupFilesDir, "reading-font.sfnt"))
                    when {
                        remove -> { file.remove(); null }
                        source != null -> file.install(app.contentResolver.openInputStream(source) ?: throw IOException(), ::decode)
                        else -> file.load(::decode)
                    }
                }
                invalidCopy = false
                if (source != null) ReaderPrefs.setReading(app, face = "local")
                if (remove || (family == null && ReaderPrefs.typeface == "local")) ReaderPrefs.setReading(app, face = "sans")
            } catch (e: Exception) {
                if (source == null && !remove) invalidCopy = true
                error = (e as? InvalidFont)?.message ?: if (remove) "未能移除字体，请重试。" else "无法读取字体，请检查文件后重试。"
            } finally {
                ready = true
                busy = false
            }
        }
    }
}

@Composable
internal fun localReadingFont(): FontFamily? {
    if (!ReadingFontCache.ready) {
        val context = LocalContext.current
        LaunchedEffect(Unit) { ReadingFontCache.update(context) }
    }
    return ReadingFontCache.family
}

@Composable
internal fun LocalFontPicker() {
    val context = LocalContext.current
    val family = localReadingFont()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) ReadingFontCache.update(context, source = uri)
    }
    val available = !ReadingFontCache.busy
    LedgerButtons {
        if (family != null) LedgerButton("本机字体", enabled = available, selected = ReaderPrefs.typeface == "local") {
            ReaderPrefs.setReading(context, face = "local")
        }
        LedgerButton(if (family == null) "选择字体" else "更换字体", enabled = available) {
            picker.launch(arrayOf("font/*", "application/font-sfnt", "application/x-font-ttf", "application/x-font-opentype", "application/octet-stream"))
        }
        if (family != null || ReadingFontCache.invalidCopy) LedgerButton("移除字体", danger = true, enabled = available) {
            ReadingFontCache.update(context, remove = true)
        }
    }
    LedgerNote(if (!available) "正在处理字体…" else "支持 TTF、OTF，最大 $MAX_FONT_MIB MB。移除时仅删除应用内副本，并切回系统字体。")
    ReadingFontCache.error?.let { BasicText(it, style = Ledger.error) }
}
