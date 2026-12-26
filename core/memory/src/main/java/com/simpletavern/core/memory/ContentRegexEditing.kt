package com.simpletavern.core.memory

import com.simpletavern.core.data.ChatRepository
import com.simpletavern.core.data.ContentRepository
import com.simpletavern.core.data.Jsonx
import com.simpletavern.core.model.*
import java.security.MessageDigest
import java.time.Instant
import kotlinx.serialization.json.*

internal fun regexSignature(raw: String): String =
    MessageDigest.getInstance("SHA-256").digest(raw.toByteArray()).joinToString("") {
        (it.toInt() and 0xff).toString(16).padStart(2, '0')
    }

internal fun decodeRegexRules(raw: String?): List<ContentRegexRule> {
    // Use streaming deserialization for imported booleans such as "TRUE".
    if (raw == null || raw == "null") return emptyList()
    val rules = Jsonx.decodeOrNull<List<ContentRegexRule>>(raw)
        ?: throw StError.Validation("无法读取已有正则规则，原内容未修改")
    if (rules.any { it.id.isBlank() } || rules.distinctBy { it.id }.size != rules.size)
        throw StError.Validation("正则规则标识为空或重复")
    return rules
}

/** Retain unrecognised per-rule fields, even for an edited rule copied from a source card. */
private fun encodeRules(original: String?, rules: List<ContentRegexRule>): String {
    val before = decodeRegexRules(original)
    val raw = original?.takeUnless { it == "null" }?.let { Jsonx.json.parseToJsonElement(it).jsonArray }
    val previous = before.withIndex().associateBy { it.value.id }
    return buildJsonArray {
        for (rule in rules) {
            val old = previous[rule.id]
            if (old == null || raw == null) {
                add(Jsonx.json.encodeToJsonElement(rule))
                continue
            }
            val row = raw[old.index].jsonObject.toMutableMap()
            val from = Jsonx.json.encodeToJsonElement(old.value).jsonObject
            val to = Jsonx.json.encodeToJsonElement(rule).jsonObject
            for (key in from.keys + to.keys) if (from[key] != to[key]) {
                to[key]?.let { row[key] = it } ?: row.remove(key)
            }
            add(JsonObject(row))
        }
    }.toString()
}

/** The read model is shared by editing and generation. The latter can skip unused fallback data. */
internal class ContentRegexEditing(private val chats: ChatRepository, private val content: ContentRepository) {
    private data class Source(
        val scope: ContentRegexScope,
        val session: ChatSession? = null,
        val card: CharacterCard? = null,
        val settings: JsonObject? = null,
        val global: String? = null,
        val local: String? = null,
        val inherited: String? = null,
        val inheritedFrom: String = "none",
    ) {
        private val overrides get() = session?.overrides

        // Compare editable inputs and their identities, not unrelated changes such as a chat renaming.
        private fun revision() = regexSignature(buildJsonArray {
            add(scope.name)
            add(session?.id)
            add(session?.createdAt)
            add(session?.sourceNamespace)
            add(session?.sourceId)
            add(session?.characterId)
            add(overrides?.assistant?.assistantId)
            add(card?.id)
            add(card?.createdAt)
            add(card?.sourceNamespace)
            add(card?.sourceId)
            add(global)
            add(local)
            add(inherited)
            add(inheritedFrom)
            add(overrides?.contentRegexScanDepthDefault)
            add(Jsonx.json.encodeToJsonElement(overrides?.contentRegexEnabledByRuleId?.toSortedMap()?.toMap()))
            add(Jsonx.json.encodeToJsonElement(overrides?.contentRegexOrderByRuleId?.toSortedMap()?.toMap()))
        }.toString())

        fun snapshot(forEditor: Boolean = true) = ContentRegexSnapshot(
            scope, session?.id ?: card?.id, session?.sourceNamespace ?: card?.sourceNamespace,
            edit = ContentRegexEdit(
                rules = decodeRegexRules(local),
                inherit = session != null && local == null,
                enabledByRuleId = overrides?.contentRegexEnabledByRuleId.orEmpty(),
                orderByRuleId = overrides?.contentRegexOrderByRuleId.orEmpty(),
                depth = overrides?.contentRegexScanDepthDefault ?: 50,
            ),
            globalRules = decodeRegexRules(global),
            inheritedRules = decodeRegexRules(inherited),
            inheritedFrom = inheritedFrom,
            revision = if (forEditor) revision() else "",
        )
    }

