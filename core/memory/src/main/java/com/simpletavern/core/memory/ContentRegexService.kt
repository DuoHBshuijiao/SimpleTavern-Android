package com.simpletavern.core.memory

import com.simpletavern.core.data.*
import com.simpletavern.core.model.*
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*

/** Raw candidate bodies are never rewritten. All validity checks compare actual data, without hashes. */
internal class ContentRegexService(private val store: MemoryStore, private val chats: ChatRepository,
                                   private val content: ContentRepository) {
    data class Rules(val rules: List<ContentRegexRule>, val depth: Int, val globalRuleIds: Set<String> = emptySet()) {
        val json: String by lazy {
            buildJsonObject {
                put("rules", Jsonx.json.encodeToJsonElement(rules))
                put("depth", depth)
            }.toString()
        }
    }
    val editor = ContentRegexEditing(chats, content)
    suspend fun effective(session: ChatSession, carrier: CharacterCard? = null) = editor.effective(session, carrier)
    suspend fun listRules(chatId: String): List<ContentRegexRule> = effective(session(chatId)).rules
    suspend fun sessionRules(chatId: String) = decodeRegexRules(session(chatId).overrides.contentRegexRulesJson)
    suspend fun characterRules(characterId: String) = decodeRegexRules(
        (content.getCharacter(characterId) ?: throw StError.NotFound(characterId)).contentRegexRulesJson)

    suspend fun saveSessionRules(chatId: String, rules: List<ContentRegexRule>, expectedRules: List<ContentRegexRule>) =
        saveRules(ContentRegexScope.SESSION, chatId, rules, expectedRules)
    suspend fun saveCharacterRules(characterId: String, rules: List<ContentRegexRule>, expectedRules: List<ContentRegexRule>) =
        saveRules(ContentRegexScope.CHARACTER, characterId, rules, expectedRules)
    private suspend fun saveRules(scope: ContentRegexScope, id: String, rules: List<ContentRegexRule>,
                                  expectedRules: List<ContentRegexRule>) = chats.transaction {
        val current = editor.load(scope, id)
        if (current.edit.rules != expectedRules) throw StError.Conflict("正则规则已变更")
        editor.save(current, current.edit.copy(rules = rules, inherit = false), authored = false).edit.rules
    }
    suspend fun upsert(chatId: String, rule: ContentRegexRule, expectedRules: List<ContentRegexRule>): List<ContentRegexRule> {
        val next = if (rule.id.isBlank()) rule.copy(id = UUID.randomUUID().toString()) else rule
        return saveSessionRules(chatId, expectedRules.filterNot { it.id == next.id } + next, expectedRules)
    }
    suspend fun delete(chatId: String, ruleId: String, expectedRules: List<ContentRegexRule>): List<ContentRegexRule> {
        if (expectedRules.none { it.id == ruleId }) throw StError.NotFound(ruleId)
        return saveSessionRules(chatId, expectedRules.filterNot { it.id == ruleId }, expectedRules)
    }

    private fun eligible(row: SelectedMessage): Boolean {
        val candidate = row.candidate
        if (candidate.role != ChatRole.user && candidate.role != ChatRole.assistant || candidate.content.isBlank()) return false
        return when (Jsonx.decodeOrNull<GenerationMetadata>(candidate.generationMetadataJson)?.status?.lowercase()) {
            "queued", "running", "awaiting_tools", "stopping", "stopped", "failed", "interrupted" -> false
            else -> true
        }
    }

    // A history checkpoint can quote state changes already accounted for in the MVU snapshot.
    // Keep ordinary display and prompt projections, but never enqueue the summary as a fresh event.
    private fun MessageCandidate.isCheckpoint(): Boolean = role == ChatRole.user &&
        extraJson?.contains("historyCheckpoint") == true &&
        (Jsonx.decodeOrNull<JsonObject>(extraJson)?.get("historyCheckpoint") as? JsonPrimitive)?.booleanOrNull == true

    suspend fun preview(chatId: String, text: String, role: ChatRole = ChatRole.assistant) =
        ContentRegexEngine.apply(text, effective(session(chatId)).rules, role)

    suspend fun projector(chatId: String): ContentRegexProjector =
        chats.transaction { RegexProjector(effective(session(chatId))) }

    suspend fun apply(candidate: MessageCandidate, rules: List<ContentRegexRule>) = ContentRegexEngine.apply(
        candidate.content, rules, candidate.role, rules.any { it.engine == "kotlin" } && sourceProcessed(candidate))

    suspend fun previewMessage(chatId: String, messageId: String): MessageContentProjection {
        val (projection, candidate, position) = chats.transaction {
            val projection = RegexProjector(effective(session(chatId)))
            val candidate = chats.getCandidate(chatId, messageId) ?: throw StError.NotFound("message candidate")
            val order = chats.contextAnchorOrder(chatId, messageId) ?: throw StError.NotFound("message order")
            var distance = 1
            if (projection.eligible(candidate)) {
                var cursor = order
                while (distance <= projection.finiteDepth) {
                    val page = chats.selectedMessagePage(chatId, cursor, Long.MAX_VALUE, 0, 32)
                    distance += page.count { projection.eligible(it.candidate) }
                    if (page.size < 32) break
                    cursor = page.last().orderIndex
                }
            }
            Triple(projection, candidate, (order == 0L) to distance)
        }
        return projection.project(candidate, opening = position.first, distance = position.second)
    }

    /** A tool batch must not consume the scan depth of actual prose. Page backwards and retain
     * at most 500 eligible rows, even when an extraction rule applies to the whole history. */
    private suspend fun scanWindow(chatId: String, throughOrder: Long, rules: Rules): List<SelectedMessage> {
        val enabled = rules.rules.filter { it.enabled }
        if (enabled.isEmpty()) return emptyList()
        val depth = maxOf(rules.depth, enabled.maxOf {
            if (it.scanAllHistory && it.action.startsWith("extract")) 500 else it.scanDepthOverride ?: rules.depth
        })
        val result = ArrayList<SelectedMessage>(depth)
        var cursor = throughOrder
        while (result.size < depth) {
            currentCoroutineContext().ensureActive()
            val limit = (depth - result.size).coerceIn(16, 64)
            val page = chats.selectedWindow(chatId, cursor, limit)
            for (row in page.asReversed()) {
                if (eligible(row) && !row.candidate.isCheckpoint()) result.add(row)
                if (result.size == depth) break
            }
            if (page.size < limit || page.first().orderIndex <= 0L) break
            cursor = page.first().orderIndex - 1
        }
        return result.asReversed()
    }

    suspend fun scan(chatId: String, throughMessageId: String? = null): List<ContentRegexRecord> =
        scanWindowRecords(chatId, throughMessageId).records

    /** Run expressions outside the write transaction. Publish the complete checked window or none
     * of it, including the distinction between cached results and records created by this request. */
    suspend fun scanWindowRecords(chatId: String, throughMessageId: String? = null,
                                  check: suspend () -> Unit = {}): ContentRegexScan {
        val snapshot = chats.transaction {
            check()
            val session = session(chatId)
            val rules = effective(session)
            val throughOrder = throughMessageId?.let { chats.selectedMessageOrder(chatId, it) } ?: Long.MAX_VALUE
            val rows = scanWindow(chatId, throughOrder, rules)
            Triple(rules, rows, throughOrder)
        }
        val (rules, rows, throughOrder) = snapshot
        val results = mutableListOf<ContentRegexRecord>()
        val before = mutableMapOf<String, ContentRegexRecord?>()
        val written = mutableSetOf<String>()
        for ((index, row) in rows.withIndex()) {
            currentCoroutineContext().ensureActive()
            val applicable = rules.rules.map { rule -> rule.copy(enabled = rule.enabled &&
                (rule.scanAllHistory || rows.size - index <= (rule.scanDepthOverride ?: rules.depth)) &&
                !(rule.skipOpeningMessage && row.orderIndex == 0L && row.candidate.role == ChatRole.assistant)) }
            val old = store.getRegexRecord(row.candidate.id)?.let {
                if (it.rulesJson == rules.json) it.copy(rulesJson = rules.json) else it
            }
            before[row.candidate.id] = old
            if (old != null && old.chatId == chatId && valid(old, rules)) {
                results += old; continue
            }
            val output = apply(row.candidate, applicable)
            written += row.candidate.id
            results += ContentRegexRecord(row.candidate.id, chatId, row.nodeId, row.orderIndex,
                (old?.revision ?: 0) + 1, row.candidate.content, rules.json, output,
                if (output.extractedItems.isNotEmpty()) "pending" else "empty", updatedAt = now())
        }
        return chats.transaction {
            check()
            if (effective(session(chatId)) != rules ||
                throughMessageId != null && chats.selectedMessageOrder(chatId, throughMessageId) != throughOrder ||
                scanWindow(chatId, throughOrder, rules) != rows)
                throw StError.Conflict("扫描期间会话消息或规则已变更，未写入")
            for (record in results) {
                currentCoroutineContext().ensureActive()
                if (store.getRegexRecord(record.messageId) != before[record.messageId])
                    throw StError.Conflict("扫描期间提取记录已变更，未写入")
                if (record.messageId in written) store.saveRegex(record)
            }
            // Invalid old queue entries are retained for diagnostics, but cannot be consumed.
            pending(chatId, throughOrder)
            ContentRegexScan(results, written)
        }
    }

    suspend fun valid(record: ContentRegexRecord, suppliedRules: Rules? = null): Boolean {
        if (record.queueStatus == "stale") return false
        val rules = suppliedRules ?: effective(session(record.chatId))
        val candidate = chats.getCandidate(record.chatId, record.messageId) ?: return false
        if (candidate.isCheckpoint() || candidate.content != record.sourceText || record.rulesJson != rules.json ||
            !eligible(SelectedMessage(record.nodeId, record.orderIndex, candidate))) return false
        if (record.output.messageRole != null && record.output.messageRole != candidate.role ||
            record.output.sourceProcessed != (rules.rules.any { it.engine == "kotlin" } && sourceProcessed(candidate))) return false
        return try { chats.selectedMessageOrder(record.chatId, record.messageId) == record.orderIndex }
        catch (_: StError) { false }
    }
    suspend fun pending(chatId: String, throughOrder: Long = Long.MAX_VALUE, limit: Int = 100): List<ContentRegexRecord> = chats.transaction {
        require(limit in 1..500)
        val rules = effective(session(chatId))
        val result = mutableListOf<ContentRegexRecord>()
        // Page by repeatedly retiring invalid head entries. Never silently skip valid work beyond the batch.
        while (result.isEmpty()) {
            val records = store.pendingRegex(chatId, throughOrder, limit)
            for (record in records) {
                if (valid(record, rules)) result += record
                else store.saveRegex(record.copy(queueStatus = "stale", revision = record.revision + 1, updatedAt = now()))
            }
            if (records.size < limit) break
        }
        result
    }
    suspend fun consume(records: List<ContentRegexRecord>, taskId: String) {
        for (record in records) {
            if (store.getRegexRecord(record.messageId) != record || record.queueStatus != "pending" || !valid(record)) {
                throw StError.Conflict("regex queue input changed; state draft not applied")
            }
            store.saveRegex(record.copy(queueStatus = "consumed", consumedByTaskId = taskId,
                revision = record.revision + 1, updatedAt = now()))
        }
    }
    suspend fun getRecord(chatId: String, messageId: String): ContentRegexRecord? = chats.transaction {
        session(chatId)
        store.getRegexRecord(messageId)?.takeIf { it.chatId == chatId && valid(it) }
    }
    suspend fun records(chatId: String, limit: Int): List<ContentRegexRecord> = chats.transaction {
        session(chatId)
        store.listRegex(chatId, limit)
    }
    suspend fun project(session: ChatSession, candidates: List<MessageCandidate>): List<MessageCandidate> {
        // Group generation may render the session for a different speaker. Inheritance always
        // belongs to the persisted group owner, never to the current speaker.
        val owner = if (session.isGroup) this.session(session.id) else session
        val projector = RegexProjector(effective(owner))
        if (!projector.requestActive) return candidates
        val result = candidates.toMutableList()
        var distance = 0
        for (index in candidates.indices.reversed()) {
            currentCoroutineContext().ensureActive()
            val candidate = candidates[index]
            if (!projector.eligible(candidate)) continue
            if (++distance > projector.maxDepth) break
            val opening = index == 0 && projector.checkOpening && candidate.role == ChatRole.assistant &&
                chats.contextAnchorOrder(session.id, candidate.id) == 0L
            result[index] = projector.request(candidate, opening, distance)
        }
        return result
    }
    private suspend fun session(id: String) = chats.getSession(id) ?: throw StError.NotFound(id)
    private fun now() = Instant.now().toString()
}
