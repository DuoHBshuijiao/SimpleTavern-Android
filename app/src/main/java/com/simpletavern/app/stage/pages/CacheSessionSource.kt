package com.simpletavern.app.stage.pages

import com.simpletavern.core.api.*
import com.simpletavern.core.model.*
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal data class CacheMember(val id: String?, val name: String)
internal data class CachePanel(
    val connection: ProviderSelection?, val preset: String?, val inspection: GeminiCacheInspection,
) {
    val owner get() = inspection.owner
    val mode get() = connection?.promptCache?.mode
    val canBind get() = owner != null && connection != null && (mode == null || mode == "explicit")
    val explain: String? get() = when {
        connection == null -> "当前连接不可用，请检查会话模型、密钥和缓存策略。"
        connection.protocol != LlmProtocol.GEMINI_GENERATE_CONTENT -> "当前连接不使用 Gemini 原生协议。可在默认连接或模型预设里调整缓存策略。"
        owner == null -> "请检查 Gemini 开发者接口或 Vertex 的地址、模型和凭据。"
        !canBind -> "当前策略不使用显式资源。需要使用时，请在连接里更改策略。"
        else -> null
    }
}

internal sealed interface CacheCommand {
    data class Create(val preview: GeminiCachePrefixPreview) : CacheCommand
    data class ListAccount(val owner: GeminiCacheOwner, val previous: String? = null) : CacheCommand
    data class Inspect(val entry: GeminiCacheEntry) : CacheCommand
    data class Renew(val entry: GeminiCacheEntry, val seconds: Long) : CacheCommand
    data class Delete(val entry: GeminiCacheEntry) : CacheCommand
}

internal interface CacheSessionSource {
    fun generationChanges(): Flow<Unit> = emptyFlow()
    suspend fun members(): List<CacheMember>
    suspend fun load(member: String?): CachePanel
    suspend fun preview(member: String?, history: Boolean, ttl: Long): GeminiCachePrefixPreview
    suspend fun select(member: String?, binding: String?)
    suspend fun start(command: CacheCommand): String
    suspend fun await(id: String): GeminiCacheTaskProgress
    suspend fun stop(id: String)
    suspend fun storage(id: String): GeminiCacheStorageView
    suspend fun prices(): GeminiCachePricingSnapshot
    suspend fun savePrices(rules: List<GeminiCachePricingRule>, expected: PricingVersion)
}

/** Each remote action goes through the core's task/lease checks. No account discovery on entry. */
internal class DeviceCacheSource(private val core: SimpleTavernCore, private val chatId: String) : CacheSessionSource {
    // Watch only changes to this chat's generation IDs. Streaming tokens never trigger a reload.
    override fun generationChanges(): Flow<Unit> = core.observeActiveTasks().map { tasks ->
        tasks.filter { it.chatId == chatId && (it.kind == TaskKind.CHAT_GENERATION || it.kind == TaskKind.GROUP_GENERATION) }
            .map { it.id }.toSet()
    }.distinctUntilChanged().drop(1).map { Unit }

    override suspend fun members(): List<CacheMember> {
        val chat = core.getChat(chatId)
        if (!chat.isGroup) return listOf(CacheMember(null, chat.title))
        return chat.memberIds.mapIndexed { index, id ->
            val name = try { core.getCharacter(id).name } catch (_: StError.NotFound) { "成员 ${index + 1}" }
            CacheMember(id, name)
        }.ifEmpty { listOf(CacheMember(null, chat.title)) }
    }

    override suspend fun load(member: String?): CachePanel {
        val provider = try { core.previewProvider(chatId, member) } catch (_: StError) { null }
        val preset = provider?.presetId?.let { try { core.getPreset(it).name } catch (_: StError.NotFound) { null } }
        return CachePanel(provider, preset, core.inspectGeminiCaches(chatId, member))
    }

    override suspend fun preview(member: String?, history: Boolean, ttl: Long) =
        core.previewGeminiCacheCreate(chatId, member, history, ttl)

    override suspend fun select(member: String?, binding: String?) {
        if (binding != null) {
            val current = load(member)
            if (!current.canBind || current.inspection.entries.none { it.bindingTaskId == binding && it.usable })
                throw StError.Conflict("cache selection changed")
        }
        core.setGeminiCacheForGeneration(chatId, binding?.let { GeminiCacheGenerationSelection(it) }, member)
    }

