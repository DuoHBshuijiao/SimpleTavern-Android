package com.simpletavern.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.joinAll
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

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class BackgroundImageTest {
    @get:Rule val files = TemporaryFolder()
    private val app get() = RuntimeEnvironment.getApplication()
    private val uri = Uri.parse("content://photos.example/one")

    private fun photo(width: Int, height: Int, color: Int) =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun Bitmap.bytes(format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG) =
        ByteArrayOutputStream().also { check(compress(format, 95, it)) }.toByteArray()

    private fun source(bytes: ByteArray): AtomicInteger {
        val opens = AtomicInteger()
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) {
            check(opens.incrementAndGet() == 1) { "The provider must only be opened once" }
            bytes.inputStream()
        }
        return opens
    }

    private fun File.assertBadImage() {
        val failure = runCatching { runBlocking { loadBackground(this@assertBadImage) } }.exceptionOrNull()
        assertTrue("$failure", failure is IOException && failure.message.orEmpty().startsWith("背景图片"))
    }

    @Test fun averageLightUsesLinearSrgbAndIgnoresInvisiblePixels() = runBlocking {
        val file = files.newFile()
        suspend fun read(image: Bitmap): BackgroundPixels {
            file.writeBytes(image.bytes())
            return loadBackground(file)
        }
        assertEquals(0f, read(photo(4, 7, Color.BLACK)).luminance, .0001f)
        assertEquals(1f, read(photo(4, 7, Color.WHITE)).luminance, .0001f)
        assertEquals(.21586f, read(photo(4, 7, Color.rgb(128, 128, 128))).luminance, .0001f)
        val half = read(photo(2, 1, Color.TRANSPARENT).apply { setPixel(1, 0, Color.RED) })
        assertEquals(.2126f, half.luminance, .0001f)
        assertEquals(.5f, half.opacity, .0001f)
        val blank = read(photo(2, 4, Color.TRANSPARENT))
        assertEquals(0f, blank.opacity, 0f)
        assertTrue(blank.luminance.isFinite())
    }

    @Config(sdk = [28, 35])
    @Test fun importNormalizesRotationAndRemovesTheOriginalExif() = runBlocking {
        val jpeg = photo(48, 24, Color.RED).apply {
            for (x in 24 until width) for (y in 0 until height) setPixel(x, y, Color.BLUE)
        }.bytes(Bitmap.CompressFormat.JPEG)
        // JPEG APP1, little-endian TIFF, one orientation tag (90 degrees clockwise).
        val orientation = byteArrayOf(-1, -31, 0, 34, 69, 120, 105, 102, 0, 0,
            73, 73, 42, 0, 8, 0, 0, 0, 1, 0, 18, 1, 3, 0, 1, 0, 0, 0, 6, 0, 0, 0, 0, 0, 0, 0)
        val opens = source(jpeg.copyOfRange(0, 2) + orientation + jpeg.copyOfRange(2, jpeg.size))
        val target = files.newFile()
        val result = importBackground(app, uri, target)
        assertEquals(24, result.bitmap.width)
        assertEquals(48, result.bitmap.height)
        assertTrue(Color.red(result.bitmap.getPixel(10, 4)) > 220)
        assertTrue(Color.blue(result.bitmap.getPixel(10, 42)) > 220)
        val saved = target.readBytes().toString(Charsets.ISO_8859_1)
        assertEquals("PNG", saved.substring(1, 4))
        assertFalse("Exif" in saved || "eXIf" in saved)
        assertTrue(result.bitmap.sameAs(loadBackground(target).bitmap))
        assertEquals(1, opens.get())
    }

    @Test fun largeTransparentPanoramaIsSampledOnceAndSharedAcrossSliderPositions() = runBlocking {
        val original = photo(9000, 90, Color.argb(128, 255, 255, 255))
        val opens = source(original.bytes())
        val target = files.newFile()
        val pixels = importBackground(app, uri, target)
        assertTrue(pixels.bitmap.width in 1024..2560)
        assertTrue(pixels.bitmap.width * pixels.bitmap.height <= 3_200_000)
        assertEquals(100.0, pixels.bitmap.width.toDouble() / pixels.bitmap.height, 5.0)
        assertEquals(128 / 255f, pixels.opacity, .001f)
        assertSame(pixels.bitmap, softenBackground(pixels.bitmap, 0))
        for (radius in listOf(1, 8, 64)) {
            val preview = softenBackground(pixels.bitmap, radius)
            assertEquals(128, Color.alpha(preview.getPixel(0, 0)))
            assertTrue(preview.width.toLong() * preview.height <= 800_000)
        }
        assertFalse(pixels.bitmap.isRecycled)
        assertEquals(1, opens.get())
        assertEquals(pixels.opacity, loadBackground(target).opacity, .001f)
    }

    @Suppress("DEPRECATION")
    @Test fun webpAndVeryNarrowInputsDoNotLoseTheOnlyColumn() = runBlocking {
        source(photo(1, 150, Color.WHITE).bytes(Bitmap.CompressFormat.WEBP))
        val pixels = importBackground(app, uri, files.newFile())
        assertEquals(1, pixels.bitmap.width)
        assertEquals(150, pixels.bitmap.height)
        val blurred = softenBackground(pixels.bitmap, 64)
        assertEquals(1, blurred.width)
        assertTrue(blurred.height > 1)
        assertEquals(255, Color.alpha(blurred.getPixel(0, 0)))
    }

    @Config(sdk = [28, 35])
    @Test fun blurSpreadsAlphaWithoutDarkHalosOrChangingTheOriginal() = runBlocking {
        val image = photo(128, 48, Color.TRANSPARENT)
        for (x in 0..63) for (y in 0 until image.height) image.setPixel(x, y, Color.RED)
        val blurred = softenBackground(image, 4)
        val edge = blurred.getPixel(64, 20)
        assertTrue(Color.alpha(edge) in 1..254)
        assertTrue(Color.red(edge) >= 250)
        assertEquals(Color.RED, blurred.getPixel(0, 0))
        assertEquals(Color.TRANSPARENT, blurred.getPixel(127, 47))
        assertEquals(Color.TRANSPARENT, image.getPixel(64, 20))
        assertEquals(Color.RED, image.getPixel(63, 20))
        assertTrue(runCatching { softenBackground(image, 65) }.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun supersededSliderPositionsReleaseTheWorkerWithoutRecyclingTheSource() = runBlocking {
        val image = photo(1024, 1280, Color.GREEN)
        val jobs = listOf(2, 5, 3, 7, 2).map {
            async(start = CoroutineStart.UNDISPATCHED) { softenBackground(image, it) }
        }
        jobs.forEach { it.cancel() }
        jobs.joinAll()
        assertTrue(jobs.last().isCancelled)
        val latest = softenBackground(image, 32)
        assertTrue(latest.width < image.width)
        assertEquals(Color.GREEN, latest.getPixel(0, 0))
        assertEquals(Color.GREEN, image.getPixel(0, 0))
    }

    @Test fun normalizedPhotosRespectBothTheAreaAndEdgeLimits() = runBlocking {
        for ((width, height) in listOf(3200 to 1200, 1800 to 2400)) {
            val input = photo(width, height, Color.WHITE)
            source(input.bytes())
            input.recycle()
            val file = files.newFile()
            val image = importBackground(app, uri, file).bitmap
            assertTrue(maxOf(image.width, image.height) <= 2560)
            assertTrue(image.width * image.height <= 3_200_000)
            assertEquals(width.toFloat() / height, image.width.toFloat() / image.height, .002f)
            if (width == 3200) assertEquals(2560, image.width)
            else assertTrue(image.width * image.height > 3_190_000)
            val blurred = softenBackground(image, 1)
            assertTrue(blurred.width * blurred.height <= 800_000)
            assertEquals(Color.WHITE, blurred.getPixel(0, 0))
            image.recycle()
            blurred.recycle()
        }
    }

    @Test fun boundsRejectOverflowAndLimitTheFirstBitmapAllocation() {
        assertEquals(1, backgroundSample(1920, 1080))
        assertEquals(8, backgroundSample(32768, 1))
        assertEquals(8, backgroundSample(1, 32768))
        assertEquals(8, backgroundSample(16000, 8000))
        for ((w, h) in listOf(0 to 1, 1 to -1, Int.MAX_VALUE to 4, 32768 to 32768, 16000 to 8001)) {
            assertTrue(runCatching { backgroundSample(w, h) }.exceptionOrNull() is IOException)
        }
    }

    @Test fun brokenOrOversizedFilesFailBeforeAnyBackgroundIsPublished() {
        val file = File(files.root, "missing.png")
        file.assertBadImage()
        file.writeBytes(byteArrayOf(1, 2, 3))
        file.assertBadImage()
        val png = photo(100, 100, Color.WHITE).bytes()
        file.writeBytes(png.copyOf(png.size - 8))
        file.assertBadImage()
        RandomAccessFile(file, "rw").use { it.setLength(32L * 1024 * 1024 + 1) }
        file.assertBadImage()
        val target = files.newFile()
        source(byteArrayOf(1, 2, 3))
        for (input in listOf(uri, Uri.parse("https://example.org/not-allowed"), Uri.fromFile(file))) {
            val failure = runCatching { runBlocking { importBackground(app, input, target) } }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(0L, target.length())
        }
        target.writeText("existing")
        assertTrue(runCatching { runBlocking { importBackground(app, uri, target) } }.exceptionOrNull() is IOException)
        assertEquals("existing", target.readText())
    }

    @Test fun cancelledImportClosesTheSourceAndDiscardsItsPrivateSnapshot() {
        val target = files.newFile()
        val prior = files.root.listFiles().orEmpty().filter { it != target }
        val job = Job()
        var closed = false
        shadowOf(app.contentResolver).registerInputStreamSupplier(uri) {
            object : InputStream() {
                override fun read(): Int = error("bulk reads only")
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    job.cancel()
                    return 1
                }
                override fun close() { closed = true }
            }
        }
        val error = runCatching { runBlocking(job) { importBackground(app, uri, target) } }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertTrue(closed)
        assertFalse(target.exists())
        assertEquals(prior, files.root.listFiles().orEmpty().toList())
    }
}
