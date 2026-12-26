package com.simpletavern.core.model

import kotlinx.serialization.Serializable

enum class ContentRegexScope { GLOBAL, SESSION, CHARACTER }

/** Inheritance and an explicit empty list have different meanings. Overrides belong to one chat only. */
data class ContentRegexEdit(
    val rules: List<ContentRegexRule> = emptyList(),
    val inherit: Boolean = false,
    val enabledByRuleId: Map<String, Boolean> = emptyMap(),
    val orderByRuleId: Map<String, Int> = emptyMap(),
    val depth: Int = 50,
)

class ContentRegexSnapshot(
    val scope: ContentRegexScope,
    val id: String?,
    val sourceNamespace: String?,
    val edit: ContentRegexEdit,
    val globalRules: List<ContentRegexRule>,
    val inheritedRules: List<ContentRegexRule>,
    val inheritedFrom: String,
    val revision: String,
) {
    val effectiveRules: List<ContentRegexRule> get() = resolve(edit)
    fun resolve(edit: ContentRegexEdit): List<ContentRegexRule> {
        val rules = if (scope != ContentRegexScope.SESSION) edit.rules else {
            val local = if (edit.inherit) inheritedRules else edit.rules
            (globalRules + local).distinctBy { it.id }.map { rule ->
                val enabled = edit.enabledByRuleId[rule.id] ?: rule.enabled
                val order = edit.orderByRuleId[rule.id] ?: rule.order
                if (enabled == rule.enabled && order == rule.order) rule else rule.copy(enabled = enabled, order = order)
            }
        }
        return rules.sortedWith(compareBy({ it.order }, { it.id }))
    }

    override fun toString() = "ContentRegexSnapshot(scope=$scope, count=${edit.rules.size})"
}

/** Immutable projection for a single session. No candidate or rule text is placed in logs. */
interface ContentRegexProjector {
    val active: Boolean
    val maxDepth: Int
    val signature: String
    fun eligible(candidate: MessageCandidate): Boolean
    /** Display follows the active rules for the whole transcript. This method leaves request fields untouched. */
    suspend fun display(candidate: MessageCandidate): MessageContentProjection
    /** Distance starts at one for the newest eligible candidate of the request. */
    suspend fun project(candidate: MessageCandidate, opening: Boolean, distance: Int): MessageContentProjection
}

@Serializable
data class ContentRegexRule(
    val id: String,
    val name: String? = null,
    val enabled: Boolean = true,
    val order: Int = 0,
    val pattern: String = "",
    val action: String = "remove",
    val replacement: String? = null,
    val matchMode: String = "global",
    val scanDepthOverride: Int? = null,
    val extractSource: String = "whole_match",
    val extractGroupIndex: Int? = null,
    val engine: String = "re2",
    val roles: Set<ChatRole> = setOf(ChatRole.user, ChatRole.assistant),
    val visualOnly: Boolean = false,
    val applyToReasoning: Boolean = false,
    val scanAllHistory: Boolean = false,
    val skipOpeningMessage: Boolean = true,
)

@Serializable
data class RegexExtraction(
    val ruleId: String, val ruleName: String, val action: String, val value: String,
    val matchedText: String, val start: Int, val end: Int,
)

@Serializable
data class RegexRuleError(val ruleId: String, val code: String, val message: String)

@Serializable
data class ContentRegexOutput(
    val persistedText: String, val displayText: String,
    val extractedItems: List<RegexExtraction> = emptyList(),
    val errors: List<RegexRuleError> = emptyList(),
    val sourceProcessed: Boolean = false,
    val messageRole: ChatRole? = null,
    /** Only for interactive drafts. Skipped and failed rules have no entry. */
    @kotlinx.serialization.Transient val matchCounts: Map<String, Int> = emptyMap(),
)

@Serializable
data class ContentRegexRecord(
    val messageId: String, val chatId: String, val nodeId: String, val orderIndex: Long,
    val revision: Long, val sourceText: String, val rulesJson: String,
    val output: ContentRegexOutput, val queueStatus: String,
    val consumedByTaskId: String? = null, val updatedAt: String,
)

/** Which entries were written by this scan, as opposed to still-valid records reused in its window. */
class ContentRegexScan(val records: List<ContentRegexRecord>, val writtenIds: Set<String>)

@Serializable
data class MessageContentProjection(
    val messageId: String,
    val content: String,
    val displayContent: String,
    val reasoningContent: String? = null,
    val displayReasoningContent: String? = null,
    val errors: List<RegexRuleError> = emptyList(),
)
