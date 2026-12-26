package com.simpletavern.core.api

import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import com.simpletavern.core.data.CredentialStore
import com.simpletavern.core.data.NativeJsonInput
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.model.*
import com.simpletavern.core.tools.WebSearchAccountSession
import com.simpletavern.core.tools.WebSearchService
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** The editor never receives credential IDs, key fragments or arbitrary imported parameters. */
data class SearchProviderOptions(val limit: String = "", val depth: String = "", val origin: String = "")

class SearchSettingsSnapshot internal constructor(
    val provider: String,
    val options: Map<String, SearchProviderOptions>,
    val configured: Map<String, Boolean>,
    internal val source: WebSearchConfigurationSnapshot,
    internal val fingerprints: Map<String, ByteArray>,
    val cleanupPending: Boolean = false,
) {
    val geminiSearch: String get() = source.value.configuration.geminiSearch
    override fun toString() = "SearchSettingsSnapshot($provider)"
}

/** Absent key = unchanged, empty key = explicitly unlink. Values only live in the current editor. */
class SearchSettingsEdit(val provider: String, val options: Map<String, SearchProviderOptions>,
    val keys: Map<String, String> = emptyMap(), val geminiSearch: String? = null) {
    override fun toString() = "SearchSettingsEdit(keys=<redacted>)"
}

