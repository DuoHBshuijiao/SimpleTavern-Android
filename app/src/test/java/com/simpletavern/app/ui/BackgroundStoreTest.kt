package com.simpletavern.app.ui

import android.app.Application
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import com.simpletavern.core.model.CharacterCard
import com.simpletavern.core.model.ChatSession
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Real staging, PNG decode and filesystem transactions. Only synthetic content URIs are opened. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class BackgroundStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private val application get() = RuntimeEnvironment.getApplication()
    private fun contextAt(root: File) = object : ContextWrapper(application) {
        override fun getNoBackupFilesDir() = root
    }
    private val context by lazy { contextAt(temporary.newFolder("storage")) }
    private val store by lazy { BackgroundStore(context) }
    private val global = BackgroundTarget.Global
    private val at = "2026-11-02T00:00:00Z"
    private val card = CharacterCard("id:shared", "松子", createdAt = at, updatedAt = at, sourceNamespace = "desktop:a")
    private val role = BackgroundTarget.character(card)
    private val group = BackgroundTarget.group(ChatSession(card.id, card.id, "松子", isGroup = true,
        sourceNamespace = card.sourceNamespace, createdAt = at, updatedAt = at))
    private val empty = BackgroundRecord(null, null)

    private fun source(bytes: ByteArray): Uri {
        val uri = Uri.parse("content://local.fixture/album/${UUID.randomUUID()}")
        shadowOf(application.contentResolver).registerInputStreamSupplier(uri) { bytes.inputStream() }
        return uri
    }

    private suspend fun draft(owner: BackgroundTarget, color: Int): BackgroundDraft {
        val bitmap = Bitmap.createBitmap(8, 6, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        val out = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
        bitmap.recycle()
        return store.stage(owner, source(out.toByteArray()))
    }

    private suspend fun install(owner: BackgroundTarget, color: Int): BackgroundDraft {
        val before = store.record(owner)
        val next = draft(owner, color)
        store.commit(owner, before, BackgroundStyle(next.id), next)
        return next
    }

    private val BackgroundDraft.image get() = file.resolveSibling("${file.nameWithoutExtension}.png")
    private val BackgroundDraft.recordFile get() = file.resolveSibling("${file.name.substringBefore('-')}.json")

    private suspend fun rejected(block: suspend () -> Unit) {
        val failure = runCatching { block() }.exceptionOrNull()
        assertTrue("Expected an unsuccessful transaction or read, got $failure", failure is IOException)
    }

    @Test fun stagedImageIsInvisibleUntilCommittedAndRecordCanBeReopenedWithoutThePicker() = runBlocking {
        val draft = draft(role, Color.RED)
        assertTrue(draft.file.isFile)
        assertEquals(empty, store.record(role))
        rejected { store.pixels(role, draft.id) }
        val style = BackgroundStyle(draft.id, opacity = 0, blur = 64, x = .125f, y = .875f)
        store.commit(role, empty, style, draft)
        assertFalse(draft.file.exists())
        assertTrue(draft.image.isFile)
        draft.discard() // finishing the editor must not delete an already published image
        val reopened = BackgroundStore(context)
        val record = reopened.record(BackgroundTarget.character(card.copy(name = "改名")))
        assertEquals(style, record.style)
        assertFalse(record.broken)
        val metadata = requireNotNull(record.raw)
        assertFalse("content://" in metadata || "local.fixture" in metadata)
        assertEquals(Color.RED, reopened.pixels(role, draft.id).bitmap.getPixel(2, 3))
        val adjusted = style.copy(opacity = 100, blur = 0, x = 0f, y = 1f)
        reopened.commit(role, record, adjusted, null)
        assertEquals(adjusted, store.record(role).style)
        assertTrue(draft.image.isFile)
    }

    @Test fun equalIdsAcrossRolesGroupsAndImportSourcesCannotAdoptEachOthersDraftOrImage() = runBlocking {
        val imported = BackgroundTarget.character(card.copy(sourceNamespace = "desktop:b"))
        val staged = draft(role, Color.RED)
        for (other in listOf(global, group, imported)) {
            rejected { store.commit(other, store.record(other), BackgroundStyle(staged.id), staged) }
            assertEquals(empty, store.record(other))
            assertTrue(staged.file.isFile)
        }
        store.commit(role, empty, BackgroundStyle(staged.id), staged)
        for (other in listOf(global, group, imported)) {
            rejected { store.pixels(other, staged.id) }
            rejected { store.commit(other, empty, BackgroundStyle(staged.id), null) }
        }
        val second = install(group, Color.BLUE)
        val third = install(imported, Color.GREEN)
        store.commit(role, store.record(role), null, null)
        assertFalse(staged.image.exists())
        assertEquals(Color.BLUE, store.pixels(group, second.id).bitmap.getPixel(0, 0))
        assertEquals(Color.GREEN, store.pixels(imported, third.id).bitmap.getPixel(0, 0))
    }

    @Test fun explicitPlainSurfaceSurvivesGlobalReplacementAndResetRestoresInheritance() = runBlocking {
        val old = install(global, Color.BLUE)
        assertEquals(empty, store.record(role))
        store.commit(role, empty, BackgroundStyle(), null)
        val plain = store.record(role)
        assertNotNull(plain.raw)
        assertFalse(plain.broken)
        assertEquals(BackgroundStyle(), plain.style)
        val replacement = install(global, Color.GREEN)
        assertFalse(old.image.exists())
        assertEquals(plain, BackgroundStore(context).record(role))
        store.commit(role, plain, null, null)
        assertEquals(empty, store.record(role))
        assertEquals(replacement.id, store.record(global).style?.image)
        assertTrue(replacement.image.isFile)
    }

    @Test fun competingEditorsCannotOverwriteTheWinnerOrConsumeTheLosingDraft() = runBlocking {
        val original = install(role, Color.RED)
        val expected = store.record(role)
        val candidates = listOf(draft(role, Color.BLUE), draft(role, Color.GREEN))
        val results = candidates.map { candidate ->
            async {
                runCatching {
                    BackgroundStore(context).commit(role, expected, BackgroundStyle(candidate.id), candidate)
                }.exceptionOrNull()
            }
        }.awaitAll()
        assertEquals(1, results.count { it == null })
        assertEquals(1, results.count { it is IOException })
        val winner = candidates[results.indexOf(null)]
        val loser = candidates.single { it !== winner }
        assertFalse(original.image.exists())
        assertTrue(winner.image.isFile && !winner.file.exists())
        assertTrue(loser.file.isFile && !loser.image.exists())
        rejected { store.commit(role, expected, null, null) }
        loser.discard()
        assertFalse(loser.file.exists())
        assertEquals(winner.id, store.record(role).style?.image)
        assertTrue(winner.pixels.bitmap.sameAs(store.pixels(role, winner.id).bitmap))
    }

    @Test fun discardedMissingOrInvalidImportsLeaveTheOldImageAndNoTemporaryFiles() = runBlocking {
        val old = install(group, Color.RED)
        val expected = store.record(group)
        val canceled = draft(group, Color.GREEN)
        assertEquals(expected, BackgroundStore(context).record(group))
        assertTrue(canceled.file.isFile)
        canceled.discard()
        canceled.discard()
        rejected { store.commit(group, expected, BackgroundStyle(canceled.id), canceled) }
        rejected { store.stage(group, source(byteArrayOf(1, 2, 3))) }
        assertEquals(expected, store.record(group))
        assertEquals(Color.RED, store.pixels(group, old.id).bitmap.getPixel(0, 0))
        assertEquals(setOf(old.image, old.recordFile), old.file.parentFile!!.listFiles()!!.toSet())
    }

    @Test fun damagedRecordCanBeResetWithoutDeletingAnotherTargetsImage() = runBlocking {
        val broken = install(role, Color.BLUE)
        val good = install(global, Color.GREEN)
        val before = store.record(role)
        broken.recordFile.writeText("""{"image":"${broken.id}","opacity":101,"blur":0,"x":0.5,"y":0.5}""")
        val damaged = store.record(role)
        assertTrue(damaged.broken)
        assertNotNull(damaged.raw)
        assertNull(damaged.style)
        rejected { store.commit(role, before, null, null) }
        assertTrue(broken.image.isFile)
        store.commit(role, damaged, null, null)
        assertEquals(empty, store.record(role))
        assertFalse(broken.image.exists())
        assertEquals(Color.GREEN, store.pixels(global, good.id).bitmap.getPixel(2, 3))
    }

    @Test fun aMissingPublishedFileCannotBeReusedButMayBeReplaced() = runBlocking {
        val current = install(group, Color.RED)
        val expected = store.record(group)
        assertTrue(current.image.delete())
        rejected { store.pixels(group, current.id) }
        rejected { store.commit(group, expected, expected.style!!.copy(blur = 30), null) }
        assertEquals(expected, store.record(group))
        val next = install(group, Color.BLUE)
        assertEquals(Color.BLUE, store.pixels(group, next.id).bitmap.getPixel(0, 0))
    }

    @Test fun restartReclaimsInterruptedWritesAndOrphansButPreservesLiveAndRecoverableFiles() = runBlocking {
        val live = install(global, Color.BLUE)
        val broken = install(group, Color.GREEN)
        broken.recordFile.writeText("incomplete")
        val interrupted = draft(global, Color.RED)
        val oldRoot = interrupted.file.parentFile!!
        val restart = temporary.newFolder("restart")
        val root = restart.resolve(oldRoot.name).apply { check(mkdir()) }
        oldRoot.listFiles()!!.forEach { it.copyTo(root.resolve(it.name)) }
        val abandoned = root.resolve(interrupted.image.name).apply { writeText("orphan") }
        val writing = root.resolve("${interrupted.file.nameWithoutExtension}.writing").apply { writeText("incomplete") }
        val unrelated = root.resolve("keep.png").apply { writeText("other") }
        val recovered = BackgroundStore(contextAt(restart))
        assertEquals(live.id, recovered.record(global).style?.image)
        assertEquals(Color.BLUE, recovered.pixels(global, live.id).bitmap.getPixel(0, 0))
        assertTrue(recovered.record(group).broken)
        assertTrue(root.resolve(broken.image.name).isFile)
        assertTrue(unrelated.isFile)
        assertFalse(root.resolve(interrupted.file.name).exists())
        assertFalse(abandoned.exists() || writing.exists())
        assertTrue(interrupted.file.isFile)
        interrupted.discard()
        assertFalse(interrupted.file.exists())
    }
}
