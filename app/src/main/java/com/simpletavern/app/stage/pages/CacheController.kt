package com.simpletavern.app.stage.pages

import androidx.compose.runtime.*
import com.simpletavern.core.api.*
import com.simpletavern.core.model.*
import kotlinx.coroutines.*

internal enum class CacheScreen { Overview, Resource, New, Cloud, Cleanup, Prices }

/** No commands are persisted or replayed. After returning to the screen, only observe unfinished work. */
@Stable
internal class CacheController(val source: CacheSessionSource, val member: CacheMember, private val scope: CoroutineScope) {
    var panel by mutableStateOf<CachePanel?>(null)
        private set
    var screen by mutableStateOf(CacheScreen.Overview)
        private set
    var selected by mutableStateOf<GeminiCacheEntry?>(null)
        private set
    var cloud by mutableStateOf<GeminiCacheTaskProgress?>(null)
        private set
    var page by mutableIntStateOf(0)
        private set
    var working by mutableStateOf(false)
        private set
    var activeId by mutableStateOf<String?>(null)
        private set
    var message by mutableStateOf<String?>(null)
    var failure by mutableStateOf<String?>(null)
    var resumed by mutableStateOf(false)
        private set
    private var stopRequested = false
    var stopping by mutableStateOf(false)
        private set

    fun open(next: CacheScreen, entry: GeminiCacheEntry? = null) {
        if (working) return
        if (screen == CacheScreen.Cloud) {
            cloud = null
            page = 0
        }
        screen = next
        selected = entry
        failure = null
        message = null
    }

    private suspend fun read() {
        val fresh = withContext(Dispatchers.IO) { source.load(member.id) }
        if (fresh.owner != panel?.owner) { cloud = null; page = 0 }
        panel = fresh
        selected?.state?.let { old ->
            selected = fresh.inspection.entries.find { it.state.owner == old.owner && it.state.name == old.name }
            if (selected == null) screen = CacheScreen.Overview
        }
    }

    private fun work(action: suspend () -> Unit) {
        if (working) return
        working = true
        failure = null
        message = null
        stopRequested = false
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                failure = cacheProblem(e)
                // A timeout after submission is ambiguous. Re-read local evidence, never submit again.
                try { read() } catch (cancel: CancellationException) { throw cancel } catch (_: Exception) { }
            } finally {
                resumed = false
                working = false
                activeId = null
                stopping = false
            }
        }
    }

    fun refresh() = work {
        read()
        for (pending in panel?.inspection?.pending.orEmpty()) {
            if (pending.automatic) continue
            resumed = true
            message = "正在等待之前的${cacheAction(pending.action)}操作结束。"
            val result = wait(pending.taskId)
            report(result)
            read()
        }
    }

    fun stop() {
        val id = activeId ?: return
        if (stopping || resumed) return
        stopping = true
        stopRequested = true
        scope.launch {
            try { withContext(Dispatchers.IO) { source.stop(id) } }
            catch (e: Exception) { if (activeId == id) failure = cacheProblem(e) }
            finally { if (activeId == id) stopping = false }
        }
    }

    private suspend fun wait(id: String): GeminiCacheTaskProgress {
        activeId = id
        return try { withContext(Dispatchers.IO) { source.await(id) } }
        finally { activeId = null; stopping = false }
    }

    private fun report(result: GeminiCacheTaskProgress) {
        if (result.phase == "completed" && result.remoteCompleted) message = cacheResult(result)
        else failure = cacheResult(result)
    }

    fun choose(entry: GeminiCacheEntry?) = work {
        val binding = if (entry == null) null else requireNotNull(entry.bindingTaskId)
        withContext(Dispatchers.IO) { source.select(member.id, binding) }
        read()
        message = if (binding == null) "已取消选择，云端资源仍保留。" else "已选择。发送时会核对上下文是否一致。"
    }

    fun run(command: CacheCommand) = work {
        // Invalidate a continuation before dispatch, including cancellation and unknown outcomes.
        if (command is CacheCommand.ListAccount) {
            if (command.previous == null) page = 0
            cloud = null
        }
        val id = withContext(Dispatchers.IO) { source.start(command) }
        val result = wait(id)
        report(result)
        read()
        if (result.phase != "completed" || !result.remoteCompleted) return@work
        when (command) {
            is CacheCommand.ListAccount -> if (result.owner == panel?.owner) {
                page++
                cloud = result
                message = null
            }
            is CacheCommand.Create -> {
                selected = panel?.inspection?.entries?.firstOrNull { it.state.owner == result.owner && it.state.name == result.resourceName }
                screen = if (selected == null) CacheScreen.Overview else CacheScreen.Resource
            }
            is CacheCommand.Delete -> { screen = CacheScreen.Overview; selected = null; cloud = null }
            else -> cloud = null
        }
    }

    fun cleanup(entries: List<GeminiCacheEntry>) = work {
        require(entries.isNotEmpty() && entries.all { it.mutable && !it.selected && it.state.status == "expired" })
        var completed = 0
        for (entry in entries) {
            currentCoroutineContext().ensureActive()
            if (stopRequested) break
            message = "正在清理 ${completed + 1} / ${entries.size}"
            try {
                val id = withContext(Dispatchers.IO) { source.start(CacheCommand.Delete(entry)) }
                val result = wait(id)
                if (result.phase != "completed" || !result.remoteCompleted) { failure = cacheResult(result); break }
                completed++
            } catch (error: Exception) { failure = cacheProblem(error); break }
        }
        cloud = null
        read()
        screen = CacheScreen.Overview
        message = "已清理 $completed / ${entries.size} 项。"
    }
}
