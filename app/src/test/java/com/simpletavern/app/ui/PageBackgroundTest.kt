package com.simpletavern.app.ui

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import com.github.takahirom.roborazzi.captureRoboImage
import com.simpletavern.app.CoreDatabaseTest
import com.simpletavern.app.stage.ledger.*
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.graphics.*
import java.io.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.ViewModelProvider
import com.simpletavern.app.stage.pages.ReaderPrefs
import com.simpletavern.app.stage.pages.panned
import com.simpletavern.core.api.*
import com.simpletavern.core.model.*
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "zh-rCN-w360dp-h780dp-xhdpi")
class PageBackgroundTest : CoreDatabaseTest() {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun waitFor(text: String) {
        try {
            compose.waitUntil(12_000) {
                shadowOf(Looper.getMainLooper()).idle()
                compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (timeout: ComposeTimeoutException) {
            throw AssertionError("未找到 $text\n" + compose.onRoot().printToString(), timeout)
        }
    }
    private fun tap(text: String) = compose.onNodeWithText(text).performClick()
    private fun shot(name: String, dialog: Boolean = false) {
        compose.waitForIdle()
        val node = if (dialog) compose.onNode(isDialog()) else compose.onRoot()
        node.captureRoboImage("build/outputs/roborazzi/$name.png")
    }


    private lateinit var core: SimpleTavernCore
    private lateinit var model: BackgroundModel
    private lateinit var storage: BackgroundStore
    private val at = "2026-11-02T00:00:00Z"
    private val card = CharacterCard("lin", "林岚", "沿岸电台的值班员",
        firstMessage = "傍晚起了雾，灯塔刚亮。", createdAt = at, updatedAt = at)
    private val role = BackgroundTarget.character(card)
    private val global = BackgroundTarget.Global
    private val uri = Uri.parse("content://gallery.example/harbour")
    private fun <T> io(block: suspend () -> T): T = runBlocking(Dispatchers.IO) { block() }
    private fun row(label: String) = compose.onNodeWithText(label).performScrollTo().performClick()
    private fun button(label: String) = compose.onNodeWithContentDescription(label).performClick()

    // A wide fixture with a distinct horizon, headlands and light. Cropping, contrast and pan are observable.
    private fun landscape(): ByteArray {
        val bitmap = Bitmap.createBitmap(960, 720, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        fun wash(start: Float, end: Float, top: String, bottom: String) {
            paint.shader = LinearGradient(0f, start, 0f, end, Color.parseColor(top), Color.parseColor(bottom), Shader.TileMode.CLAMP)
            canvas.drawRect(0f, start, 960f, end, paint)
            paint.shader = null
        }
        wash(0f, 406f, "#688FA9", "#FFDCB5")
        paint.color = Color.parseColor("#FFF4C2")
        canvas.drawCircle(556f, 314f, 56f, paint)
        wash(406f, 720f, "#81ADAC", "#22406A")
        val random = kotlin.random.Random(7)
        repeat(240) {
            val x = random.nextFloat() * 960f
            val y = 406f + random.nextFloat() * 314f
            paint.color = if (kotlin.math.abs(x - 534) < 47) 0x80ffdfad.toInt() else 0x46ffffff
            paint.strokeWidth = 2f
            canvas.drawLine(x, y, x + random.nextInt(4, 35), y, paint)
        }
        for (i in 0..2) {
            paint.color = listOf("#747D92", "#415977", "#1E354A").map(Color::parseColor)[i]
            canvas.drawPath(Path().apply {
                val base = 419f + i * 119f
                moveTo(0f, base)
                for (x in 0..960 step 8) {
                    val rim = if (i == 1) x else 960 - x
                    val y = base + 42 * kotlin.math.sin(x / 71.0 + i) + 18 * kotlin.math.cos(x / 34.0) -
                        maxOf(0, rim - (356 + i * 74)) * .29
                    lineTo(x.toFloat(), y.toFloat())
                }
                lineTo(960f, base)
                close()
            }, paint)
        }
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    @Before fun setup() {
        compose.activity.actionBar?.hide()
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        val bytes = landscape()
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(bytes) }
        storage = BackgroundStore(app)
        core = SimpleTavernCore.get(app)
        io {
            core.onProcessStart()
            core.saveCharacter(card)
            val id = core.createChat("lin", "港口电台").id
            core.appendMessage(id, MessageCandidate("q", ChatRole.user, "今晚还有船吗？", createdAt = at))
            core.appendMessage(id, MessageCandidate("r", ChatRole.assistant,
                "「还有一班。」林岚把窗推开了一点。\n\n雾里传来两声短笛，码头上的人都朝海面望去。", createdAt = at))
        }
        // The default factory caches the first Robolectric Application across tests on the same SDK.
        compose.runOnIdle {
            model = ViewModelProvider(compose.activity, ViewModelProvider.AndroidViewModelFactory(app))[BackgroundModel::class.java]
            assertSame(app, model.getApplication<Application>()) }
    }

    private fun mount(dark: Boolean = false, scale: Float = 1f) {
        compose.setContent {
            CompositionLocalProvider(LocalDark provides dark, LocalCore provides core,
                LocalDensity provides Density(LocalDensity.current.density, scale)) { Workspace(core) }
        }
        waitFor("港口电台")
    }

    private fun await(condition: () -> Boolean) {
        compose.waitUntil(12_000) { shadowOf(Looper.getMainLooper()).idle(); condition() }
    }

    private fun pick() {
        waitFor("选择图片")
        row("选择图片")
        compose.runOnIdle {
            val activity = shadowOf(compose.activity)
            val launch = activity.nextStartedActivityForResult
            assertEquals("image/*", launch.intent.type)
            activity.receiveResult(launch.intent, Activity.RESULT_OK, Intent().setData(uri))
        }
        waitFor("更换图片")
    }

    private fun adjust(name: String, value: Float) = compose.onNodeWithContentDescription(name)
        .performScrollTo().performSemanticsAction(SemanticsActions.SetProgress) { it(value) }

    @Test fun pickerFocusAndAppearanceSurviveSaveAndChatNavigation() {
        mount()
        button("设置")
        waitFor("页面背景")
        row("页面背景")
        waitFor("选择图片")
        await { model.edit?.busy == false }
        pick()
        adjust("不透明度", 72f)
        adjust("模糊", 2f)
        await { model.edit?.softened?.style?.blur == 2 }
        val preview = model.edit!!.softened!!.bitmap
        shot("background-preview")
        row("全屏调整位置")
        waitFor("恢复居中")
        fun drag() = compose.onRoot().performTouchInput { swipeLeft() }
        drag()
        await { model.edit?.custom?.x!! > .5f }
        shot("background-focus")
        tap("恢复居中")
        compose.runOnIdle { assertEquals(.5f, model.edit!!.style!!.x) }
        drag()
        tap("完成")
        tap("保存")
        await { model.current?.visible == true && model.edit == null }
        val saved = model.current!!.style
        assertSame(preview, model.current?.bitmap)
        assertTrue(saved.x > .5f)
        assertEquals(2, saved.blur)
        assertEquals(72, saved.opacity)
        tap("关闭")
        waitFor("港口电台")
        shot("background-library")
        tap("港口电台")
        waitFor("发送消息…")
        await { model.scopeKey == role.key }
        assertEquals(saved, model.current?.style)
        shot("background-chat")
        button("会话设置")
        waitFor("角色背景")
        row("角色背景")
        await { model.edit?.busy == false }
        tap("单独设置")
        tap("保存")
        await { model.current == null && model.edit == null }
        waitFor("角色背景")
        row("角色背景")
        await { model.edit?.busy == false }
        tap("跟随全局")
        tap("保存")
        await { model.current?.style == saved && model.edit == null }
        assertEquals(saved, io { storage.record(global).style })
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h610dp-xhdpi")
    fun largeTypeDarkOverrideCanBeDiscardedWithoutChangingParent() {
        mount(dark = true, scale = 1.45f)
        compose.runOnIdle { model.open(role) }
        await { model.edit?.busy == false }
        pick()
        adjust("不透明度", 85f)
        adjust("模糊", 13f)
        await { model.edit?.softened?.style?.blur == 13 }
        shot("background-small-dark")
        row("重置")
        compose.runOnIdle { assertEquals(30, model.edit!!.style!!.opacity) }
        val draft = model.edit!!.draft!!.file
        tap("关闭")
        tap("继续编辑")
        tap("关闭")
        tap("不保存")
        await { model.edit == null && !draft.exists() }
        assertNull(io { storage.record(role).raw })
        waitFor("港口电台")
    }

    @Test @Config(qualifiers = "zh-rCN-w780dp-h360dp-land-xhdpi")
    fun landscapeControlsScrollIndependentlyAndNoLostGlobalOnRemoval() {
        mount()
        compose.runOnIdle { model.open(global) }
        await { model.edit?.busy == false }
        pick()
        adjust("不透明度", 96f)
        adjust("模糊", 0f)
        shot("background-landscape")
        tap("保存")
        await { model.current?.visible == true && model.edit == null }
        val source = model.current?.source
        compose.runOnIdle { model.open(global) }
        await { model.edit?.busy == false }
        assertSame(source, model.edit!!.source)
        row("移除图片")
        tap("保存")
        await { model.current == null && model.edit == null }
        assertNull(io { storage.record(global).raw })
    }

    @Test @Config(qualifiers = "zh-rCN-w1024dp-h720dp-land-xhdpi")
    fun groupHasItsOwnPictureOnWideScreensAndAReopenedMissingPhotoCanBeRemoved() {
        val (group, file) = io {
            core.saveCharacter(card.copy(id = "bo", name = "周泊"))
            val chat = core.createChat(card.id, "海岸记录", true, listOf("lin", "bo"), useOpeningMessage = false)
            val group = BackgroundTarget.group(chat)
            val staged = storage.stage(group, uri)
            storage.commit(group, storage.record(group), BackgroundStyle(staged.id, 52), staged)
            group to staged.file.resolveSibling("${staged.file.nameWithoutExtension}.png")
        }
        mount(dark = true)
        tap("群聊")
        waitFor("海岸记录")
        tap("海岸记录")
        waitFor("发送消息…")
        await { model.scopeKey == group.key }
        assertEquals(group.key, model.current?.owner)
        shot("background-group-wide")
        assertTrue(file.delete())
        val fresh = BackgroundModel(compose.activity.application)
        runBlocking { fresh.display(group) }
        assertNull(fresh.current)
        compose.runOnIdle { fresh.open(group) }
        await { fresh.edit?.busy == false }
        assertTrue(fresh.edit?.warning?.contains("无法读取图片") == true)
        compose.runOnIdle {
            val editor = fresh.edit!!
            editor.inherit = true
            fresh.save(editor)
        }
        await { fresh.edit == null }
        assertNull(io { storage.record(group).raw })
        assertNull(io { storage.record(role).raw })
        button("会话设置")
        waitFor("群聊背景")
        row("群聊背景")
        await { model.edit?.busy == false }
        assertEquals(group.key, model.edit?.target?.key)
    }

    @Test fun replacingAnImageAndChangingThemeDoesNotReopenThePickerOrAffectOtherScopes() {
        val previous = ReaderPrefs.theme
        try {
            ReaderPrefs.theme = "background"
            mount()
            compose.runOnIdle { model.open(role) }
            await { model.edit?.busy == false }
            pick()
            val first = model.edit!!.draft!!
            compose.runOnIdle { model.pick(model.edit!!, uri) }
            await { model.edit?.busy == false && !first.file.exists() }
            val staged = model.edit!!.draft!!
            assertNotEquals(first.id, staged.id)
            tap("保存")
            await { model.edit == null }
            assertNull(model.current)
            tap("港口电台")
            waitFor("发送消息…")
            await { model.scopeKey == role.key }
            assertEquals(staged.id, model.current!!.style.image)
            val source = model.current!!.source
            compose.onNode(hasSetTextAction()).performTextInput("未发送的草稿")
            compose.runOnIdle { assertSame(source, model.current!!.source) }
            assertNull(io { storage.record(global).raw })
        } finally {
            ReaderPrefs.theme = previous
        }
    }

    @Test fun focusIsClampedToOverflowAndTransparentImagesStayDark() {
        val bitmap = Bitmap.createBitmap(400, 100, Bitmap.Config.ARGB_8888)
        val source = BackgroundPixels(bitmap, .8f, 1f)
        val frame = BackgroundFrame(role.key, BackgroundStyle(opacity = 60), source, bitmap)
        assertTrue(frame.light)
        assertFalse(frame.copy(source = source.copy(opacity = 0f)).light)
        assertFalse(frame.copy(style = frame.style.copy(opacity = 0)).light)
        assertFalse(frame.copy(source = source.copy(luminance = .1f)).light)
        assertEquals(frame.style.copy(x = 0f), frame.panned(IntSize(100, 100), Offset(210f, 180f)))
        assertEquals(frame.style.copy(y = .75f), frame.panned(IntSize(800, 100), Offset(190f, -25f)))
        assertEquals(frame.style, frame.panned(IntSize(800, 200), Offset(180f, 300f)))
    }
}
