package com.simpletavern.core.api

import android.os.SystemClock
import com.simpletavern.core.data.ContentRepository
import com.simpletavern.core.data.CredentialStore
import com.simpletavern.core.model.ModelPreset
import com.simpletavern.core.model.StError
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Keep token rotation serialized with the existing adapter's state transitions. Cancel only the child
 * request for this login/preset, even when the caller is waiting for the same lock to log out.
 */
internal class ProviderAuthOperations {
    private class Request(@Volatile var presetId: String?, val loginId: String?)
    private val running = ConcurrentHashMap<Job, Request>()
    private val mutex = Mutex()

    suspend fun <T> withLock(presetId: String? = null, loginId: String? = null, block: suspend () -> T): T {
        if (presetId == null && loginId == null) return mutex.withLock { block() }
        return coroutineScope {
            val request = async(start = CoroutineStart.LAZY) { mutex.withLock { block() } }
            running[request] = Request(presetId, loginId)
            try { request.await() } finally { running.remove(request) }
        }
    }

    suspend fun bind(presetId: String) {
        running[currentCoroutineContext().job]?.presetId = presetId
    }

    // Offline preprocessing may already own Room. A refresh needs Room again to publish its result.
    suspend fun <T> connection(presetId: String, allowRefresh: Boolean, block: suspend () -> T): T =
        if (allowRefresh) withLock(presetId, block = block) else block()

    fun cancel(loginId: String) = running.forEach { (job, task) -> if (task.loginId == loginId) job.cancel() }
    fun logout(presetId: String) = running.forEach { (job, task) -> if (task.presetId == presetId) job.cancel() }
}

/** Provider ID alone is insufficient: a pending attempt belongs to exactly the preset that started it. */
internal suspend fun ContentRepository.requireAuthPreset(expected: ModelPreset) {
    if (getPreset(expected.id) != expected) throw StError.Conflict("预设已更改，请重新登录。")
}

/** No network inside Room. Once storage starts, the credential and its completed state travel together. */
internal suspend fun ContentRepository.saveAuthSecret(
    preset: ModelPreset, credentials: CredentialStore, key: String, value: String, deadline: Long = Long.MAX_VALUE,
    completed: () -> Unit = {},
): Boolean = transaction {
    requireAuthPreset(preset)
    currentCoroutineContext().ensureActive()
    if (SystemClock.elapsedRealtime() >= deadline) return@transaction false
    withContext(NonCancellable) {
        credentials.putSecret(key, value)
        completed()
    }
    true
}
