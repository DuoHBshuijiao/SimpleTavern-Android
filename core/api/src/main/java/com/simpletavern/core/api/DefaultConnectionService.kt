package com.simpletavern.core.api

import com.simpletavern.core.data.ContentRepository
import com.simpletavern.core.data.CredentialStore
import com.simpletavern.core.data.NativeJsonInput
import com.simpletavern.core.data.UsageStore
import com.simpletavern.core.llm.ProviderConfig
import com.simpletavern.core.llm.ProviderHttpOptions
import com.simpletavern.core.model.*
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** A UI snapshot. The existing key never travels to a text field, saved state or an error message. */
class DefaultConnection internal constructor(
    val model: String, val candidates: List<String>, val baseUrl: String, val protocol: String,
    val credentialId: String, val hasCredential: Boolean, val allowUnauthenticated: Boolean,
    val headers: Map<String, String>?, val maxTokenField: String, val readOnly: Boolean,
    internal val version: ByteArray, val promptCache: PromptCacheSource,
) {
    val configured get() = model.isNotBlank() && baseUrl.isNotBlank()
    val usable get() = configured && (hasCredential || allowUnauthenticated || headers == null)
}

/** null key keeps the current credential. Empty key explicitly disconnects it. */
class DefaultConnectionEdit(
    val model: String, val baseUrl: String, val protocol: String, val candidates: List<String> = emptyList(),
    val key: String? = null, val allowUnauthenticated: Boolean = false,
    val headers: Map<String, String>? = null, val maxTokenField: String = "",
    val promptCache: PromptCacheChoice? = null,
)

private val protocols = setOf("auto", "openai_compatible_chat", "openai_responses", "anthropic_messages", "gemini_generate_content")
private val inlineSecrets = setOf("apiKey", "api_key", "token", "accessKeyId", "secretAccessKey", "sessionToken",
    "awsAccessKeyId", "awsSecretAccessKey", "awsSessionToken")
private val connectionFields = inlineSecrets + setOf("baseUrl", "protocol", "credentialId", "sourceProviderId",
    "model", "defaultModel", "models", "modelCandidates", "selectedModel", "maxTokenField", "max_token_field",
    "headers", "customHeaders", "providerId", "providerParams", "protocolPaths", "protocolVariant", "generationPath",
    "authStyle", "apiVersion", "allowUnauthenticated", "supportedProtocols", "defaultProtocol", "googleVertex")
private const val OWN = "local-default:"

