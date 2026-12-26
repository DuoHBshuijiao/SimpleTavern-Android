package com.simpletavern.app.stage.pages

import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.llm.HttpLog
import com.simpletavern.core.model.ChatRole
import com.simpletavern.core.model.MessageCandidate
import com.simpletavern.core.model.MessageNode
import com.simpletavern.core.model.StError
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/** One message as a file holds it: who said it, what, and its reasoning. */
data class FileMessage(val role: ChatRole, val name: String, val content: String, val reasoning: String? = null, val at: String? = null)

/** The formats a session is written out as (features I08, I09), and read back from as a new session. */
enum class SessionFormat(val label: String, val ext: String, val mime: String) {
    MARKDOWN("Markdown", "md", "text/markdown"),
    TXT("TXT", "txt", "text/plain"),
    JSON("JSON", "json", "application/json"),
    JSONL("JSONL", "jsonl", "application/x-ndjson"),
    REQUEST("请求 JSON", "json", "application/json"),
}

/** Writing a session out (features I08, I09). */
object SessionExport {
    internal const val UNKNOWN_MEMBER = "未知成员"

    /** The messages of [nodes] as shown: each one's showing version, the empty ones and tool exchanges left out. */
    fun messages(nodes: List<MessageNode>, character: String, player: String,
                 groupNames: Map<String, String>? = null): List<FileMessage> = nodes.mapNotNull { n ->
        val m = n.selected ?: return@mapNotNull null
        if (m.role == ChatRole.tool || m.content.isBlank() && m.reasoningContent.isNullOrBlank()) return@mapNotNull null
        val name = when (m.role) {
            ChatRole.user -> m.senderName?.takeIf { it.isNotBlank() } ?: player
            ChatRole.assistant -> if (groupNames == null) character else {
                m.senderName?.takeIf { it.isNotBlank() }
                    ?: m.characterId?.let(groupNames::get)?.takeIf { it.isNotBlank() }
                    ?: UNKNOWN_MEMBER
            }
            else -> "系统"
        }
        FileMessage(m.role, name, m.content, m.reasoningContent?.takeIf { it.isNotBlank() }, m.createdAt)
    }

    fun markdown(title: String, messages: List<FileMessage>, withReasoning: Boolean): String = buildString {
        append("# ").append(title).append("\n\n")
        for (m in messages) {
            append("## ").append(m.name).append("\n\n")
            if (withReasoning && m.reasoning != null) {
                append("<details>\n<summary>思考</summary>\n\n").append(m.reasoning.trim()).append("\n\n</details>\n\n")
            }
            append(m.content.trim()).append("\n\n")
        }
    }

    fun txt(title: String, messages: List<FileMessage>): String = buildString {
        append(title).append("\n\n")
        for (m in messages) append(m.name).append("：").append(m.content.trim()).append("\n\n")
    }

    private fun json(m: FileMessage) = JSONObject().put("role", m.role.name).put("name", m.name).put("content", m.content)
        .apply { m.reasoning?.let { put("reasoning", it) }; m.at?.let { put("createdAt", it) } }

    fun json(title: String, character: String, messages: List<FileMessage>): String = JSONObject()
        .put("format", "simpletavern-session").put("title", title).put("character", character)
        .put("exportedAt", Instant.now().toString())
        .put("messages", JSONArray().apply { messages.forEach { put(json(it)) } }).toString(2)

    fun jsonl(messages: List<FileMessage>): String = messages.joinToString("\n") { json(it).toString() } + "\n"

    /** The latest request this session sent (feature I09), as the HTTP log kept it; null when there is none since the app started. */
    suspend fun lastRequest(core: SimpleTavernCore, chatId: String): String? {
        for (e in core.httpLog()) {
            val task = e.taskId ?: continue
            val chat = runCatching { core.getTask(task).chatId }.getOrNull()
            if (chat == chatId) return runCatching { JSONObject(e.requestBody).toString(2) }.getOrDefault(e.requestBody)
        }
        return null
    }
}

/** Reading a file back as one new session (the author's wish under I08): any of the [SessionFormat]s. */
object SessionImport {
    fun parse(name: String, text: String): List<FileMessage> {
        val body = text.removePrefix("﻿").trim()
        if (body.isEmpty()) throw StError.Validation("文件是空的")
        val messages = when {
            body.startsWith("{") || body.startsWith("[") -> runCatching { json(body) }.getOrElse { if (name.endsWith(".jsonl")) jsonl(body) else throw it }
            name.endsWith(".jsonl") -> jsonl(body)
            name.endsWith(".md") || body.lineSequence().any { it.startsWith("## ") } -> markdown(body)
            else -> txt(body)
        }
        if (messages.isEmpty()) throw StError.Validation("文件里没认出消息")
        return messages
    }

    private fun role(value: String?): ChatRole = when (value?.lowercase()) {
        "user", "human" -> ChatRole.user
        "system", "developer" -> ChatRole.system
        else -> ChatRole.assistant
    }

    /** A message's text from a string or a list of parts (OpenAI, Anthropic, Gemini). */
    private fun textOf(value: Any?): String = when (value) {
        is String -> value
        is JSONArray -> (0 until value.length()).mapNotNull { i ->
            when (val part = value.opt(i)) {
                is String -> part
                is JSONObject -> part.optString("text").takeIf { it.isNotEmpty() && part.optString("type") != "thinking" }
                else -> null
            }
        }.joinToString("\n")
        else -> ""
    }

