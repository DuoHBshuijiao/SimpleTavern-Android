package com.simpletavern.app

import android.app.Application
import com.simpletavern.app.dev.DevRestart
import com.simpletavern.app.dev.DevTools
import com.simpletavern.core.api.SimpleTavernCore
import java.io.File

class StApplication : Application() {
    lateinit var core: SimpleTavernCore
        private set

    override fun onCreate() {
        super.onCreate()
        // The test bench's restart helper runs in a process of its own and needs no backend.
        if (processName().endsWith(DevRestart.PROCESS_SUFFIX)) return
        DevTools.beforeCore(this)
        core = SimpleTavernCore.get(this)
        DevTools.afterCore(this, core)
    }

    private fun processName(): String =
        if (android.os.Build.VERSION.SDK_INT >= 28) getProcessName()
        else runCatching { File("/proc/self/cmdline").readText().trimEnd('\u0000') }.getOrDefault("")
}
