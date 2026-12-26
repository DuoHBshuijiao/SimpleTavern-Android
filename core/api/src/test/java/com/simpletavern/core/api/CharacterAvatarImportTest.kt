package com.simpletavern.core.api

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.util.Base64
import java.util.zip.CRC32
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], manifest = Config.NONE, application = Application::class)
class CharacterAvatarImportTest {
    private lateinit var core: SimpleTavernCore
    private lateinit var db: AppDatabase
    private val at = "2026-10-01T00:00:00Z"
    private val target = CharacterCard("old", "Existing", firstMessage = "Hello", description = "Keep this",
        createdAt = at, updatedAt = at, extraJson = """{"keep":"mine"}""")
    private val card = """{"name":"private-card","first_mes":"hidden","character_book":{"name":"private-book",
        "entries":[{"content":"secret"}]}}""".toByteArray()
    private val uri = Uri.parse("content://test/card.png")
    private val resolver get() = shadowOf(RuntimeEnvironment.getApplication().contentResolver)
    private fun <T> io(block: suspend () -> T) = runBlocking(Dispatchers.IO) { withTimeout(15_000) { block() } }
    @Before fun open() {
        FakeAndroidKeyStore.install()
        for (type in listOf(SimpleTavernCore::class.java, AppDatabase::class.java))
            type.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        db = AppDatabase.get(app)
        io { core.onProcessStart(); core.saveCharacter(target) }
    }
    @After fun close() {
        io { core.scope.coroutineContext.job.cancelAndJoin() }
        db.close()
    }