    private fun json(body: String): List<FileMessage> {
        if (body.startsWith("[")) return messagesOf(JSONArray(body))
        val o = JSONObject(body)
        // This app's own export; then the requests of OpenAI-compatible, Anthropic and Gemini.
        o.optJSONArray("messages")?.let { list ->
            val system = o.opt("system")?.let(::textOf)?.takeIf { it.isNotBlank() }?.let { listOf(FileMessage(ChatRole.system, "系统", it)) }.orEmpty()
            return system + messagesOf(list)
        }
        o.optJSONArray("contents")?.let { list ->
            val system = o.optJSONObject("systemInstruction")?.optJSONArray("parts")?.let(::textOf)?.takeIf { it.isNotBlank() }
            return listOfNotNull(system?.let { FileMessage(ChatRole.system, "系统", it) }) + (0 until list.length()).mapNotNull { i ->
                val c = list.optJSONObject(i) ?: return@mapNotNull null
                val r = if (c.optString("role") == "model") ChatRole.assistant else ChatRole.user
                FileMessage(r, "", textOf(c.optJSONArray("parts"))).takeIf { it.content.isNotBlank() }
            }
        }
        o.optJSONArray("input")?.let { return messagesOf(it) }
        throw StError.Validation("认不出这个 JSON")
    }

    private fun messagesOf(list: JSONArray): List<FileMessage> = (0 until list.length()).mapNotNull { i ->
        val m = list.optJSONObject(i) ?: return@mapNotNull null
        val r = m.optString("role")
        if (r == "tool" || m.has("tool_call_id")) return@mapNotNull null
        val content = textOf(m.opt("content"))
        val reasoning = m.optString("reasoning").ifBlank { m.optString("reasoning_content") }.ifBlank { null }
        FileMessage(role(r), m.optString("name"), content, reasoning, m.optString("createdAt").ifBlank { null })
            .takeIf { it.content.isNotBlank() }
    }

    private fun jsonl(body: String): List<FileMessage> = messagesOf(JSONArray().apply {
        body.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.forEach { put(JSONObject(it)) }
    })

    /** `## 名字` headings, each followed by what that one said; a `<details>` block right under it is the reasoning. */
    private fun markdown(body: String): List<FileMessage> {
        val out = mutableListOf<Pair<String, StringBuilder>>()
        for (line in body.lines()) {
            when {
                line.startsWith("## ") -> out += line.removePrefix("## ").trim() to StringBuilder()
                line.startsWith("# ") && out.isEmpty() -> {}
                out.isNotEmpty() -> out.last().second.append(line).append('\n')
            }
        }
        val details = Regex("^\\s*<details>\\s*<summary>[^<]*</summary>(.*?)</details>", setOf(RegexOption.DOT_MATCHES_ALL))
        return named(out.map { (name, text) ->
            val raw = text.toString()
            val m = details.find(raw)
            name to ((if (m != null) raw.removeRange(m.range) else raw).trim() to m?.groupValues?.get(1)?.trim())
        })
    }

    /** `名字：话` paragraphs. */
    private fun txt(body: String): List<FileMessage> {
        val line = Regex("^([^：:\\n]{1,40})[：:](.*)$")
        val out = mutableListOf<Pair<String, StringBuilder>>()
        for (l in body.lines()) {
            val m = line.find(l)
            if (m != null) out += m.groupValues[1].trim() to StringBuilder(m.groupValues[2].trim()).append('\n')
            else if (out.isNotEmpty()) out.last().second.append(l).append('\n')
        }
        return named(out.map { (n, t) -> n to (t.toString().trim() to null) })
    }

    /**
     * Speakers known only by name: the first name heard is the character's unless it is said by the player first
     * (a file that opens with the player); every other name is the player's. Good enough for two-person play.
     */
    private fun named(items: List<Pair<String, Pair<String, String?>>>): List<FileMessage> {
        val names = items.map { it.first }.distinct()
        val character = names.firstOrNull { it !in PLAYER_NAMES } ?: names.firstOrNull()
        return items.mapNotNull { (name, body) ->
            val (content, reasoning) = body
            if (content.isBlank()) return@mapNotNull null
            val r = when (name) { "系统", "System", "system" -> ChatRole.system; character -> ChatRole.assistant; else -> ChatRole.user }
            FileMessage(r, name, content, reasoning)
        }
    }

    private val PLAYER_NAMES = setOf("用户", "我", "User", "user", "You", "you")

    /** [messages] as a new session of [characterId] titled [title], with no opening of its own; returns its id. */
    suspend fun create(core: SimpleTavernCore, characterId: String, title: String, messages: List<FileMessage>): String {
        val chat = core.createChat(characterId, title = title, useOpeningMessage = false)
        val at = Instant.now().toString()
        for (m in messages) {
            core.appendMessage(chat.id, MessageCandidate(
                id = java.util.UUID.randomUUID().toString().replace("-", ""), role = m.role, content = m.content,
                reasoningContent = m.reasoning, characterId = characterId.takeIf { m.role == ChatRole.assistant },
                createdAt = m.at ?: at,
            ))
        }
        return chat.id
    }
}
