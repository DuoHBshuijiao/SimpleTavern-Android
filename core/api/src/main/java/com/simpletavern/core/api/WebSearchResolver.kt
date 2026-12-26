package com.simpletavern.core.api

import androidx.room.withTransaction
import com.simpletavern.core.data.ContentRepository
import com.simpletavern.core.data.CredentialStore
import com.simpletavern.core.data.Jsonx
import com.simpletavern.core.data.NativeJsonInput
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.data.db.AppSettingsEntity
import com.simpletavern.core.llm.ProviderConfig
import com.simpletavern.core.llm.isDeepSeekChatEndpoint
import com.simpletavern.core.model.*
import com.simpletavern.core.tools.GenerationSearchPlan
import com.simpletavern.core.tools.WebSearchService
import com.simpletavern.core.tools.WebSearchSession
import com.simpletavern.core.tools.WebSearchAccountSession
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** Database/credential snapshot only. resolve() must run after releasing the data gate/transaction. */
class PreparedWebSearchStatus internal constructor(private val status: WebSearchStatus,
    private val sessions: Map<String, WebSearchAccountSession>) {
    suspend fun resolve(): WebSearchStatus = coroutineScope {
        val pending = sessions.mapValues { (_, session) -> async { session.fetch() } }
        status.copy(accounts = status.accounts.mapValues { (provider, previous) -> pending[provider]?.await() ?: previous })
    }
    override fun toString() = "PreparedWebSearchStatus(credentials=<redacted>)"
}

