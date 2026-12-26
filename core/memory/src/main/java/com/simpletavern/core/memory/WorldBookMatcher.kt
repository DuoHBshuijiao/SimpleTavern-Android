package com.simpletavern.core.memory

import com.simpletavern.core.model.ChatRole
import com.simpletavern.core.model.ContextMessage
import com.simpletavern.core.model.WorldBook
import com.simpletavern.core.model.WorldBookAttachment
import com.simpletavern.core.model.WorldBookEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class WorldBookMatch(
    val book: WorldBook,
    val entry: WorldBookEntry,
    val scanDepth: Int,
    val scannedCount: Int,
    val insertDepth: Int,
    val triggered: Boolean,
    val hit: WorldBookHit?,
    /** Editor-only check of the complete input, without default multiline, depth or enablement. */
    val editorHit: WorldBookHit?,
) {
    val positionSupported get() = entry.position == null || entry.position in WorldBookMatcher.positions
    val hasBody = entry.content.isNotBlank()
    val injectable get() = triggered && hasBody && positionSupported
}

object WorldBookMatcher {
    internal val positions = setOf("before_system_prompt", "after_system_prompt", "top_of_chat", "bottom_of_chat", "at_depth")

    fun validationError(entry: WorldBookEntry): String? = if (entry.regex.isBlank()) null else
        WorldBookPattern.compile(entry.regex, entry.position == null).problem?.message

    suspend fun preview(
        books: List<WorldBook>,
        history: List<ContextMessage>,
        attachments: List<WorldBookAttachment> = emptyList(),
        defaultScanDepth: Int = 2,
        singleEntry: Boolean = false,
    ): List<WorldBookMatch> = withContext(Dispatchers.Default) {
        val results = mutableListOf<WorldBookMatch>()
        WorldBookPlan(books, attachments, defaultScanDepth).match(history, results = results, singleEntry = singleEntry)
        results
    }
}

internal data class MatchedBook(val book: WorldBook, val insertDepth: Int, val entries: List<WorldBookEntry>)

/** One plan per context build. Only the compiled patterns survive a second pass after history trimming. */
internal class WorldBookPlan(
    books: List<WorldBook>,
    attachments: List<WorldBookAttachment>,
    private val defaultScanDepth: Int,
) {
    private val prepared = books.map { book -> book to book.entries.sortedBy { it.orderIndex } }
    private val overrides = buildMap<String, WorldBookAttachment> {
        for (attachment in attachments) putIfAbsent(attachment.worldBookId, attachment)
    }
    private val patterns = mutableMapOf<Pair<String, Boolean>, WorldBookPattern>()

    private fun pattern(raw: String, multiline: Boolean): WorldBookPattern {
        val key = raw to multiline
        return patterns[key] ?: WorldBookPattern.compile(raw, multiline).also {
            if (patterns.size < 64) patterns[key] = it
        }
    }

    /** Null denotes an over-limit window. Truncating it could silently change anchors and negations. */
    private fun window(messages: List<ContextMessage>, count: Int): String? {
        if (count == 0) return ""
        if (count == 1) return messages.last().content.takeIf { it.length <= WorldBookPattern.MAX_SCAN }
        val start = messages.size - count
        var length = count - 1
        for (i in start until messages.size) {
            if (messages[i].content.length > WorldBookPattern.MAX_SCAN - length) return null
            length += messages[i].content.length
        }
        return buildString(length) {
            for (i in start until messages.size) {
                if (i > start) append('\n')
                append(messages[i].content)
            }
        }
    }

    suspend fun match(
        history: List<ContextMessage>,
        notes: MutableList<String>? = null,
        results: MutableList<WorldBookMatch>? = null,
        singleEntry: Boolean = false,
    ): List<MatchedBook> = withContext(Dispatchers.Default) {
        val explicitHistory by lazy(LazyThreadSafetyMode.NONE) {
            history.filter { it.role != ChatRole.system && it.role != ChatRole.tool }
        }
        val editorText by lazy(LazyThreadSafetyMode.NONE) { window(history, history.size) }
        var previousCount = -1
        var previousExplicit = false
        var scanText: String? = null
        prepared.map { (book, entries) ->
            val attachment = overrides[book.id]
            val bookDepth = attachment?.scanDepth?.takeIf { it >= 1 } ?: defaultScanDepth.coerceAtLeast(0)
            val insert = attachment?.insertDepth?.coerceAtLeast(1) ?: 5
            val active = entries.filter { entry ->
                ensureActive()
                if (!entry.enabled && results == null) return@filter false
                val explicit = entry.scanDepth != null
                val depth = entry.scanDepth?.coerceAtLeast(0) ?: bookDepth
                val always = entry.constantActive || (!explicit && depth == 0)
                val raw = entry.regex.takeUnless { it.isBlank() }
                var count = 0
                val hit = when {
                    !entry.enabled || raw == null -> null
                    always -> pattern(raw, entry.position == null).problem?.let { WorldBookHit(problem = it) }
                    else -> {
                        val source = if (explicit) explicitHistory else history
                        count = depth.coerceAtMost(source.size)
                        if (count != previousCount || explicit != previousExplicit) {
                            scanText = window(source, count)
                            previousCount = count
                            previousExplicit = explicit
                        }
                        pattern(raw, entry.position == null).search(scanText, coroutineContext)
                    }
                }
                hit?.problem?.let { notes?.add(it.diagnostic) }
                val triggered = entry.enabled && (always || hit?.sample != null)
                if (results != null) {
                    val editorHit = if (singleEntry && raw != null)
                        pattern(raw, false).search(editorText, coroutineContext) else null
                    results += WorldBookMatch(book, entry, depth, count,
                        if (entry.position == null) insert else entry.injectDepth.coerceAtLeast(1),
                        triggered, hit, editorHit)
                }
                triggered
            }
            MatchedBook(book, insert, active)
        }
    }
}