private fun JsonObject.string(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
private fun JsonObject.models(name: String) = (this[name] as? JsonArray).orEmpty().mapNotNull {
    if (it is JsonObject) it.string("modelId") else (it as? JsonPrimitive)?.contentOrNull
}.map { it.trim() }.filter { it.isNotBlank() }

private class Settings(val root: JsonObject) {
    val flat = root["llm"] !is JsonObject && listOf("baseUrl", "credentialId", "model", "defaultModel", "providerId").any { it in root }
    val config = root["llm"] as? JsonObject ?: if (flat) root else JsonObject(emptyMap())
    fun update(value: JsonObject) = if (flat) value else JsonObject(root + ("llm" to value))
}

internal class DefaultConnectionService(
    private val content: ContentRepository, private val credentials: CredentialStore, private val usage: UsageStore,
) {
    private suspend fun settings(): Settings {
        val root = when (val data = content.getSettingsJson()?.let(NativeJsonInput::parse)) {
            null, JsonNull -> JsonObject(emptyMap())
            is JsonObject -> data
            else -> throw StError.Validation("全局设置格式无效")
        }
        if (root["llm"] != null && root["llm"] != JsonNull && root["llm"] !is JsonObject)
            throw StError.Validation("默认连接格式无效")
        return Settings(root)
    }

    private suspend fun snapshot(settings: Settings): DefaultConnection {
        val c = settings.config
        val id = c.string("credentialId").ifBlank { c.string("sourceProviderId") }.ifBlank { "default" }
        val managed = id.startsWith(CredentialStore.OAUTH_PREFIX) || id.startsWith(CredentialStore.AWS_PREFIX)
        val secret = if (managed) null else credentials.getSecret(id)
        val protocol = c.string("protocol").ifBlank { "openai_compatible_chat" }
        val selected = c["selectedModel"] as? JsonObject
        val names = (listOf(c.string("model"), selected?.string("modelId").orEmpty(), c.string("defaultModel")) +
            c.models("models") + c.models("modelCandidates")).filter(String::isNotBlank).distinct()
        val raw = c["headers"]
        val headers = when {
            listOf(c["customHeaders"], selected?.get("headers"), selected?.get("customHeaders")).any { it != null && it != JsonNull } -> null
            raw == null || raw == JsonNull -> emptyMap()
            raw is JsonObject && raw.all { (name, value) ->
                value is JsonPrimitive && value.isString && !ProviderHttpOptions.sensitive(name)
            } -> raw.mapValues { it.value.jsonPrimitive.content }
            else -> null
        }
        val version = MessageDigest.getInstance("SHA-256").apply {
            update(if (settings.flat) 1.toByte() else 0.toByte())
            update(JsonObject(c.filterKeys { it in connectionFields }.toSortedMap()).toString().toByteArray())
            update(PromptCacheEditor.version(c).toString().toByteArray())
            update(0.toByte())
        }.digest(secret.orEmpty().toByteArray())
        return DefaultConnection(names.firstOrNull().orEmpty(), names.drop(1), c.string("baseUrl"), protocol,
            id, c.isNotEmpty() && !secret.isNullOrBlank(), c["allowUnauthenticated"] == JsonPrimitive(true), headers,
            c.string("max_token_field").ifBlank { c.string("maxTokenField") },
            managed || protocol !in protocols || inlineSecrets.any { c.string(it).isNotBlank() } ||
                selected?.get("providerOverwrite") is JsonObject, version, PromptCacheEditor.read(c))
    }

    suspend fun read() = withContext(Dispatchers.IO) { snapshot(settings()) }

    private suspend fun checked(expected: DefaultConnection): Settings {
        val s = settings()
        if (!snapshot(s).version.contentEquals(expected.version))
            throw StError.Conflict("默认连接已在别处更新。请重新读取后再编辑。")
        return s
    }

    private class Prepared(val config: JsonObject, val key: String, val id: String, val provider: ProviderConfig?)

    private suspend fun prepare(s: Settings, expected: DefaultConnection, edit: DefaultConnectionEdit, forTest: Boolean): Prepared {
        if (expected.readOnly) throw StError.Validation("此连接使用特殊凭据，请在对应预设中管理")
        val base = edit.baseUrl.trim().trimEnd('/')
        val model = edit.model.trim()
        if (base.isEmpty() || model.isEmpty()) throw StError.Validation("请填写地址和默认模型")
        val candidates = edit.candidates.map(String::trim).filter { it.isNotBlank() && it != model }.distinct()
        if ((candidates + model).any { it.length > 1024 || it.any(Char::isISOControl) } || candidates.size > 1000)
            throw StError.Validation("请检查模型名称和数量")
        if (edit.protocol !in protocols) throw StError.Validation("请选择连接协议")
        val moved = base != expected.baseUrl.trimEnd('/') || edit.protocol != expected.protocol
        if (moved && expected.headers == null) throw StError.Validation("此连接包含受保护的请求头，请先移除默认连接再更换地址或协议")
        val currentKey = credentials.getSecret(expected.credentialId).orEmpty()
        if (moved && edit.key == null && currentKey.isNotBlank())
            throw StError.Validation("更改地址或协议后，请重新填写密钥或明确移除密钥")
        if (edit.maxTokenField !in setOf("", "max_tokens", "max_completion_tokens"))
            throw StError.Validation("输出长度字段无效")
        val secret = edit.key?.trim() ?: currentKey
        if (secret.isNotBlank()) {
            ProviderHttpOptions.validateSecret(secret)
            if (edit.allowUnauthenticated) throw StError.Validation("不使用密钥时请先移除已有密钥")
        }
        val id = if (edit.key == null || forTest || secret.isEmpty() && currentKey.isEmpty() && expected.credentialId.startsWith(OWN))
            expected.credentialId else OWN + UUID.randomUUID()
        val c = s.config.toMutableMap()
        if (moved) {
            // A previous provider's alternate protocol paths and auth style must not follow a new address.
            c.keys.removeAll(setOf("providerId", "sourceProviderId", "authStyle", "providerParams", "protocolPaths",
                "protocolVariant", "generationPath", "apiVersion", "supportedProtocols", "defaultProtocol", "googleVertex"))
            if (c["selectedModel"] is JsonObject) throw StError.Validation("请先移除原连接，再配置其他服务")
        }
        c["credentialId"] = JsonPrimitive(id)
        c["protocol"] = JsonPrimitive(edit.protocol)
        c["baseUrl"] = JsonPrimitive(base)
        c["defaultModel"] = JsonPrimitive(model)
        c["model"] = JsonPrimitive(model)
        c["modelCandidates"] = JsonArray(candidates.map(::JsonPrimitive))
        if ((c["models"] as? JsonArray)?.all { it is JsonPrimitive } == true) c.remove("models")
        if (edit.allowUnauthenticated) c["allowUnauthenticated"] = JsonPrimitive(true) else c.remove("allowUnauthenticated")
        if (edit.headers != null) {
            if (expected.headers == null) throw StError.Validation("原请求头包含专用凭据，无法覆盖")
            if (edit.headers.isEmpty()) c.remove("headers") else c["headers"] = JsonObject(edit.headers.mapValues { JsonPrimitive(it.value) })
        }
        c.remove("max_token_field")
        if (edit.maxTokenField.isBlank()) c.remove("maxTokenField") else c["maxTokenField"] = JsonPrimitive(edit.maxTokenField)
        if (moved && expected.promptCache.readOnly)
            throw StError.Validation("此连接含专用缓存设置，请移除默认连接后再更换地址。")
        val cacheEdit = edit.promptCache ?: expected.promptCache.value.takeIf { moved && it.mode.isNotEmpty() }
        val config = if (cacheEdit != null) PromptCacheEditor.update(JsonObject(c), cacheEdit, model) else JsonObject(c)
        // Check the unescaped public fields against both keys, even when retiring the old slot.
        val fields = edit.headers ?: expected.headers
        val publicFields = listOf(base, model) + candidates + fields.orEmpty().keys + fields.orEmpty().values
        if (listOf(currentKey, secret).any { key -> key.isNotBlank() && publicFields.any { key in it } })
            throw StError.Validation("地址、模型或请求头中不能包含密钥")
        val selected = ProviderConnectionSettings.select(config, model)
        if (selected.authStyle in setOf("oauth_pkce", "oauth_device", "google_service_account", "aws_sigv4"))
            throw StError.Validation("此服务需要专用登录，请新建模型预设")
        val headers = ProviderResolver.preprocessingHeaders(config)
        val provider = if (secret.isNotBlank() || edit.allowUnauthenticated || headers.hasAuthenticationReference || forTest)
            ProviderResolver.explicit(config, id, secret, model, 32, credentials.getSecrets(headers.credentialIds))
        else {
            if (edit.key != "" && !expected.configured) throw StError.Validation("请填写密钥，或选择无需密钥的服务")
            null
        }
        return Prepared(config, secret, id, provider)
    }

    suspend fun test(expected: DefaultConnection, edit: DefaultConnectionEdit): ConnectionTestResult = withContext(Dispatchers.IO) {
        val s = checked(expected)
        val draft = prepare(s, expected, edit, true)
        val config = draft.config
        val provider = checkNotNull(draft.provider)
        val stream = if (s.flat) globalStreamLayer(s.root)
            else JsonObject(globalStreamLayer(s.root) + GenerationParameters.normalize(config))
        ConnectionTestService({ provider.copy(streaming = GenerationParameters.streaming(stream)) }, ledger = usage)
            .test("default", usageScope = "global")
    }

    suspend fun save(expected: DefaultConnection, edit: DefaultConnectionEdit?): DefaultConnection =
        withContext(Dispatchers.IO + NonCancellable) {
            val s = checked(expected)
            val draft = edit?.let { prepare(s, expected, it, false) }
            val staged = draft?.takeIf { it.id != expected.credentialId && it.key.isNotBlank() }
            val result = try {
                if (staged != null) credentials.putSecret(staged.id, staged.key)
                content.transaction {
                    val current = checked(expected)
                    val next = if (draft == null) PromptCacheEditor.clear(JsonObject(current.config - connectionFields))
                    else {
                        val merged = JsonObject((current.config - connectionFields) + draft.config.filterKeys { it in connectionFields })
                        // Preserve concurrent edits to all other generationConfig fields.
                        if (edit?.promptCache == null) merged
                        else JsonObject(PromptCacheEditor.clear(merged) + draft.config.filterKeys { it == "promptCache" })
                    }
                    val updated = current.update(next)
                    content.saveSettingsJson(updated.toString(), Instant.now().toString())
                    snapshot(Settings(updated))
                }
            } catch (error: Throwable) {
                if (staged != null) credentials.remove(staged.id)
                throw error
            }
            // Only slots minted for this local connection are owned here. Legacy slots may be
            // shared with an imported preset. A detached legacy key must not be erased.
            if (expected.credentialId.startsWith(OWN) && expected.credentialId != result.credentialId) {
                val shared = content.listPresets().any { it.configJson.contains(expected.credentialId) || it.id == expected.credentialId }
                if (!shared) credentials.remove(expected.credentialId)
            }
            result
        }
}
