package com.simpletavern.app.stage.pages

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.CoreDatabaseTest
import com.simpletavern.app.stage.ledger.LocalDark
import com.simpletavern.app.ui.LocalCore
import com.simpletavern.core.api.*
import com.simpletavern.core.model.CharacterCard
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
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
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w393dp-h852dp-xhdpi")
class CharacterAvatarImportPageTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var core: SimpleTavernCore
    private val at = "2026-10-31T00:00:00Z"
    private val old = CharacterCard("hero", "林一", createdAt = at, updatedAt = at,
        sourceNamespace = "simple_tavern:archive", sourceId = "original")
    private val raw = """{"name":"Moon","first_mes":"hi"}"""
    private var done: String? = null
    private var full: String? = null
    private fun <T> io(block: suspend () -> T) = runBlocking(Dispatchers.IO) { block() }
    @Before fun start() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        io { core.onProcessStart() }
    }
    private fun draft(json: Boolean = false, damaged: Boolean = false, green: Boolean = false): CharacterCardImportDraft {
        val image = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val bg = if (green) 0xff416a60.toInt() else 0xff534269.toInt()
        Canvas(image).apply {
            drawColor(bg)
            paint.color = 0xfff7dfa7.toInt()
            drawCircle(120f, 120f, 76f, paint)
            if (!green) {
                paint.color = bg
                drawCircle(150f, 96f, 69f, paint)
                paint.color = 0xffffebc8.toInt()
                drawCircle(163f, 92f, 8f, paint)
                drawCircle(127f, 62f, 4f, paint)
            }
        }
        val png = ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        image.recycle()
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            val text = "tEXtchara\u0000$raw".toByteArray()
            out.write(png, 0, 33)
            out.writeInt(text.size - 4)
            out.write(text)
            out.writeInt(CRC32().apply { update(text) }.value.toInt())
            if (!damaged) out.write(png, 33, png.size - 33)
        }
        val resolver = shadowOf(RuntimeEnvironment.getApplication().contentResolver)
        val uri = Uri.parse("content://fixture/avatar")
        resolver.registerInputStreamSupplier(uri) { if (json) raw.byteInputStream() else bytes.toByteArray().inputStream() }
        val value = io { core.previewCharacterCardImport(uri) }
        resolver.registerInputStreamSupplier(uri) { error("URI access expired") }
        return value
    }
    private fun page(value: CharacterCardImportDraft = draft(), dark: Boolean = false, scale: Float = 1f) {
        compose.setContent {
            CompositionLocalProvider(LocalDark provides dark, LocalCore provides core,
                LocalDensity provides Density(LocalDensity.current.density, scale)) {
                CharacterCardReview(core, value, { full = it }, {}, { done = it }, pick = {})
            }
        }
    }
    private fun waitFor(text: String) = compose.waitUntil(15_000) {
        shadowOf(Looper.getMainLooper()).idle()
        compose.onAllNodesWithText(text, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }
    private fun tap(text: String) {
        if (text == old.name) compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(text))
        compose.onNodeWithText(text).performScrollTo().performClick()
    }
    private fun shot(name: String) {
        compose.waitForIdle()
        compose.onRoot().captureRoboImage("build/outputs/roborazzi/$name.png")
    }
    private fun openPicker() { tap("只用头像"); waitFor("选择目标角色") }

    @Test fun replacementNeedsConfirmationAndCancelKeepsTheOldAvatar() {
        val previous = draft(green = true)
        io {
            core.saveCharacter(old)
            core.commitCharacterAvatar(core.previewCharacterAvatar(previous), old)
            core.saveCharacter(CharacterCard("friend", "雨织", createdAt = at, updatedAt = at))
        }
        val before = io { core.getCharacter(old.id) }
        page()
        openPicker()
        waitFor(old.name)
        shot("avatar-targets")
        tap(old.name)
        waitFor("确认替换")
        // Avatar makes its view action available only when the local thumbnail has finished loading.
        compose.waitUntil(12_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(SemanticsMatcher("旧头像已加载") {
                it.config.getOrNull(SemanticsActions.OnClick)?.label == "查看${old.name}的头像"
            }, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        shot("avatar-confirm")
        tap("取消")
        assertEquals(before, io { core.getCharacter(old.id) })
        assertNull(done)
        tap(old.name)
        tap("确认替换")
        compose.waitUntil(15_000) { shadowOf(Looper.getMainLooper()).idle(); done == old.id }
        val after = io { core.getCharacter(old.id) }
        assertNotEquals(before.avatarRelativePath, after.avatarRelativePath)
        assertEquals(before.copy(avatarRelativePath = after.avatarRelativePath, updatedAt = after.updatedAt), after)
        assertNull(full)
    }

    @Test @Config(qualifiers = "zh-rCN-w740dp-h320dp-land-xhdpi")
    fun landscapeConflictCanRetryWithAFreshTargetWithoutOverwritingChanges() {
        io { core.saveCharacter(old) }
        page(dark = true, scale = 1.45f)
        openPicker()
        tap(old.name)
        val changed = old.copy(description = "Keep the newer data")
        io { core.saveCharacter(changed) }
        tap("确认设置")
        waitFor("角色已更改或删除")
        compose.onNodeWithText("重新选择").performScrollTo()
        shot("avatar-conflict-land")
        assertEquals(changed, io { core.getCharacter(old.id) })
        assertNull(done)
        tap("重新选择")
        waitFor("选择目标角色")
        tap(old.name)
        tap("确认设置")
        compose.waitUntil(15_000) { shadowOf(Looper.getMainLooper()).idle(); done == old.id }
        assertEquals(changed.description, io { core.getCharacter(old.id).description })
        assertNull(full)
    }

    @Test fun jsonHasNoAvatarActionAndStillSupportsTheOriginalImport() {
        page(draft(json = true))
        compose.onNodeWithText("只用头像").assertDoesNotExist()
        tap("导入")
        compose.waitUntil(15_000) { shadowOf(Looper.getMainLooper()).idle(); full != null }
        assertEquals("Moon", io { core.getCharacter(checkNotNull(full)).name })
        assertNull(done)
    }

    @Test fun noExistingTargetOffersReturnWithoutCreatingAnything() {
        page()
        tap("只用头像")
        waitFor("还没有可设置头像的角色")
        tap("返回角色卡")
        compose.onNodeWithText("导入").assertExists()
        assertTrue(io { core.listCharacters().isEmpty() })
        assertTrue(core.paths.attachments.listFiles().isNullOrEmpty())
        assertNull(done)
        assertNull(full)
    }

    @Test fun badPngCanReturnWithoutPublishingACardOrAvatar() {
        page(draft(damaged = true))
        tap("只用头像")
        waitFor("头像不完整或已损坏")
        tap("返回角色卡")
        compose.onNodeWithText("导入").assertExists()
        assertTrue(io { core.listCharacters().isEmpty() })
        assertNull(done)
        assertNull(full)
    }
}