internal class WebSearchSettings(
    private val db: AppDatabase, private val resolver: WebSearchResolver,
    private val store: CredentialStore, private val service: WebSearchService,
) {
    private val providers = listOf("tavily", "bocha", "brave")
    private val depths = setOf("basic", "advanced", "fast", "ultra-fast")
    private val origins = setOf("https://api.bocha.cn", "https://api.bochaai.com")
    private fun WebSearchConfiguration.entry(id: String) = when (id) {
        "tavily" -> tavily
        "bocha" -> bocha
        "brave" -> brave
        else -> throw StError.Validation("请选择搜索服务。")
    }

    private fun limitName(id: String) = if (id == "tavily") "max_results" else "count"
    private fun options(id: String, value: WebSearchConnection?): SearchProviderOptions {
        val params = value?.let { NativeJsonInput.parse(it.parametersJson).jsonObject }
        val count = params?.get(limitName(id))?.jsonPrimitive?.contentOrNull.orEmpty()
        val depth = params?.get("search_depth")?.jsonPrimitive?.contentOrNull
        return SearchProviderOptions(count, when (depth) { null -> ""; in depths -> depth; else -> "original" },
            if (id == "bocha") value?.baseUrl?.trimEnd('/') ?: origins.first() else "")
    }

    private fun fingerprint(key: String?) = MessageDigest.getInstance("SHA-256").digest(key.orEmpty().toByteArray())
    private suspend fun snapshot(assistant: String?): SearchSettingsSnapshot {
        val ref = resolver.get(assistant)
        val config = ref.value.configuration
        val prints = providers.associateWith { provider ->
            fingerprint(config.entry(provider)?.let { store.getSecret(it.credentialId) })
        }
        return SearchSettingsSnapshot(config.provider, providers.associateWith { options(it, config.entry(it)) },
            ref.configured, ref, prints)
    }

    suspend fun load(assistant: String?) = withContext(Dispatchers.IO) { db.withTransaction { snapshot(assistant) } }

    private suspend fun verify(assistant: String?, expected: SearchSettingsSnapshot): WebSearchConfiguration {
        val fresh = snapshot(assistant)
        if (fresh.source != expected.source || providers.any {
                !fresh.fingerprints.getValue(it).contentEquals(expected.fingerprints.getValue(it))
            }) throw StError.Conflict("搜索设置或密钥已更改，请重新读取。")
        return fresh.source.value.configuration
    }

    /** Prepare just the selected account inside the gate. No network runs while the gate is held. */
    suspend fun account(assistant: String?, expected: SearchSettingsSnapshot): WebSearchAccountSession =
        withContext(Dispatchers.IO) { db.withTransaction {
            val config = verify(assistant, expected)
            val connection = config.entry(config.provider) ?: throw StError.Validation("请先保存搜索密钥。")
            val key = store.getSecret(connection.credentialId) ?: throw StError.Validation("请先保存搜索密钥。")
            if (!fingerprint(key).contentEquals(expected.fingerprints.getValue(config.provider)))
                throw StError.Conflict("搜索密钥已更改，请重新读取。")
            service.prepareAccount(config.provider, connection, key)
        } }

    suspend fun verifyAccount(assistant: String?, expected: SearchSettingsSnapshot) = withContext(Dispatchers.IO) {
        db.withTransaction { verify(assistant, expected); Unit }
    }

    private fun updated(id: String, old: WebSearchConnection?, input: SearchProviderOptions, configured: Boolean,
        newKey: String?, retired: MutableMap<String, String>, staged: MutableMap<String, String>): WebSearchConnection? {
        val before = options(id, old)
        if (input == before && newKey == null) return old
        if (newKey != null && newKey.isNotEmpty() && (newKey.length > 4096 || newKey.any { it.code !in 33..126 }))
            throw StError.Validation("请检查搜索密钥，不能包含空格、换行或非英文字符。")
        val params = old?.let { NativeJsonInput.parse(it.parametersJson).jsonObject }?.toMutableMap() ?: mutableMapOf()
        if (input.limit != before.limit) {
            val range = when (id) { "tavily" -> 0..20; "bocha" -> 1..50; else -> 1..20 }
            val number = input.limit.trim()
            if (number.isEmpty()) params.remove(limitName(id))
            else {
                val count = number.toIntOrNull()?.takeIf { it in range && number.all(Char::isDigit) }
                    ?: throw StError.Validation("结果上限请填写 ${range.first} 到 ${range.last} 之间的整数。")
                params[limitName(id)] = JsonPrimitive(count)
            }
        }
        if (input.depth != before.depth) {
            if (id != "tavily" || input.depth.isNotEmpty() && input.depth !in depths)
                throw StError.Validation("请选择有效的搜索深度。")
            if (input.depth.isEmpty()) params.remove("search_depth") else params["search_depth"] = JsonPrimitive(input.depth)
        }
        val origin = if (input.origin == before.origin) old?.baseUrl else {
            if (id != "bocha" || input.origin !in origins) throw StError.Validation("仅支持博查官方地址。")
            if (configured && newKey == null) throw StError.Validation("更换博查地址后，请重新填写密钥或明确移除密钥。")
            input.origin
        }
        // Even an empty imported slot may later be populated by its original owner.
        val slot = if (old != null && newKey == null && input.origin == before.origin) old.credentialId else {
            val fresh = "local-search:$id:${UUID.randomUUID()}"
            if (!newKey.isNullOrEmpty()) staged[fresh] = newKey
            if (old != null && old.credentialId.startsWith("local-search:$id:")) retired[old.credentialId] = id
            fresh
        }
        return WebSearchConnection(slot, origin, JsonObject(params).toString())
    }

    suspend fun save(assistant: String?, expected: SearchSettingsSnapshot, edit: SearchSettingsEdit): SearchSettingsSnapshot =
        withContext(Dispatchers.IO + NonCancellable) {
            if (edit.provider !in providers || edit.options.keys.any { it !in providers } || edit.keys.keys.any { it !in providers })
                throw StError.Validation("请选择搜索服务。")
            if (edit.geminiSearch !in setOf(null, "native", "independent"))
                throw StError.Validation("请选择 Gemini 的首选搜索来源。")
            val staged = mutableMapOf<String, String>()
            val written = mutableListOf<String>()
            val retired = mutableMapOf<String, String>()
            val result = try {
                db.withTransaction {
                    val previous = verify(assistant, expected)
                    fun change(id: String) = updated(id, previous.entry(id), edit.options[id] ?: expected.options.getValue(id),
                        expected.configured[id] == true,
                        edit.keys[id], retired, staged)
                    val next = previous.copy(provider = edit.provider, geminiSearch = edit.geminiSearch ?: previous.geminiSearch,
                        tavily = change("tavily"), bocha = change("bocha"), brave = change("brave"))
                    // Stage only fresh slots. A failed validation or compare-and-set leaves old credentials intact.
                    for ((id, key) in staged) {
                        if (store.getSecret(id) != null) throw StError.Conflict("密钥位置已变化。")
                        written += id
                        store.putSecret(id, key)
                    }
                    resolver.save(next, expected.source.version, assistant)
                    snapshot(assistant)
                }
            } catch (error: Throwable) {
                written.forEach { runCatching { store.remove(it) } }
                throw error
            }
            // A source-derived reference is never ours. A dedicated slot can also be shared deliberately.
            var pending = false
            if (expected.source.version.basis == null) for ((id, provider) in retired) {
                if (!id.matches(Regex("local-search:(tavily|brave|bocha):[0-9a-f-]{36}"))) continue
                try { db.withTransaction {
                    if (!referenced(id) && fingerprint(store.getSecret(id)).contentEquals(expected.fingerprints.getValue(provider)))
                        store.remove(id)
                } }
                catch (_: Exception) { pending = true }
            }
            if (pending) SearchSettingsSnapshot(result.provider, result.options, result.configured, result.source, result.fingerprints, true)
            else result
        }

    private fun referenced(id: String): Boolean {
        val sql = """SELECT EXISTS(
            SELECT 1 FROM app_settings WHERE instr(settingsJson, ?)
            UNION ALL SELECT 1 FROM assistants WHERE instr(settingsJson, ?)
            UNION ALL SELECT 1 FROM model_presets WHERE id = ? OR instr(configJson, ?)
            UNION ALL SELECT 1 FROM chats WHERE instr(overridesJson, ?)
            UNION ALL SELECT 1 FROM source_blobs WHERE instr(contentJson, ?)
        )"""
        return db.query(SimpleSQLiteQuery(sql, Array(6) { id })).use { !it.moveToFirst() || it.getInt(0) != 0 }
    }
}
