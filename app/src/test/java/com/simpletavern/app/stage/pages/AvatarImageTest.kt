package com.simpletavern.app.stage.pages

import android.app.Application
import com.simpletavern.app.CoreDatabaseTest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.core.content.FileProvider
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.CharacterCard
import com.simpletavern.core.model.UserPersona
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class AvatarImageTest : CoreDatabaseTest() {
    private val colors = intArrayOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW, Color.CYAN, Color.MAGENTA)
    private fun sample() = Bitmap.createBitmap(colors, 3, 2, Bitmap.Config.ARGB_8888)

    @Test fun orientationIncludesMirroredPortraitPhotos() {
        val source = sample()
        val expected = listOf("012345", "210543", "543210", "345012", "031425", "304152", "524130", "251403")
        expected.forEachIndexed { index, order ->
            val rotated = orientAvatar(source, index + 1)
            assertEquals(if (index < 4) 3 else 2, rotated.width)
            val pixels = IntArray(6)
            rotated.getPixels(pixels, 0, rotated.width, 0, 0, rotated.width, rotated.height)
            assertEquals("EXIF ${index + 1}", order, pixels.joinToString("") { colors.indexOf(it).toString() })
        }
    }

    @Test fun cropAndRotatedCropShowTheSameSelectedRegionAndFullImagePreservesMargins() {
        val source = Bitmap.createBitmap(IntArray(32) { if (it % 8 < 4) Color.RED else Color.BLUE }, 8, 4, Bitmap.Config.ARGB_8888)
        val left = AvatarFrame().gesture(8, 4, 1f, dx = 20f, dy = -7f)
        assertEquals(.5f, left.x, .001f)
        assertEquals(0f, left.y, .001f)
        assertEquals(Color.RED, left.render(source).getPixel(3, 2))
        assertEquals(Color.RED, left.rotate().render(source).getPixel(1, 3))
        assertEquals(Color.BLUE, left.gesture(8, 4, 1f, dx = -20f).render(source).getPixel(0, 2))
        val full = left.center(fit = true).render(source)
        assertEquals(8, full.width)
        assertEquals(Color.TRANSPARENT, full.getPixel(0, 0))
        assertEquals(Color.BLUE, full.getPixel(6, 4))
        val zoomed = AvatarFrame().gesture(8, 4, 2f, focusX = .25f)
        assertEquals(-.25f, zoomed.x, .001f)
        assertEquals(2, zoomed.render(source).width)
    }

    @Test fun largeImagesUseBoundedPowerOfTwoSampling() {
        assertEquals(8, avatarSample(12000, 8000, 1536))
        assertEquals(64, avatarSample(8000, 12000, 256))
        assertEquals(1, avatarSample(128, 256, 256))
        assertThrows(IllegalArgumentException::class.java) { avatarSample(-1, 0, 256) }
        assertThrows(IllegalArgumentException::class.java) { avatarSample(Int.MAX_VALUE, 120, 256) }
    }

    @Test fun characterAndPersonaUsePrivateManagedCopiesAndFailedImportLeavesOldImage() = runBlocking(Dispatchers.IO) {
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = File(app.filesDir, "native").path
        val core = SimpleTavernCore.get(app)
        core.onProcessStart()
        val at = "2026-01-01T00:00:00Z"
        core.saveCharacter(CharacterCard("actor", createdAt = at, updatedAt = at))
        core.savePersona(UserPersona("me", "旅人", createdAt = at, updatedAt = at))
        val change = AvatarChange.Replace(AvatarFrame().render(sample()))
        val authority = "${app.packageName}.avatar"
        val provider = requireNotNull(app.packageManager.resolveContentProvider(authority, PackageManager.GET_META_DATA))
        assertFalse(provider.exported)
        assertEquals(AvatarFileProvider::class.java.name, provider.name)
        assertTrue(requireNotNull(provider.metaData).getInt("android.support.FILE_PROVIDER_PATHS") != 0)
        val cache = File(app.cacheDir, "avatar-crop")
        // AndroidX tests canonical paths with "/" even when Robolectric's host filesystem uses "\\".
        // On Windows only, register the same private file with the test content resolver.
        val toUri: (File) -> Uri = { file ->
            assertEquals(cache.canonicalFile, file.canonicalFile.parentFile)
            if (File.separatorChar == '\\') {
                Uri.parse("content://$authority/avatar/${file.name}").also { uri ->
                    shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { file.inputStream() }
                }
            } else FileProvider.getUriForFile(app, authority, file)
        }
        val character = change.commit(app, { error("unexpected removal") }, toUri) { uri ->
            assertEquals("${app.packageName}.avatar", uri.authority)
            core.setCharacterAvatar("actor", uri, "avatar.png", "image/png")
        }
        val persona = change.commit(app, { error("unexpected removal") }, toUri) { uri ->
            core.setPersonaAvatar("me", uri, "avatar.png", "image/png")
        }
        assertEquals(character, core.getCharacter("actor").avatarRelativePath)
        assertEquals(persona, core.getPersona("me").avatarRelativePath)
        assertNotNull(thumbnail(core, requireNotNull(character)))
        val failed = runCatching { change.commit(app, {}, toUri) { throw IOException("copy interrupted") } }
        assertTrue(failed.exceptionOrNull() is IOException)
        assertEquals(character, core.getCharacter("actor").avatarRelativePath)
        val removed = AvatarChange.Remove.commit(app, { core.clearPersonaAvatar("me") }) { error("unexpected import") }
        assertNull(removed)
        assertNull(core.getPersona("me").avatarRelativePath)
        assertTrue(cache.listFiles().orEmpty().isEmpty())
        assertTrue(core.getAvatarFile(character).isFile)
    }
}