    override suspend fun start(command: CacheCommand): String = when (command) {
        is CacheCommand.Create -> core.startGeminiCacheCreate(command.preview)
        is CacheCommand.ListAccount -> {
            val member = command.owner.characterId
            if (core.inspectGeminiCaches(chatId, member).owner != command.owner) throw StError.Conflict("connection changed")
            core.startGeminiCacheList(chatId, member, pageSize = 25, previousListTaskId = command.previous)
        }
        is CacheCommand.Inspect -> core.startGeminiCacheOperation(chatId, requireNotNull(command.entry.inspectTaskId),
            GeminiCacheAction.GET)
        is CacheCommand.Renew -> core.startGeminiCacheOperation(chatId, requireNotNull(command.entry.state.confirmedTaskId),
            GeminiCacheAction.UPDATE_TTL, ttlSeconds = command.seconds)
        is CacheCommand.Delete -> {
            val state = command.entry.state
            if (command.entry.selected || command.entry.bindingTaskId != null &&
                core.getGeminiCacheForGeneration(chatId, state.owner.characterId)?.taskId == command.entry.bindingTaskId)
                throw StError.Conflict("clear cache selection first")
            core.startGeminiCacheCleanup(chatId, requireNotNull(state.confirmedTaskId), state.frontierTaskIds)
        }
    }.id

    override suspend fun await(id: String): GeminiCacheTaskProgress {
        core.observeActiveTasks().first { tasks -> tasks.none { it.id == id } }
        return core.getGeminiCacheOperation(id)
    }

    override suspend fun stop(id: String) { core.stopTask(id) }
    override suspend fun storage(id: String) = core.getGeminiCacheStorage(id)
    override suspend fun prices() = core.getGeminiCachePricingRules()
    override suspend fun savePrices(rules: List<GeminiCachePricingRule>, expected: PricingVersion) {
        core.replaceGeminiCachePricingRules(rules, expected)
    }
}

internal fun cacheProblem(error: Throwable): String = when (error) {
    is CancellationException -> throw error
    is StError.Conflict -> "连接、缓存或使用状态已变化。请刷新本机记录，必要时重新向云端核对。"
    is StError.NotFound -> "会话或缓存记录已移除。"
    is StError.Unsupported -> if (error.message?.contains("MCP") == true)
        "已启用 MCP 工具，需联网获取工具定义。请使用生成时自动缓存，或先停用这些工具。"
        else "此连接或上下文暂不支持这个操作。"
    is StError.Validation -> "请检查模型、凭据、有效期和上下文范围。"
    else -> "操作未完成。请先核对云端状态，避免重复提交。"
}

internal fun cacheTime(iso: String): String = try {
    OffsetDateTime.parse(iso).atZoneSameInstant(ZoneId.systemDefault()).format(cacheTimeFormat)
} catch (_: Exception) { "时间未知" }
private val cacheTimeFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
internal fun cacheTtl(raw: String): Long? =
    raw.trim().takeIf { it.length in 1..6 && it.all(Char::isDigit) }?.toLongOrNull()?.takeIf { it in 1..604800 }

internal fun cacheDuration(seconds: Long) = when {
    seconds % 86400L == 0L -> "${seconds / 86400} 天"
    seconds % 3600L == 0L -> "${seconds / 3600} 小时"
    seconds % 60L == 0L -> "${seconds / 60} 分钟"
    else -> "$seconds 秒"
}

internal fun cacheStatus(state: GeminiCacheResourceState, now: Instant = Instant.now()): String = when (state.status) {
    "available" -> if (state.metadata?.expireTime?.let { !Instant.parse(it).isAfter(now) } == true) "已过期" else "可用"
    "expired" -> "已过期"
    "deleted" -> "已删除"
    "pending" -> "处理中"
    "ambiguous" -> "记录冲突"
    else -> "待核对"
}

internal fun cacheAction(action: GeminiCacheAction) = when (action) {
    GeminiCacheAction.CREATE -> "创建"
    GeminiCacheAction.GET -> "核对"
    GeminiCacheAction.UPDATE_TTL, GeminiCacheAction.UPDATE_EXPIRY -> "续期"
    GeminiCacheAction.DELETE -> "删除"
    GeminiCacheAction.LIST -> "查询云端"
}

internal fun cacheResult(op: GeminiCacheTaskProgress): String {
    val name = cacheAction(op.action)
    return when {
        op.phase == "completed" && op.remoteCompleted -> when (op.action) {
            GeminiCacheAction.CREATE -> "已创建缓存。"
            GeminiCacheAction.GET -> "已核对云端状态。"
            GeminiCacheAction.LIST -> "已取得云端列表。"
            GeminiCacheAction.DELETE -> "已删除云端缓存。"
            else -> "已更新有效期。"
        }
        op.remoteCompleted -> "云端已完成$name，本机任务已结束。请核对资源。"
        op.httpAttempted && op.action !in setOf(GeminiCacheAction.LIST, GeminiCacheAction.GET) ->
            "${name}请求已发出，云端结果未知。请先核对，避免重复提交。"
        op.phase == "stopped" -> "已停止$name。"
        op.phase == "interrupted" -> "$name 已中断。"
        else -> "${name}未完成，请检查连接、凭据和服务限制。"
    }
}
