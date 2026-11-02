package com.simpletavern.app.dev

import android.app.Application
import android.util.Log
import com.simpletavern.app.BuildConfig
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.ModelPreset
import com.simpletavern.core.model.StError
import com.simpletavern.testing.fakes.FakeLlmServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/**
 * The test bench's machinery (M0), in debug and profile builds only: the in-app fake model, database snapshots
 * and resettable test data. [TestBench] is its page, reached by long-pressing the frame HUD.
 *
 * [beforeCore] runs in Application.onCreate before the backend opens anything, to swap in a snapshot or wipe
 * the data a restart was asked for; [afterCore] then starts the fake model and finishes a pending reset.
 */
object DevTools {
    val enabled: Boolean = BuildConfig.DEBUG || BuildConfig.BUILD_TYPE == "profile"

    val fake = FakeLlmServer()
    const val PRESET_ID = "fake-llm"
    const val PRESET_NAME = "假模型"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** What the bench is doing, for a notice on the stage ("正在导入测试数据"); null when idle. */
    private val _busy = MutableStateFlow<String?>(null)
    val busy: StateFlow<String?> = _busy
    /** Bumped whenever the data changed under the stage (an import finished), so the floor is read again. */
    private val _changes = MutableStateFlow(0)
    val changes: StateFlow<Int> = _changes

    fun beforeCore(app: Application) {
        if (!enabled) return
        runCatching { DevSnapshots.applyPending(app) }.onFailure { Log.e(TAG, "pending snapshot work failed", it) }
    }

    fun afterCore(app: Application, core: SimpleTavernCore) {
        if (!enabled) return
        scope.launch {
            runCatching { fake.start() }
                .onSuccess { Log.i(TAG, "fake model on ${it.baseUrl}") }
                .onFailure { Log.w(TAG, "fake model did not start: $it") }
            if (DevTestData.importPending(app)) work("正在导入测试数据") { DevTestData.importNow(app, core) }
            runCatching { ensurePreset(core) }.onFailure { Log.w(TAG, "fake preset: $it") }
        }
    }

    /** Runs [block] with [label] shown on the stage, then tells the stage to read the floor again. */
    suspend fun <T> work(label: String, block: suspend () -> T): T {
        _busy.value = label
        try { return block() } finally { _busy.value = null; _changes.value++ }
    }

    /** The 「假模型」 preset, every fake behaviour as one of its models; made again after a wipe or a snapshot without it. */
    suspend fun ensurePreset(core: SimpleTavernCore) {
        val existing = try { core.getPreset(PRESET_ID) } catch (_: StError.NotFound) { null }
        val base = "http://127.0.0.1:${FakeLlmServer.DEFAULT_PORT}"
        val models = FakeLlmServer.Mode.entries.map { it.model }
        val current = existing?.let { runCatching { JSONObject(it.configJson) }.getOrNull() }
        val modelsNow = current?.optJSONArray("models")?.let { a -> (0 until a.length()).map { a.optString(it) } }
        if (current != null && current.optString("baseUrl") == base && modelsNow == models && core.hasProviderCredential(PRESET_ID)) return
        val config = (current ?: JSONObject())
            .put("protocol", "openai_compatible_chat")
            .put("baseUrl", base)
            .put("model", current?.optString("model")?.takeIf { it in models } ?: FakeLlmServer.Mode.THINK.model)
            .put("models", JSONArray(models))
        val now = Instant.now().toString()
        core.savePreset(existing?.copy(configJson = config.toString(), updatedAt = now) ?: ModelPreset(PRESET_ID, PRESET_NAME, config.toString(), now, now))
        core.setProviderCredential(PRESET_ID, FakeLlmServer.KEY)
        Log.i(TAG, "fake preset ready")
    }

    const val TAG = "StDev"
}
