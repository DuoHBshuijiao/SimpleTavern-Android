package com.simpletavern.app.dev

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Process
import com.simpletavern.app.stage.StageActivity

/**
 * Restarts the app's process, so a pending snapshot load or wipe runs before the backend opens
 * ([DevSnapshots.applyPending]). The app's process exits; this activity, in its own `:restart` process
 * (where StApplication skips the backend), makes sure it is gone, then starts the stage again.
 */
class DevRestart : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Process.killProcess(intent.getIntExtra(EXTRA_PID, -1))
        startActivity(Intent(this, StageActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
        Runtime.getRuntime().exit(0)
    }

    companion object {
        private const val EXTRA_PID = "pid"
        const val PROCESS_SUFFIX = ":restart"

        fun now(context: Context) {
            context.startActivity(Intent(context, DevRestart::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                .putExtra(EXTRA_PID, Process.myPid()))
            Runtime.getRuntime().exit(0)
        }
    }
}
