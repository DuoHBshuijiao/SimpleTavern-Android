package com.simpletavern.core.llm

import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

/**
 * The latest model requests and what came back (feature G10), for the player to look into errors and to export a
 * request as sent (feature I09). Kept in memory only, the newest [CAPACITY]; every credential the connection
 * knows of is masked before anything is kept, in the URL, the headers and both bodies.
 */
object HttpLog {
    const val CAPACITY = 40
    private const val MAX_BODY = 2_000_000
    private const val MAX_RESPONSE = 2_000_000
    /** Past this much in all, the oldest requests go early. */
    private const val MAX_TOTAL = 16_000_000

    class Entry(
        val id: Long,
        val at: String,
        /** The task that sent it (a reply, a summary); null for one sent outside a task. */
        val taskId: String?,
        val method: String,
        val url: String,
        val model: String?,
        val requestHeaders: Map<String, String>,
        /** The request body as sent, cut at [MAX_BODY] characters. */
        val requestBody: String,
        val status: Int? = null,
        private val received: StringBuilder = StringBuilder(),
        val error: String? = null,
        val durationMs: Long? = null,
    ) {
        val bodyCut get() = requestBody.length >= MAX_BODY
        /** What came back so far: the stream's events one per line, or an error's body. */
        val response: String get() = synchronized(received) { received.toString() }
        val responseCut get() = synchronized(received) { received.length >= MAX_RESPONSE }
        internal val size get() = requestBody.length + synchronized(received) { received.length }
        internal fun append(text: String) = synchronized(received) {
            if (received.length < MAX_RESPONSE) received.append(text.take(MAX_RESPONSE - received.length)).append('\n')
        }
        internal fun copy(status: Int? = this.status, error: String? = this.error, durationMs: Long? = this.durationMs) =
            Entry(id, at, taskId, method, url, model, requestHeaders, requestBody, status, received, error, durationMs)
    }

    private val ids = AtomicLong()
    private val entries = ArrayDeque<Entry>()

    /** Newest first. */
    fun entries(): List<Entry> = synchronized(entries) { entries.reversed() }

    fun clear() = synchronized(entries) { entries.clear() }

    private val sensitive = setOf("authorization", "x-api-key", "api-key", "x-goog-api-key", "proxy-authorization", "cookie", "chatgpt-account-id")

    internal fun start(p: ProviderConfig, taskId: String?, method: String, url: String, headers: Map<String, String>, body: String, model: String?): Long {
        val id = ids.incrementAndGet()
        val masked = headers.mapValues { (k, v) -> if (k.lowercase() in sensitive) "<redacted>" else p.redact(v) }
        val entry = Entry(id, Instant.now().toString(), taskId, method, p.redact(url), model, masked, p.redact(body.take(MAX_BODY)))
        synchronized(entries) {
            entries.addLast(entry)
            while (entries.size > CAPACITY || (entries.size > 1 && entries.sumOf { it.size } > MAX_TOTAL)) entries.removeFirst()
        }
        return id
    }

    /** Adds to what came back for request [id] (a stream's events, as they arrive), up to [MAX_RESPONSE]. */
    internal fun received(p: ProviderConfig, id: Long, text: String) {
        val entry = synchronized(entries) { entries.firstOrNull { it.id == id } } ?: return
        if (!entry.responseCut) entry.append(p.redact(text))
    }

    internal fun finish(p: ProviderConfig, id: Long, status: Int?, error: String?, startedNanos: Long) = update(id) { e ->
        e.copy(status = status ?: e.status, error = error?.let(p::redact), durationMs = (System.nanoTime() - startedNanos) / 1_000_000)
    }

    internal fun status(id: Long, status: Int) = update(id) { it.copy(status = status) }

    private fun update(id: Long, change: (Entry) -> Entry) = synchronized(entries) {
        val i = entries.indexOfFirst { it.id == id }
        if (i >= 0) entries[i] = change(entries[i])
    }
}
