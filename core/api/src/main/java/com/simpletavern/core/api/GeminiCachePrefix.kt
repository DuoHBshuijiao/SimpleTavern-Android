package com.simpletavern.core.api

import com.simpletavern.core.data.CredentialStore
import com.simpletavern.core.data.Jsonx
import com.simpletavern.core.llm.GeminiCacheConnection
import com.simpletavern.core.llm.ProviderConfig
import com.simpletavern.core.llm.ProviderHttpOptions
import com.simpletavern.core.memory.ContextTokens
import com.simpletavern.core.model.*
import java.security.MessageDigest
import kotlinx.serialization.json.*

/** Display-only values. No prompt, request, credential, tool arguments, attachment names or replay handle. */
class GeminiCachePrefixPreview internal constructor(
    val owner: GeminiCacheOwner,
    val ttlSeconds: Long,
    val historyTail: Boolean,
    val systemCharacters: Int,
    val toolCount: Int,
    val availableHistoryMessages: Int,
    val historyMessages: Int,
    val attachmentCount: Int,
    val estimatedTokens: Int,
    val pricing: GeminiCacheFrozenPrice,
    val canCreate: Boolean,
    val warning: String?,
) {
    override fun toString() = "GeminiCachePrefixPreview(<summary>)"
}

/** Leave the newest message outside the cache. A tool result belongs to the entire preceding call group. */
internal fun geminiHistoryPrefix(messages: List<ContextMessage>): List<ContextMessage> {
    val history = messages.filter { it.role != ChatRole.system }
    if (history.isEmpty()) return emptyList()
    var end = history.lastIndex
    while (end >= 0 && history[end].role == ChatRole.tool) end--
    if (end < history.lastIndex && (end < 0 || history[end].role != ChatRole.assistant ||
            history[end].toolCallsJson.isNullOrBlank())) throw StError.Validation("工具结果缺少对应的调用，无法缓存这段历史")
    return history.take(end)
}

/** Construct an identity snapshot only. Never call OAuth connection() or refresh an expiring token here. */
internal suspend fun offlineCacheProvider(selection: ProviderSelection, headers: ProviderHeaderSettings,
    outputTokens: Int, credentials: CredentialStore): ProviderConfig {
    if (selection.protocol != LlmProtocol.GEMINI_GENERATE_CONTENT)
        throw StError.Unsupported("显式资源仅支持 Gemini 原生协议")
    val vertex = selection.authStyle == "google_service_account"
    if (selection.credentialId.startsWith(CredentialStore.OAUTH_PREFIX) && !vertex)
        throw StError.Unsupported("当前登录方式不支持显式缓存")
    val ids = if (vertex) headers.credentialIds else headers.credentialIds + selection.credentialId
    val secrets = credentials.getSecrets(ids)
    val auth = if (vertex) "bearer" else selection.authStyle
    val base = headers.resolve(secrets, auth, selection.apiVersion)
    val options = if (vertex) {
        // Match the durable account identity used by GeminiCacheConnection, not a short-lived IAM token.
        val account = credentials.getOAuthSecret(selection.credentialId)?.let { Jsonx.decodeOrNull<JsonObject>(it) }
            ?: throw StError.Validation("请先配置 Vertex 服务账号")
        fun field(key: String) = (account[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: throw StError.Validation("Vertex 服务账号信息不完整")
        ProviderHttpOptions(auth, base.headers, base.credentialMaterials + listOf(
            field("privateKey"), "google-service-account:${field("clientEmail")}"), base.apiVersion)
    } else base
    if (options.apiVersion != null) throw StError.Unsupported("当前 API 版本不支持显式缓存")
    return ProviderConfig(selection.credentialId, selection.protocol, selection.baseUrl,
        secrets[selection.credentialId].orEmpty(), selection.model, extra = mapOf("max_tokens" to outputTokens.toString()),
        httpOptions = options, presetId = selection.presetId)
}

internal class GeminiPrefixProof(provider: ProviderConfig, encodedRequest: ByteArray) {
    private val connection = GeminiCacheConnection(provider)
    private val fingerprint = fingerprint(encodedRequest)
    fun matches(provider: ProviderConfig, current: GeminiPrefixProof) =
        connection.matches(provider) && fingerprint.contentEquals(current.fingerprint)
    fun matchesConnection(provider: ProviderConfig) = connection.matches(provider)
    private fun fingerprint(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)
    override fun toString() = "GeminiPrefixProof(<private>)"
}

internal class GeminiPrefixInput(val preview: GeminiCachePrefixPreview, val request: GeminiCacheCreateRequest,
    val provider: ProviderConfig, val proof: GeminiPrefixProof) {
    override fun toString() = "GeminiPrefixInput(<private>)"
}

internal suspend fun SimpleTavernCore.cachePrefix(session: ChatSession, owner: GeminiCacheOwner, provider: ProviderConfig,
    historyTail: Boolean, ttlSeconds: Long, price: GeminiCacheFrozenPrice): GeminiPrefixInput {
    val (messages, tools) = cachePrefixInputs(session, owner.characterId, provider)
    val system = messages.filter { it.role == ChatRole.system }.joinToString("\n") { it.content }.ifBlank { "" }
    val available = geminiHistoryPrefix(messages)
    val history = if (historyTail) available else emptyList()
    val request = GeminiCacheCreateRequest(session.id, system, ttlSeconds, owner.characterId,
        tools.takeIf { it.isNotEmpty() }?.toString(), history)
    val encoded = Jsonx.encode(request).toByteArray(Charsets.UTF_8)
    val count = history.sumOf { it.attachments.size }
    val estimate = ContextTokens.text(system).toLong() + ContextTokens.tools(request.toolsJson) +
        history.sumOf { ContextTokens.message(it).toLong() }
    val blocked = when {
        ttlSeconds !in 1..604800 -> "缓存时长须在 1 秒至 7 天之间"
        !session.isGroup && owner.characterId == session.characterId -> "单人会话请使用当前会话的连接"
        session.isGroup && owner.characterId == null -> "请先选择群聊成员"
        system.isEmpty() && tools.isEmpty() && history.isEmpty() -> "没有可以缓存的系统提示、工具或历史消息"
        count > 20 -> "历史附件超过 20 项，请缩短上下文"
        history.size > 4096 || encoded.size > 1_048_576 -> "缓存前缀超过 4096 条消息或 1 MiB，请缩短上下文"
        else -> null
    }
    val preview = GeminiCachePrefixPreview(owner, ttlSeconds, historyTail, system.length, tools.size,
        available.size, history.size, count, estimate.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), price, blocked == null,
        blocked ?: if (count > 0) "历史包含附件，确认后可能上传到服务商。" else null)
    return GeminiPrefixInput(preview, request, provider, GeminiPrefixProof(provider, encoded))
}