    private fun png(width: Int = 24): ByteArray {
        val bitmap = Bitmap.createBitmap(width, 18, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val raw = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bitmap.recycle()
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { data ->
            data.write(raw, 0, 33)
            fun text(key: String, value: String) {
                val chunk = "tEXt$key\u0000$value".toByteArray()
                data.writeInt(chunk.size - 4)
                data.write(chunk)
                data.writeInt(CRC32().apply { update(chunk) }.value.toInt())
            }
            text("chara", Base64.getEncoder().encodeToString(card))
            text("Author", "private-author")
            data.write(raw, 33, raw.size - 33)
            data.writeBytes("private-trailer")
        }
        return out.toByteArray()
    }
    private suspend fun preview(bytes: ByteArray): CharacterCardImportDraft {
        resolver.registerInputStreamSupplier(uri) { bytes.inputStream() }
        return core.previewCharacterCardImport(uri).also {
            resolver.registerInputStreamSupplier(uri) { error("Must not reopen the URI") }
        }
    }
    private fun files() = core.paths.attachments.listFiles().orEmpty().map { it.name }.toSet()

    @Test fun onlySanitizedPixelsReachStorageAndTheOriginalSourceAndStoryArePreserved() = io {
        val book = WorldBook("book", "My book", createdAt = at, updatedAt = at)
        core.saveWorldBook(book)
        val chat = core.createChat(target.id, useOpeningMessage = false)
        val memory = core.createScenario(target.id, "Keep", "unchanged memory")
        val old = target.copy(sourceNamespace = "simple_tavern:backup", sourceId = "source-card",
            attachedWorldBookIds = listOf(book.id))
        core.saveCharacter(old)
        val before = files()
        val draft = preview(png())
        assertNotNull(draft.preview.worldBook)
        val image = core.previewCharacterAvatar(draft)
        assertFalse(image.bitmap.isMutable)
        assertEquals(Color.RED, image.bitmap.getPixel(3, 4))
        assertEquals(before, files())
        val saved = core.commitCharacterAvatar(image, old)
        val actual = core.getCharacter(target.id)
        assertEquals(old.copy(avatarRelativePath = saved.relativePath, updatedAt = actual.updatedAt), actual)
        assertNotEquals(at, actual.updatedAt)
        assertEquals(listOf(actual), core.listCharacters())
        assertEquals(listOf(book), core.listWorldBooks())
        assertEquals(chat, core.getChat(chat.id))
        assertEquals(memory, core.getScenario(memory.id))
        assertFalse(saved.modelVisible)
        assertEquals("avatar.png", saved.filename)
        val bytes = core.getAvatarFile(saved.relativePath).readBytes()
        val text = bytes.toString(Charsets.ISO_8859_1)
        listOf("tEXt", "iTXt", "zTXt", "eXIf", "private-author", "private-trailer", "private-card").forEach {
            assertFalse(text.contains(it))
        }
        assertEquals(Color.RED, BitmapFactory.decodeByteArray(bytes, 0, bytes.size).getPixel(3, 4))
        assertTrue(runCatching { preview(bytes) }.exceptionOrNull() is StError.Validation)
    }

    @Test fun invalidImagesAndMissingPngCannotPublishAnything() = io {
        val untouched = files()
        val raw = png()
        val damaged = raw.clone()
        val data = damaged.toString(Charsets.ISO_8859_1).indexOf("IDAT")
        damaged[data + 4] = 0
        val huge = raw.clone().also { ByteBuffer.wrap(it).putInt(16, 50_000) }
        val missingRow = raw.clone().also {
            ByteBuffer.wrap(it).putInt(20, 19).putInt(29, CRC32().apply { update(it, 12, 17) }.value.toInt())
        }
        for (sample in listOf(card, damaged, huge, missingRow, raw.copyOf(raw.size - 28))) {
            val draft = preview(sample)
            assertTrue(runCatching { core.previewCharacterAvatar(draft) }.exceptionOrNull() is StError.Validation)
        }
        assertEquals(untouched, files())
        assertEquals(target, core.getCharacter(target.id))
    }

    @Test fun staleAndDeletedTargetsRollBackBothFileAndAttachment() = io {
        val image = core.previewCharacterAvatar(preview(png(3072)))
        assertTrue(image.bitmap.width <= 1536)
        val before = files()
        val rows = db.attachments().all()
        val changed = target.copy(sourceNamespace = "rikka_hub:backup", sourceId = "different")
        core.saveCharacter(changed)
        assertTrue(runCatching { core.commitCharacterAvatar(image, target) }.exceptionOrNull() is StError.Conflict)
        assertEquals(changed, core.getCharacter(target.id))
        db.characters().delete(target.id)
        assertTrue(runCatching { core.commitCharacterAvatar(image, changed) }.exceptionOrNull() is StError.NotFound)
        assertEquals(before, files())
        assertEquals(rows, db.attachments().all())
        assertNull(db.characters().get(target.id))
    }

    @Test fun aSharedOldImageSurvivesReplacementAndOnlyBecomesCleanableAfterUnbinding() = io {
        val image = core.previewCharacterAvatar(preview(png()))
        val first = core.commitCharacterAvatar(image, target)
        val old = core.getCharacter(target.id)
        val other = old.copy(id = "other")
        core.saveCharacter(other)
        val second = core.commitCharacterAvatar(image, old)
        assertNotEquals(first.relativePath, second.relativePath)
        for (id in listOf(first.id, second.id)) db.attachments().upsert(
            db.attachments().get(id)!!.copy(createdAt = "2000-01-01T00:00:00Z"))
        assertEquals(0, core.cleanUnusedAttachments(true).files)
        assertTrue(core.getAvatarFile(first.relativePath).isFile)
        core.clearCharacterAvatar(other.id)
        assertEquals(1, core.cleanUnusedAttachments(true).files)
        assertTrue(core.getAvatarFile(second.relativePath).isFile)
    }

    @Test fun historicalSpeakerKeepsTheOldAvatarUntilItsLastReferenceIsGone() = io {
        val image = core.previewCharacterAvatar(preview(png()))
        val first = core.commitCharacterAvatar(image, target)
        val chat = core.createChat(target.id, useOpeningMessage = false)
        val message = core.appendManualMessage(chat.id, ChatRole.assistant, "The original speaker", null)
        assertEquals(first.relativePath, message.selected?.senderAvatar)
        val second = core.commitCharacterAvatar(image, core.getCharacter(target.id))
        val firstRow = db.attachments().get(first.id)!!
        db.attachments().upsert(firstRow.copy(createdAt = "2000-01-01T00:00:00Z"))
        assertEquals(0, core.cleanUnusedAttachments(true).files)
        assertEquals(first.relativePath, core.pageMessages(chat.id, 1, 0).single().selected?.senderAvatar)
        assertTrue(core.getAvatarFile(first.relativePath).isFile)
        core.deleteChat(chat.id)
        assertEquals(0, core.cleanUnusedAttachments(false).files)
        assertEquals(1, core.cleanUnusedAttachments(true).files)
        assertNull(db.attachments().get(first.id))
        assertTrue(core.getAvatarFile(second.relativePath).isFile)
    }

    @Test fun fullImportStillCreatesAnIndependentCardAndWorldBook() = io {
        val raw = png()
        val result = core.commitCharacterCardImport(preview(raw))
        assertEquals(target, core.getCharacter(target.id))
        assertEquals("private-card", result.character.name)
        assertNotNull(result.worldBook)
        assertArrayEquals(raw, core.getAvatarFile(result.avatar!!.relativePath).readBytes())
    }
}
