package com.simpletavern.app.stage

import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.simpletavern.app.stage.scene.CardPrint
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.math.exp

/**
 * Renders the stage on a real device (or emulator) at fixed scene times and saves full-screen captures,
 * all three layers composited, so a change can be judged frame by frame.
 *
 *   gradlew :app:connectedDebugAndroidTest
 *   adb pull /data/local/tmp/stage-shots
 *
 * Captures are copied to /data/local/tmp by the shell user, so they survive reinstalls.
 */
@RunWith(AndroidJUnit4::class)
class SceneScreenshotTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun openingShot() {
        for (t in listOf(0.3f, 0.9f, 1.3f, 1.8f, 3.0f, 6.0f)) capture("opening_%.1f".format(t), t, energy = 0f)
    }

    @Test
    fun generatingMood() {
        capture("generating", 6f, energy = 1f)
    }

    /** The rim sweep when generation starts, with the backdrop's energy where the spring would have it. */
    @Test
    fun generatingSweep() {
        for (s in listOf(0.15f, 0.4f, 0.7f, 1.0f, 1.5f)) {
            val w = 7.07f * s
            capture("sweep_%.2f".format(s), 6f + s, energy = 1f - (1f + w) * exp(-w), sweep = s)
        }
    }

    /** Each sample face as printed (the art map, at texture resolution), for judging layout without the scene. */
    @Test
    fun faceSamples() {
        for (sample in FaceSamples.all) {
            val side = CardPrint.face(sample.index, sample.suit, sample.markdown)
            save("face_${sample.name}", side.art)
            side.recycle()
        }
    }

    /**
     * Real messages, when a sample file has been pushed (kept off the repo, the text is private):
     * `adb push faces.txt /data/local/tmp/stage-faces.txt`, each message under a line `=====CARD <role> <number>=====`.
     */
    @Test
    fun realFaces() {
        val text = instrumentation.uiAutomation.executeShellCommand("cat $FACES").let { fd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes().toString(Charsets.UTF_8) }
        }
        Regex("""=====CARD (\w+) (\d+)=====\n""").findAll(text).toList().let { heads ->
            heads.forEachIndexed { i, h ->
                val body = text.substring(h.range.last + 1, heads.getOrNull(i + 1)?.range?.first ?: text.length).trimEnd()
                val suit = if (h.groupValues[1] == "user") CardPrint.Suit.USER else CardPrint.Suit.CHARACTER
                val side = CardPrint.face(h.groupValues[2].toInt(), suit, body)
                save("real_$i", side.art)
                side.recycle()
            }
        }
    }

    private fun save(name: String, bitmap: Bitmap) {
        val file = File(context.getExternalFilesDir(null), "$name.png")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        shell("mkdir -p $OUT")
        shell("cp ${file.absolutePath} $OUT/$name.png")
        file.delete()
    }

    private fun capture(name: String, time: Float, energy: Float, sweep: Float = -1f) {
        val intent = Intent(context, StageActivity::class.java)
            .putExtra(StageActivity.EXTRA_TIME, time)
            .putExtra(StageActivity.EXTRA_ENERGY, energy)
            .putExtra(StageActivity.EXTRA_SWEEP, sweep)
            .putExtra(StageActivity.EXTRA_HUD, false)
        ActivityScenario.launch<StageActivity>(intent).use {
            // The clock is frozen, so every frame after the first few is identical; wait for textures and IBL.
            SystemClock.sleep(SETTLE_MS)
            val shot = instrumentation.uiAutomation.takeScreenshot() ?: error("screenshot failed")
            save(name, shot)
            shot.recycle()
        }
    }

    private fun shell(cmd: String) {
        instrumentation.uiAutomation.executeShellCommand(cmd).close()
        SystemClock.sleep(100)
    }

    private companion object {
        const val SETTLE_MS = 3000L
        const val OUT = "/data/local/tmp/stage-shots"
        const val FACES = "/data/local/tmp/stage-faces.txt"
    }
}
