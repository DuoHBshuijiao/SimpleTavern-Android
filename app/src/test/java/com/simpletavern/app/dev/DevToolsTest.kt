package com.simpletavern.app.dev

import android.app.Application
import android.net.Uri
import android.os.Looper
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.model.CharacterCard
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** The test bench's own machinery: snapshots load back what was saved, and test data with a key is refused. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class DevToolsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val at = "2026-11-02T00:00:00Z"

    @Before fun open() {
        FakeAndroidKeyStore.install()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        reset()
    }

    private fun reset() = listOf(SimpleTavernCore::class.java, AppDatabase::class.java).forEach {
        it.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
    }

    private fun <T> onCore(block: suspend (SimpleTavernCore) -> T): T {
        val core = SimpleTavernCore.get(app)
        val job = CoroutineScope(Dispatchers.Default).async { withTimeout(20_000) { core.onProcessStart(); block(core) } }
        while (!job.isCompleted) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(2) }
        return runBlocking { job.await() }
    }

    /** What a restart does: the backend lets go of the database, the pending work runs, a new backend opens it. */
    private fun restart() {
        AppDatabase.get(app).close()
        reset()
        DevSnapshots.applyPending(app)
    }

    @Test fun aSnapshotLoadsBackWhatWasSaved() {
        onCore { it.saveCharacter(CharacterCard("kept", "留下的", createdAt = at, updatedAt = at)) }
        File(app.filesDir, "st/attachments/a.txt").apply { parentFile!!.mkdirs(); writeText("saved") }
        val snap = DevSnapshots.create(app, "手动", 0)
        onCore { it.saveCharacter(CharacterCard("later", "之后的", createdAt = at, updatedAt = at)) }
        File(app.filesDir, "st/attachments/a.txt").writeText("changed")
        File(app.filesDir, "st/attachments/b.txt").writeText("new")
        File(app.filesDir, "st/credentials/keep.bin").apply { parentFile!!.mkdirs(); writeText("key") }

        DevSnapshots.scheduleRestore(app, snap.id)
        restart()

        assertEquals(listOf("kept"), onCore { it.listCharacters().map { c -> c.id } })
        assertEquals("saved", File(app.filesDir, "st/attachments/a.txt").readText())
        assertFalse("files made after the snapshot are gone", File(app.filesDir, "st/attachments/b.txt").exists())
        assertEquals("stored keys are left alone", "key", File(app.filesDir, "st/credentials/keep.bin").readText())
        assertEquals(listOf(snap.id), DevSnapshots.list(app).map { it.id })
    }

    @Test fun aWipeClearsTheDataButKeepsKeys() {
        onCore { it.saveCharacter(CharacterCard("gone", "会被清掉", createdAt = at, updatedAt = at)) }
        File(app.filesDir, "st/credentials/keep.bin").apply { parentFile!!.mkdirs(); writeText("key") }
        DevSnapshots.scheduleWipe(app)
        restart()
        assertTrue(onCore { it.listCharacters() }.isEmpty())
        assertEquals("key", File(app.filesDir, "st/credentials/keep.bin").readText())
    }

    @Test fun testDataWithAKeyIsRefusedAndWithoutOneIsKept() {
        val withKey = zip("with-key.zip", "settings.json" to """{"apiPresets":[{"name":"x","apiKey":"sk-abcdefghijklmnopqrstuvwx"}]}""")
        val error = runCatching { DevTestData.adopt(app, Uri.fromFile(withKey)) }.exceptionOrNull()
        assertTrue("$error", error?.message.orEmpty().contains("API key"))
        assertFalse(DevTestData.file(app).exists())

        val clean = zip("clean.zip", "settings.json" to """{"apiPresets":[{"name":"x","apiKey":""}]}""")
        DevTestData.adopt(app, Uri.fromFile(clean))
        assertEquals(clean.length(), DevTestData.file(app).length())
    }

    private fun zip(name: String, vararg entries: Pair<String, String>): File = File(app.cacheDir, name).also { f ->
        ZipOutputStream(f.outputStream()).use { z -> entries.forEach { (n, t) -> z.putNextEntry(ZipEntry(n)); z.write(t.toByteArray()); z.closeEntry() } }
    }
}
