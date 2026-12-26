package com.simpletavern.app

import android.os.Looper
import android.view.View
import androidx.compose.ui.platform.findViewTreeCompositionContext
import androidx.activity.ComponentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.simpletavern.app.ui.Drafts
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.data.db.AppDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.rules.ExternalResource
import org.robolectric.Shadows.shadowOf

/** Keep the process singletons scoped to a single Robolectric test, even after failed setup. */
abstract class CoreDatabaseTest {
    // Wrap ActivityScenario / Compose rules. Their lifecycle collectors can still be reading
    // Room after @After, and must be disposed before we tear down the connection pool.
    @get:Rule(order = Int.MIN_VALUE)
    val testCoreLifetime: ExternalResource = object : ExternalResource() {
        // A stopped Activity can still be committing its last edit in a non-cancellable
        // child of the drafts ViewModel. This job belongs to the UI, not the core scope.
        private val uiJobs = mutableSetOf<Job>()
        private val observer = ActivityLifecycleCallback { activity, stage ->
            if (stage == Stage.STOPPED && activity is ComponentActivity) {
                uiJobs += ViewModelProvider(activity)[Drafts::class.java].viewModelScope.coroutineContext.job
                // collectAsState and LaunchedEffect live on the window recomposer.
                // Cancellation can still be unregistering Room invalidation observers on IO.
                activity.findViewById<View>(android.R.id.content)?.findViewTreeCompositionContext()
                    ?.effectCoroutineContext?.get(Job)?.let { uiJobs += it }
            }
        }

        override fun before() {
            resetTestCore()
            ActivityLifecycleMonitorRegistry.getInstance().addLifecycleCallback(observer)
        }

        override fun after() {
            ActivityLifecycleMonitorRegistry.getInstance().removeLifecycleCallback(observer)
            try {
                val main = shadowOf(Looper.getMainLooper())
                main.idle()
                val deadline = System.nanoTime() + 10_000_000_000L
                while (uiJobs.any { job -> job.children.any { !it.isCompleted } }) {
                    check(System.nanoTime() < deadline) { "Activity database work did not finish" }
                    Thread.sleep(2)
                    main.idle()
                }
            } finally {
                resetTestCore()
            }
        }
    }

    // Inspect only existing instances. Calling get() here would open a fresh test database.
    protected fun resetTestCore() {
        val core = SimpleTavernCore::class.java.getDeclaredField("instance").apply { isAccessible = true }
        val database = AppDatabase::class.java.getDeclaredField("instance").apply { isAccessible = true }
        try {
            val app = core.get(null) as? SimpleTavernCore
            if (app != null) runBlocking(Dispatchers.IO) {
                // Finish the startup queries before cancellation. A cancelled Room read
                // can still be running on its executor after its caller stops waiting.
                withTimeout(10_000) {
                    if (app.scope.coroutineContext.job.isActive) app.onProcessStart()
                    app.scope.coroutineContext.job.cancelAndJoin()
                    // A cancelled read can outlive its caller on Room's serial executor.
                    // Queue a fence after those transactions before closing the pool.
                    (database.get(null) as? AppDatabase)?.let { db ->
                        val drained = CompletableDeferred<Unit>()
                        db.transactionExecutor.execute { drained.complete(Unit) }
                        drained.await()
                    }
                }
            }
        } finally {
            try {
                (database.get(null) as? AppDatabase)?.close()
            } finally {
                core.set(null, null)
                database.set(null, null)
            }
        }
    }
}