/** Explicit per-source search selection; never borrow a different source's credential. */
class WebSearchResolver(private val db: AppDatabase, private val credentials: CredentialStore,
    private val service: WebSearchService,
    private val cacheSearchMode: suspend (GeminiCacheGenerationSelection) -> String? = { null }) {
    private val processEpoch = UUID.randomUUID().toString()
    private suspend fun epoch() = "$processEpoch:${db.fileChanges().restoreEpoch().orEmpty()}"
    private fun scope(assistantId: String?): String {
        if (assistantId != null && (assistantId.isBlank() || assistantId.toByteArray(Charsets.UTF_8).size > 1024 || assistantId.any(Char::isISOControl)))
            throw StError.Validation("invalid search configuration scope")
        return assistantId?.let { "assistant:$it" } ?: "global"
    }
    private fun connection(config: WebSearchConfiguration, provider: String) = when (provider) {
        "tavily" -> config.tavily; "bocha" -> config.bocha; "brave" -> config.brave; else -> null
    }
    private fun validate(config: WebSearchConfiguration) {
        if (config.provider !in WebSearchService.PROVIDERS || config.geminiSearch !in setOf("native", "independent"))
            throw StError.Validation("invalid search provider or Gemini search mode")
        WebSearchService.PROVIDERS.forEach { provider -> connection(config, provider)?.let { service.validate(provider, it) } }
    }
    private suspend fun read(assistantId: String?): Pair<WebSearchConfigurationRecord, Boolean> {
        val target = scope(assistantId)
        if (assistantId != null && db.config().assistantSettingsBytes(assistantId) == null) throw StError.NotFound("search assistant scope missing")
        val rowId = "web_search_v1:$target"
        if ((db.config().settingsBytes(rowId) ?: 0) > 65_536) throw StError.Validation("search configuration exceeds 64 KiB")
        val raw = db.config().getSettings(rowId)?.settingsJson
        if (raw != null) {
            NativeJsonInput.parse(raw)
            val record = Jsonx.decodeOrNull<WebSearchConfigurationRecord>(raw) ?: throw StError.Validation("invalid search configuration JSON")
            if (record.version != 1 || record.revision < 0) throw StError.Validation("unsupported search configuration version")
            validate(record.configuration)
            return record to true
        }
        val bytes = if (assistantId == null) db.config().settingsBytes("global") else db.config().assistantSettingsBytes(assistantId)
        if ((bytes ?: 0) > 262_144) throw StError.Validation("source settings exceed search read budget")
        val settings = if (assistantId == null) db.config().getSettings()?.settingsJson else db.config().getAssistant(assistantId)?.settingsJson
        val root = settings?.let { runCatching { NativeJsonInput.parse(it) as? JsonObject }.getOrNull()
            ?: throw StError.Validation("source search settings are invalid") }
        val ws = root?.get("webSearch")?.takeIf { it != JsonNull }?.let { it as? JsonObject ?: throw StError.Validation("webSearch must be an object") }
        fun text(obj: JsonObject?, key: String) = (obj?.get(key) as? JsonPrimitive)?.contentOrNull
        fun fromSource(provider: String): WebSearchConnection? {
            val obj = ws?.get(provider)?.takeIf { it != JsonNull }?.let { it as? JsonObject ?: throw StError.Validation("search connection must be an object") } ?: return null
            if (listOf("apiKey", "token", "api_key").any { !text(obj, it).isNullOrBlank() })
                throw StError.Validation("move search secrets into encrypted credential storage")
            val params = obj["parametersJson"]?.let { (it as? JsonPrimitive)?.contentOrNull ?: throw StError.Validation("search parametersJson must be text") }
                ?: JsonObject(obj.filterKeys { it in WebSearchService.PARAMETERS.getValue(provider) }).toString()
            return WebSearchConnection(text(obj, "credentialId") ?: "web-search:$target:$provider", text(obj, "baseUrl"), params)
        }
        val config = WebSearchConfiguration(text(ws, "provider") ?: "tavily", text(ws, "geminiSearch") ?: "native",
            fromSource("tavily"), fromSource("bocha"), fromSource("brave"))
        validate(config)
        return WebSearchConfigurationRecord(configuration = config) to false
    }
    private suspend fun snapshot(assistantId: String?): WebSearchConfigurationSnapshot {
        val (record, dedicated) = read(assistantId)
        val version = WebSearchVersion(scope(assistantId), epoch(), record.revision, if (dedicated) null else Jsonx.encode(record.configuration))
        val configured = WebSearchService.PROVIDERS.associateWith { provider -> connection(record.configuration, provider)
            ?.let { credentials.hasSecret(it.credentialId) } ?: false }
        return WebSearchConfigurationSnapshot(record, version, configured)
    }
    suspend fun get(assistantId: String? = null) = withContext(Dispatchers.IO) { db.withTransaction { snapshot(assistantId) } }
    suspend fun prepareStatus(assistantId: String? = null, fetchAccounts: Boolean = false): PreparedWebSearchStatus = withContext(Dispatchers.IO) { db.withTransaction {
        val (record, dedicated) = read(assistantId)
        val config = record.configuration
        val version = WebSearchVersion(scope(assistantId), epoch(), record.revision, if (dedicated) null else Jsonx.encode(config))
        val sessions = linkedMapOf<String, WebSearchAccountSession>()
        val statuses = WebSearchService.PROVIDERS.associateWith { provider ->
            val connection = connection(config, provider)
            val secret = connection?.let { credentials.getSecret(it.credentialId) }
            val warnings = if (provider == "brave") listOf("account_query_unsupported", "search_result_storage_rights_required") else emptyList()
            when {
                connection == null || secret.isNullOrBlank() -> WebSearchAccountStatus(provider, false, WebSearchAccountState.NOT_CONFIGURED, warnings = warnings)
                !fetchAccounts -> WebSearchAccountStatus(provider, true,
                    if (provider == "brave") WebSearchAccountState.UNSUPPORTED else WebSearchAccountState.NOT_CHECKED, warnings = warnings)
                else -> try {
                    sessions[provider] = service.prepareAccount(provider, connection, secret)
                    WebSearchAccountStatus(provider, true, WebSearchAccountState.NOT_CHECKED, warnings = warnings)
                } catch (_: StError.Validation) {
                    WebSearchAccountStatus(provider, true, WebSearchAccountState.FAILED, errorCode = "web_search_credential_invalid", warnings = warnings)
                }
            }
        }
        PreparedWebSearchStatus(WebSearchStatus(configurationVersion = version, provider = config.provider,
            capturedAt = Instant.now().toString(), accounts = statuses), sessions)
    } }
    suspend fun save(config: WebSearchConfiguration, expected: WebSearchVersion, assistantId: String? = null) = withContext(Dispatchers.IO) { db.withTransaction {
        val before = snapshot(assistantId)
        if (before.version != expected) throw StError.Conflict("search configuration changed; refresh before saving")
        validate(config)
        if (before.value.revision == Long.MAX_VALUE) throw StError.Validation("search revision exhausted")
        val record = WebSearchConfigurationRecord(revision = before.value.revision + 1, configuration = config, updatedAt = Instant.now().toString())
        val raw = Jsonx.encode(record)
        if (raw.toByteArray(Charsets.UTF_8).size > 65_536) throw StError.Validation("search configuration exceeds 64 KiB")
        db.config().upsertSettings(AppSettingsEntity("web_search_v1:${scope(assistantId)}", raw, record.updatedAt!!))
        snapshot(assistantId)
    } }
    suspend fun prepare(assistantId: String? = null): WebSearchSession = withContext(Dispatchers.IO) { db.withTransaction {
        val config = read(assistantId).first.configuration
        val connection = connection(config, config.provider) ?: throw StError.Search("web_search_not_configured", "selected search provider is not configured")
        val secret = credentials.getSecret(connection.credentialId) ?: throw StError.Search("web_search_not_configured", "selected search credential is missing")
        service.prepare(config.provider, connection, secret, scope(assistantId))
    } }
    private val content = ContentRepository(db)

    private suspend fun assistantScope(chat: ChatSession, member: String?, requested: String?): String? {
        val bound = chat.overrides.assistant?.assistantId
        if (requested != null || bound != null) {
            val id = requested ?: bound!!
            scope(id)
            if (bound != null && bound != id || db.config().assistantSettingsBytes(id) == null ||
                chat.sourceNamespace != db.config().assistantSource(id))
                throw StError.Conflict("搜索配置不属于当前助手或来源")
            return id
        }
        val namespace = chat.sourceNamespace ?: return null
        if (namespace.substringBefore(':') == "rikka_hub") {
            val actor = content.getCharacter(member ?: chat.characterId)?.takeIf { it.sourceNamespace == namespace }
                ?: throw StError.Conflict("找不到本成员的来源助手")
            return content.sourceAssistant(actor)?.id ?: throw StError.Conflict("找不到本成员的搜索配置")
        }
        // A desktop archive can contain settings.json and several separate assistant records.
        // Use its exact settings mapping and never let a stale mapping fall through to another account.
        val imported = db.imports().getIdMap("${namespace.length}:$namespace:source_settings", "0::settings")
        if (imported != null) {
            scope(imported.targetId)
            if (imported.entityType != "source_settings" || db.config().assistantSource(imported.targetId) != namespace)
                throw StError.Conflict("导入的搜索配置与会话来源不一致")
            return imported.targetId
        }
        return db.config().assistantIdsForSource(namespace).singleOrNull()
            ?: throw StError.Conflict("当前来源没有唯一的助手搜索配置")
    }

    private data class Route(val preview: WebSearchPreview, val session: WebSearchSession? = null)

    internal suspend fun preview(chat: ChatSession, characterId: String?, options: WebSearchOptions,
                                 providers: ProviderResolver, override: ProviderConfig? = null,
                                 legacyDirectCall: Boolean = false): WebSearchPreview = withContext(Dispatchers.IO) {
        val member = characterId?.takeUnless { !chat.isGroup && it == chat.characterId }
        val selection = try {
            override?.selection(chat.memberSettings[member]?.model?.takeIf(String::isNotBlank))
                ?: providers.preview(chat, member)
        } catch (_: StError) { null }
        val cache = if (override != null) override.cachePlan?.selection
            else if (selection?.promptCache?.mode in setOf(null, "explicit")) providers.selectedCache(chat.id, member) else null
        // Never acquire cache control from inside a Room transaction.
        val tools = override?.cachedContext?.webSearchMode ?: cache?.let { cacheSearchMode(it) }
        db.withTransaction {
            route(chat, member, options, selection, cache, tools, legacyDirectCall).preview
        }
    }

    internal suspend fun validateRoutes(chat: ChatSession, override: ProviderConfig?, speakers: List<String?>,
                                        options: WebSearchOptions, providers: ProviderResolver) {
        if (!options.enabled) {
            // Ordinary offline turns touch only the in-memory selection map. An ignored or unrelated
            // cache must not turn a disabled search into an additional credential/configuration check.
            for (member in speakers) {
                val selection = if (override != null) override.cachePlan?.selection else providers.selectedCache(chat.id, member)
                val mode = override?.cachedContext?.webSearchMode ?: selection?.let { cacheSearchMode(it) } ?: continue
                if (mode == "disabled") continue
                if (override == null && providers.preview(chat, member).promptCache?.mode !in setOf(null, "explicit")) continue
                throw StError.Conflict("手选缓存包含联网工具，请先清除缓存选择或重新确认联网方式")
            }
            return
        }
        if (speakers.isEmpty()) throw StError.Conflict("没有可确认联网搜索的成员")
        speakers.forEach {
            preview(chat, it, options, providers, override, legacyDirectCall = options.confirmedRoutes == null).checkRoute(options)
        }
    }

    suspend fun forGeneration(chat: ChatSession, provider: ProviderConfig, options: WebSearchOptions,
                              characterId: String? = null): GenerationSearchPlan {
        val member = characterId?.takeUnless { !chat.isGroup && it == chat.characterId }
        val cache = provider.cachePlan?.selection
        val tools = provider.cachedContext?.webSearchMode ?: cache?.let { cacheSearchMode(it) }
        if (!options.enabled) {
            if (tools != null && tools != "disabled")
                throw StError.Conflict("手选缓存包含联网工具，请先清除缓存选择或重新确认联网方式")
            return GenerationSearchPlan()
        }
        return withContext(Dispatchers.IO) { db.withTransaction {
            val (view, session) = route(chat, member, options, provider.selection(), cache, tools,
                legacyDirectCall = options.confirmedRoutes == null)
            view.checkRoute(options)
            GenerationSearchPlan(native = view.mode == "native", session = session, searchEnabled = view.searchEnabled,
                fetchEnabled = view.fetchEnabled, deepSeek = view.provider == "deepseek")
        } }
    }

    private fun ProviderConfig.selection(modelOverride: String? = null) =
        ProviderSelection(presetId, providerId, protocol, baseUrl, modelOverride ?: model, hasCredential = true,
            catalogProviderId = "amazon-bedrock".takeIf { bedrockBackend })

    /** One local decision for both preview and the actual request. Capturing a session performs no HTTP. */
    private suspend fun route(chat: ChatSession, member: String?, options: WebSearchOptions, model: ProviderSelection?,
                              cache: GeminiCacheGenerationSelection?, cachedTools: String?, legacyDirectCall: Boolean): Route {
        val preference = options.copy(confirmedRoutes = null)
        var assistant = chat.overrides.assistant?.assistantId
        fun unavailable(why: String) = Route(WebSearchPreview(chat.id, member, assistant,
            model?.protocol, model?.model, "disabled", null, false, why, options = preference))
        if (!options.enabled) return unavailable("本次会话已关闭联网搜索")
        if (chat.isGroup && member !in chat.memberIds || !chat.isGroup && member != null)
            return unavailable("请重新选择会话中的发言成员")
        assistant = try { assistantScope(chat, member, options.assistantId) }
            catch (_: StError) { return unavailable("找不到本成员对应的搜索配置，请检查助手与导入来源") }
        model ?: return unavailable("请先检查本成员的模型、连接和凭证")
        val preset = try {
            if (model.presetId != null) {
                db.config().presetConfigJson(model.presetId)?.let { NativeJsonInput.parse(it) as? JsonObject }
                    ?: return unavailable("当前连接已失效，请重新选择模型")
            } else {
                val global = content.getSettingsJson()?.let { NativeJsonInput.parse(it) as? JsonObject }
                global?.get("llm") as? JsonObject ?: global ?: JsonObject(emptyMap())
            }
        } catch (_: StError) { return unavailable("连接配置异常，请检查当前模型的预设") }
        val protocol = model.protocol
        val gemini = protocol == LlmProtocol.GEMINI_GENERATE_CONTENT
        val endpoint = runCatching { URI(model.baseUrl) }.getOrNull()
        val host = endpoint?.host?.lowercase()
        val native = when (protocol) {
            LlmProtocol.OPENAI_RESPONSES -> "openai"
            LlmProtocol.ANTHROPIC_MESSAGES -> "anthropic".takeUnless { model.catalogProviderId == "amazon-bedrock" }
            LlmProtocol.GEMINI_GENERATE_CONTENT -> "google"
            LlmProtocol.OPENAI_COMPATIBLE -> "deepseek".takeIf { isDeepSeekChatEndpoint(model.baseUrl) }
            LlmProtocol.BEDROCK_CONVERSE -> null
        }
        val isDirect = endpoint?.scheme == "https" && endpoint.port in setOf(-1, 443) && when (native) {
            "openai" -> host in setOf("api.openai.com", "chatgpt.com")
            "anthropic" -> host == "api.anthropic.com"
            "google" -> host in setOf("generativelanguage.googleapis.com", "aiplatform.googleapis.com") ||
                host?.endsWith("-aiplatform.googleapis.com") == true
            "deepseek" -> true
            else -> false
        }
        val source = (preset["webSearchSource"] as? JsonPrimitive)?.contentOrNull
        val presetSearch = (preset["webSearchSearchEnabled"] as? JsonPrimitive)?.booleanOrNull != false
        val presetFetch = (preset["webSearchFetchEnabled"] as? JsonPrimitive)?.booleanOrNull != false
        val chatSource = if (gemini) chat.overrides.paramsJson?.let {
            val params = runCatching { NativeJsonInput.parse(it) as? JsonObject }.getOrNull()
                ?: return unavailable("会话的 Gemini 搜索配置异常")
            (params["geminiSearch"] as? JsonPrimitive)?.contentOrNull
        } else null
        // UI confirmations use the desktop default on official DeepSeek. Older direct callers historically
        // used their independent service when source was omitted. Never move them to a new billable endpoint.
        val fallback = if (native == null || native == "deepseek" && legacyDirectCall) "independent" else "native"
        val selected = options.source ?: options.geminiSearch?.takeIf { gemini } ?: chatSource
        // An explicit native route needs neither the third-party key nor a working third-party account.
        val needsConfig = (selected ?: source ?: fallback) != "native" || gemini && selected == null
        val record = if (needsConfig) try { read(assistant).first }
            catch (_: StError) { return unavailable("搜索服务配置异常，请检查服务地址与凭证") }
            else null
        val config = record?.configuration
        val mode = selected ?: if (gemini && config?.geminiSearch == "independent") "independent" else source ?: fallback
        if (mode !in setOf("native", "independent")) return unavailable("请重新选择联网搜索来源")
        val hosted = mode == "native"
        val provider = if (hosted) native else requireNotNull(config).provider
        val canSearch = presetSearch && provider != null
        val canFetch = presetFetch && hosted && provider in setOf("anthropic", "deepseek")
        val search = canSearch && options.searchEnabled
        val fetch = canFetch && options.fetchEnabled

        var session: WebSearchSession? = null
        val reason = when {
            !model.hasCredential && preset["allowUnauthenticated"] != JsonPrimitive(true) ->
                "当前模型尚未设置凭证，请先配置连接"
            hosted && native == null -> "当前连接没有原生联网工具，请选择第三方搜索"
            !presetSearch && !presetFetch -> "当前预设已禁用搜索和网页读取"
            !options.searchEnabled && !options.fetchEnabled -> "请至少选择搜索或网页读取"
            !search && !fetch && !options.searchEnabled ->
                if (!presetFetch) "当前预设已禁用网页读取" else "该服务不支持单独读取网页，请选择搜索"
            !search && !fetch -> "当前预设不允许搜索，请检查预设或选择网页读取"
            cache != null && cachedTools == null -> "手选缓存已过期或不可用，请先清除缓存选择"
            cachedTools != null && cachedTools != mode -> "手选缓存的工具与本次联网方式不匹配，请清除缓存选择或切换联网方式"
            !hosted -> {
                requireNotNull(config)
                val connection = connection(config, config.provider)
                val secret = connection?.let { credentials.getSecret(it.credentialId) }
                if (connection == null || secret.isNullOrBlank()) "请先为本成员配置所选搜索服务的凭证"
                else try {
                    session = service.prepare(config.provider, connection, secret, scope(assistant))
                    null
                } catch (_: StError) { "所选搜索服务的凭证或参数异常，请重新配置" }
            }
            else -> null
        }
        // Bind only route metadata, never credentials, chat content or tool arguments. Use the configuration
        // revision as well as the endpoint, so even reconfiguring the same service requires fresh consent.
        val fingerprint = if (reason != null) "" else {
            val boundEpoch = epoch()
            val identity = buildJsonArray {
                add(boundEpoch)
                add(chat.id); add(chat.characterId); add(JsonPrimitive(chat.sourceNamespace))
                add(JsonPrimitive(member)); add(JsonPrimitive(assistant))
                add(JsonPrimitive(model.presetId)); add(model.credentialId); add(model.model); add(protocol.name)
                add(model.baseUrl); add(JsonPrimitive(cache?.taskId)); add(JsonPrimitive(cache?.contentMode?.name))
                add(JsonPrimitive(source)); add(presetSearch); add(presetFetch)
                add(mode); add(JsonPrimitive(provider)); add(search); add(fetch)
                if (!hosted) {
                    add(requireNotNull(record).revision)
                    add(Jsonx.encode(connection(record.configuration, record.configuration.provider)))
                }
            }
            MessageDigest.getInstance("SHA-256").digest(identity.toString().toByteArray())
                .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        }
        return Route(WebSearchPreview(chat.id, member, assistant, protocol, model.model, mode, provider, reason == null, reason,
            source, presetSearch, presetFetch, search, fetch, canSearch, canFetch,
            canNative = native != null, canIndependent = presetSearch, viaGateway = hosted && native != null && !isDirect,
            modelHost = host, options = preference, fingerprint = fingerprint), session)
    }
}