    private fun settings(raw: String?): JsonObject {
        if (raw == null) return JsonObject(emptyMap())
        // Parser diagnostics can include unrelated settings from the same line.
        return Jsonx.decodeOrNull<JsonObject>(raw) ?: throw StError.Validation("无法读取正则所在的设置，原内容未修改")
    }

    private suspend fun read(scope: ContentRegexScope, id: String?): Source = when (scope) {
        ContentRegexScope.GLOBAL -> {
            if (id != null) throw StError.Validation("全局正则不接受会话或角色标识")
            val current = settings(content.getSettingsJson())
            Source(scope, settings = current, local = current["contentRegexRuleLibrary"]?.toString())
        }
        ContentRegexScope.CHARACTER -> {
            val current = id?.let { content.getCharacter(it) } ?: throw StError.NotFound("角色不存在")
            Source(scope, card = current, local = current.contentRegexRulesJson)
        }
        ContentRegexScope.SESSION -> readSession(
            id?.let { chats.getSession(it) } ?: throw StError.NotFound("会话不存在"), includeFallback = true,
        )
    }

    private suspend fun readSession(
        session: ChatSession, carrier: CharacterCard? = null, includeFallback: Boolean = false,
    ): Source {
        val local = session.overrides.contentRegexRulesJson
        val binding = session.overrides.assistant
        val namespace = session.sourceNamespace
        if (binding != null) {
            val config = content.getAssistant(binding.assistantId) ?: throw StError.NotFound("助手不存在")
            if (config.sourceNamespace != namespace) throw StError.Conflict("助手和会话来源不同")
            return Source(ContentRegexScope.SESSION, session, local = local, inheritedFrom = "assistant",
                inherited = if (includeFallback || local == null)
                    settings(config.settingsJson)["contentRegexRules"]?.toString() else null)
        }
        // A database-only Rikka import may hold many assistants but no settings.json. None of
        // those assistant records is an implicit global rule library.
        val source = if (namespace == null) content.getSettingsJson() else
            content.getSourceSettingsJson(namespace, requireMapping = namespace.substringBefore(':') == "rikka_hub")
        val global = settings(source)["contentRegexRuleLibrary"]?.toString()
        val candidate = if (includeFallback || local == null) carrier ?: content.getCharacter(session.characterId) else null
        // Imported sessions can point to a local character. Keep the imported library and
        // session overrides, without treating the native card as part of that archive.
        if (candidate != null && (candidate.id != session.characterId ||
                candidate.sourceNamespace != null && candidate.sourceNamespace != namespace))
            throw StError.Conflict("角色和会话来源不同")
        val owner = candidate?.takeIf { it.sourceNamespace == namespace }
        return Source(ContentRegexScope.SESSION, session, card = owner, global = global, local = local,
            inherited = owner?.contentRegexRulesJson,
            inheritedFrom = when {
                owner == null -> "none"
                session.isGroup -> "group"
                else -> "character"
            })
    }

    suspend fun effective(session: ChatSession, carrier: CharacterCard?): ContentRegexService.Rules {
        val snapshot = readSession(session, carrier).snapshot(forEditor = false)
        val rules = snapshot.effectiveRules
        validateBounds(rules, snapshot.edit.depth)
        return ContentRegexService.Rules(rules, snapshot.edit.depth, snapshot.globalRules.map { it.id }.toSet())
    }

    suspend fun load(scope: ContentRegexScope, id: String?): ContentRegexSnapshot =
        chats.transaction { read(scope, id).snapshot() }

