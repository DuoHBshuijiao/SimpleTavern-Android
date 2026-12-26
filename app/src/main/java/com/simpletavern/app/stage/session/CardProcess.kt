package com.simpletavern.app.stage.session

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** One step on the way to a reply, in the order it happened. */
sealed interface ProcessBlock {
    class Thought(val text: String) : ProcessBlock
    /** What the model wrote between tool calls: ordinary text, printed as the reply is. */
    class Said(val text: String) : ProcessBlock
    /** [result] is null until the tool has answered. */
    class ToolUse(
        val name: String, val arguments: String, val result: String?,
        val round: String = "", val callId: String = "", val record: String? = null,
        val ambiguous: Boolean = false,
    ) : ProcessBlock
}

/**
 * How a reply's reasoning and tool calls print among its text: each a box of its own, shut to one line until
 * tapped. They go to the printer as fenced blocks in the card's Markdown (see [com.simpletavern.app.stage.scene.CardMarkdown]),
 * so everything that prints a card's text prints them the same way.
 */
object CardProcess {
    const val FENCE_INFO = "st-process"
    const val THOUGHT = "think"
    const val TOOL = "tool"
    private const val MAX_SHOWN = 8000

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    private val pretty = Json { prettyPrint = true; prettyPrintIndent = "  " }

    class Call(val id: String, val name: String, val arguments: String)

    /** The calls in a candidate's `toolCallsJson`; none if there are none or it cannot be read. */
    fun callsOf(json: String?): List<Call> {
        if (json.isNullOrBlank()) return emptyList()
        val array = runCatching { Json.parseToJsonElement(json) as? JsonArray }.getOrNull() ?: return emptyList()
        return array.mapNotNull { element ->
            val call = element as? JsonObject ?: return@mapNotNull null
            val function = call["function"] as? JsonObject
            val name = (function?.get("name") as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            Call((call["id"] as? JsonPrimitive)?.contentOrNull.orEmpty(), name, (function["arguments"] as? JsonPrimitive)?.contentOrNull.orEmpty())
        }
    }

    /**
     * The Markdown for a card: [process], then [reasoning] and [text] of the version showing. A box is open if its
     * place in that order is in [opened]; the reasoning being written ([thinkingNow]) is open so it can be watched.
     */
    fun compose(process: List<ProcessBlock>, reasoning: String, text: String, opened: Set<Int>, thinkingNow: Boolean = false): String {
        if (process.isEmpty() && reasoning.isBlank()) return text
        val parts = ArrayList<String>(process.size + 2)
        process.forEachIndexed { i, block ->
            parts += when (block) {
                is ProcessBlock.Said -> block.text
                is ProcessBlock.Thought -> thought(i, block.text, i in opened, false)
                is ProcessBlock.ToolUse -> tool(i, block, i in opened)
            }
        }
        if (reasoning.isNotBlank()) parts += thought(process.size, reasoning, thinkingNow || process.size in opened, thinkingNow)
        if (text.isNotBlank()) parts += text
        return parts.joinToString("\n\n")
    }

    private fun mark(open: Boolean) = if (open) "▾" else "▸"

    private fun thought(id: Int, text: String, open: Boolean, now: Boolean) =
        fence(THOUGHT, id, open, "${mark(open)} ${if (now) "思考中" else "思考"} · ${text.length} 字", text.trim())

    private fun tool(id: Int, t: ProcessBlock.ToolUse, open: Boolean): String {
        val title = "${mark(open)} 调用 ${t.name}" + if (t.result == null) " · 等结果" else " · 已返回"
        val arguments = readable(t.arguments).takeUnless { it.isBlank() || it == "{}" }
        val body = listOfNotNull(arguments?.let { "参数\n$it" }, t.result?.let { "结果\n${readable(it)}" }).joinToString("\n\n")
        return fence(TOOL, id, open, title, body)
    }

    /** JSON set out on lines; anything else as it is. Very long ones are cut: this is for a look, not for copying. */
    private fun readable(raw: String): String {
        val set = formatted(raw)
        return if (set.length > MAX_SHOWN) set.take(MAX_SHOWN) + "\n…（太长，只显示前 $MAX_SHOWN 字）" else set
    }

    internal fun formatted(raw: String): String =
        runCatching { pretty.encodeToString(JsonElement.serializer(), Json.parseToJsonElement(raw)) }.getOrDefault(raw)

    private fun fence(kind: String, id: Int, open: Boolean, title: String, body: String): String {
        val literal = if (open && body.isNotEmpty()) "$title\n$body" else title
        // Longer than any run of backticks inside, so nothing in the text can end the block early.
        val ticks = "`".repeat(maxOf(3, (Regex("`+").findAll(literal).maxOfOrNull { it.value.length } ?: 0) + 1))
        return "$ticks$FENCE_INFO $kind $id ${if (open) "open" else "shut"}\n$literal\n$ticks"
    }
}
