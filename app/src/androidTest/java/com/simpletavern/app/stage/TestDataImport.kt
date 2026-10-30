package com.simpletavern.app.stage

import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.simpletavern.app.StApplication
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Imports a desktop export into the app under test, to give the emulator real sessions for the stage.
 * Never run it against the phone: it writes into the app's data. It only runs when asked for explicitly:
 *
 *   adb push desktop-export.zip /data/local/tmp/st-import.zip
 *   gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.simpletavern.app.stage.TestDataImport \
 *       -Pandroid.testInstrumentationRunnerArguments.importTestData=true
 */
@RunWith(AndroidJUnit4::class)
class TestDataImport {
    @Test
    fun importDesktopZip() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("importTestData") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as StApplication
        val zip = File(app.cacheDir, "st-import.zip")
        // The app cannot read /data/local/tmp; the shell user can, so stream it across.
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand("cat /data/local/tmp/st-import.zip")).use { input ->
            zip.outputStream().use { input.copyTo(it) }
        }
        check(zip.length() > 0) { "push the export to /data/local/tmp/st-import.zip first" }
        val report = runBlocking { app.core.runImport(zip) }
        zip.delete()
        val chats = runBlocking { app.core.listChats() }
        val problems = report.items.filter { it.status != "converted" && it.status != "rolled_back" }
        Log.i("Stage", "imported test data: success=${report.success}, ${report.items.size} items, ${chats.size} chats; problems: $problems")
        check(report.success) { "import failed: $problems" }
    }
}