    private fun validateBounds(rules: List<ContentRegexRule>, depth: Int) {
        if (rules.size > 100) throw StError.Validation("生效的正则规则最多为 100 条")
        if (depth !in 1..500 || rules.any { it.scanDepthOverride?.let { n -> n !in 1..500 } == true })
            throw StError.Validation("扫描深度须为 1 至 500")
    }

    private suspend fun validateEdit(snapshot: ContentRegexSnapshot, edit: ContentRegexEdit, authored: Boolean) {
        if (snapshot.scope != ContentRegexScope.SESSION && edit != ContentRegexEdit(rules = edit.rules))
            throw StError.Validation("仅会话支持继承或覆盖规则")
        if (edit.inherit && edit.rules.isNotEmpty()) throw StError.Validation("继承时不能同时保存会话规则")
        if (edit.rules.distinctBy { it.id }.size != edit.rules.size || edit.rules.any { it.id.isBlank() })
            throw StError.Validation("正则规则标识为空或重复")
        val effective = snapshot.resolve(edit)
        validateBounds(edit.rules, edit.depth)
        validateBounds(effective, edit.depth)
        val ids = effective.mapTo(mutableSetOf()) { it.id }
        // Existing dormant overrides from imports can be retained or removed, never silently invented.
        if (edit.enabledByRuleId.any { (id, value) -> id !in ids && snapshot.edit.enabledByRuleId[id] != value } ||
            edit.orderByRuleId.any { (id, value) -> id !in ids && snapshot.edit.orderByRuleId[id] != value })
            throw StError.Validation("无法覆盖不存在的规则")
        val previous = (if (snapshot.edit.inherit) snapshot.inheritedRules else snapshot.edit.rules).associateBy { it.id }
        val active = snapshot.effectiveRules.associateBy { it.id }
        // Imported rules may use syntax that is only supported on their source platform. Changing
        // another rule, or disabling one, must still be possible.
        val changed = edit.rules.filter { previous[it.id]?.copy(order = it.order) != it }
        if (authored) {
            val written = changed.filter { it.enabled && previous[it.id]?.copy(enabled = true, order = it.order) != it }
            if (written.isNotEmpty()) ContentRegexEngine.validateDraft(written).firstOrNull()?.let {
                throw StError.Validation(it.message)
            }
        }
        changed.forEach(ContentRegexEngine::validate)
        for (rule in effective) if (rule.enabled && active[rule.id]?.copy(order = rule.order) != rule)
            ContentRegexEngine.validate(rule)
    }

    suspend fun save(expected: ContentRegexSnapshot, edit: ContentRegexEdit, authored: Boolean = true): ContentRegexSnapshot = chats.transaction {
        val source = read(expected.scope, expected.id)
        val current = source.snapshot()
        if (current.revision != expected.revision) throw StError.Conflict("正则规则已变更，请重新载入后再保存")
        if (edit == current.edit) return@transaction current
        validateEdit(current, edit, authored)
        val now = Instant.now().toString()
        val local = when {
            edit.inherit -> null
            !current.edit.inherit && edit.rules == current.edit.rules -> source.local
            else -> encodeRules(source.local ?: source.inherited, edit.rules)
        }
        when (current.scope) {
            ContentRegexScope.GLOBAL -> {
                val fields = requireNotNull(source.settings).toMutableMap()
                fields["contentRegexRuleLibrary"] = Jsonx.json.parseToJsonElement(requireNotNull(local))
                content.saveSettingsJson(JsonObject(fields).toString(), now)
            }
            ContentRegexScope.CHARACTER -> content.saveCharacter(requireNotNull(source.card).copy(
                contentRegexRulesJson = local, updatedAt = now))
            ContentRegexScope.SESSION -> {
                val session = requireNotNull(source.session)
                chats.saveContentRegexOverrides(session.id, session.overrides.copy(
                    contentRegexRulesJson = local, contentRegexScanDepthDefault = edit.depth,
                    contentRegexEnabledByRuleId = edit.enabledByRuleId,
                    contentRegexOrderByRuleId = edit.orderByRuleId,
                ), now)
            }
        }
        read(current.scope, current.id).snapshot()
    }
}
