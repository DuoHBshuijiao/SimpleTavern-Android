package com.simpletavern.core.memory

import com.simpletavern.core.data.Jsonx
import com.simpletavern.core.model.*
import org.junit.Assert.*
import org.junit.Test

class ToolHistoryTest {
    private val native = ProviderTurn(LlmProtocol.GEMINI_GENERATE_CONTENT, "gemini-test",
        """[{"text":"查询中"},{"functionCall":{"name":"lookup","args":{"n":1}},"thoughtSignature":"opaque"},{"functionCall":{"name":"lookup","args":{"n":2}}}]""")
    private val calls = listOf(
        StreamEvent.ToolCall("req:gemini:0", "lookup", """{"n":1}"""),
        StreamEvent.ToolCall("req:gemini:1", "lookup", """{"n":2}"""),
    )
    private val batch = StateToolTurn(false).message(calls, native).toolCallsJson!!
    private val head = MessageCandidate("head", ChatRole.assistant, "查询中", toolCallsJson = batch,
        generationMetadataJson = Jsonx.encode(GenerationMetadata(requestId = "req", providerTurn = native)), createdAt = "t")

    private fun result(id: String?, text: String) =
        MessageCandidate("row-$text", ChatRole.tool, text, toolCallId = id, createdAt = "t")

    @Test fun geminiSameNameCallsWithoutNativeIdsReplayInCallOrderAndKeepTheirSignature() {
        val notes = mutableListOf<String>()
        val rows = listOf(head, result("req:gemini:1", "second"), result("req:gemini:0", "first"))
        val group = historyGroups(rows, notes).single().map { it.historyContext() }
        assertEquals(listOf("查询中", "first", "second"), group.map { it.content })
        assertEquals(calls.map { it.callId }, group.drop(1).map { it.toolCallId })
        assertEquals(native, group.first().providerTurn)
        assertEquals(batch, group.first().toolCallsJson)
        assertTrue(notes.isEmpty())
    }

    @Test fun reusedIdsRemainScopedToTheAdjacentBatch() {
        val call = head.copy(toolCallsJson = """[{"id":"again"}]""", generationMetadataJson = null)
        val rows = listOf(call, result("again", "one"), call.copy(id = "next"), result("again", "two"))
        val groups = historyGroups(rows, mutableListOf())
        assertEquals(listOf("one", "two"), groups.map { it.last().content })
        val notes = mutableListOf<String>()
        val interrupted = historyGroups(rows.drop(1), notes)
        assertEquals("two", interrupted.single().last().content)
        assertEquals(listOf("orphan_tool_result_omitted"), notes)
    }

    @Test fun ambiguousOrPartialBatchesNeverReplayAnUnansweredNativeCall() {
        val a = result("req:gemini:0", "first")
        val b = result("req:gemini:1", "second")
        val cases = listOf(
            listOf(head, a),
            listOf(head, a, a.copy(id = "duplicate")),
            listOf(head, a, b.copy(toolCallId = null)),
            listOf(head.copy(toolCallsJson = """[{"id":"x"},{"id":"x"}]"""), result("x", "a"), result("x", "b")),
            listOf(head.copy(toolCallsJson = """[{}]"""), result(null, "a")),
            listOf(head.copy(toolCallsJson = """[{"id":""}]"""), result("", "a")),
            listOf(head.copy(toolCallsJson = """[{"id":1}]"""), result("1", "a")),
            listOf(head.copy(toolCallsJson = "["), a),
        )
        for (rows in cases) {
            val notes = mutableListOf<String>()
            val fallback = historyGroups(rows, notes).single().single().historyContext()
            assertEquals("查询中", fallback.content)
            assertNull(fallback.toolCallsJson)
            assertNull(fallback.providerTurn)
            assertEquals(listOf("incomplete_tool_exchange_omitted"), notes)
            assertEquals(native, rows.first().historyContext().providerTurn)
        }
        assertTrue(historyGroups(listOf(head.copy(content = ""), a), mutableListOf()).isEmpty())
    }

    @Test fun ordinaryAssistantMessagesKeepTheirNativePartsAndOptionalReasoning() {
        val plain = native.copy(contentJson = """[{"text":"查询中","thoughtSignature":"opaque"}]""")
        val metadata = Jsonx.encode(GenerationMetadata(requestId = "plain", providerTurn = plain))
        for (raw in listOf(null, "[]", "[ ]")) {
            val row = head.copy(toolCallsJson = raw, generationMetadataJson = metadata, reasoningContent = "思考内容")
            val notes = mutableListOf<String>()
            val message = historyGroups(listOf(row), notes).single().single().historyContext()
            assertEquals(plain, message.providerTurn)
            assertNull(message.toolCallsJson)
            assertEquals("思考内容", message.reasoningContent)
            assertFalse(Jsonx.encode(message).contains("思考内容"))
            assertTrue(notes.isEmpty())
        }
    }

    @Test fun interruptionBetweenNativeCompletionAndLocalCallSaveCannotLeaveAnOrphan() {
        fun projected(turn: ProviderTurn) = head.copy(toolCallsJson = null, generationMetadataJson = Jsonx.encode(
            GenerationMetadata(requestId = "stopped", status = "stopped", providerTurn = turn))).historyContext()
        val turns = listOf(native,
            ProviderTurn(LlmProtocol.BEDROCK_CONVERSE, "test", """[{"toolUse":{"toolUseId":"x"}}]"""),
            ProviderTurn(LlmProtocol.ANTHROPIC_MESSAGES, "test", """[{"type":"tool_use","id":"x"}]"""),
            ProviderTurn(LlmProtocol.OPENAI_RESPONSES, "test", """[{"type":"function_call","call_id":"x"}]"""))
        for (turn in turns) {
            val message = projected(turn)
            assertNull(message.providerTurn)
            assertEquals("查询中", message.content)
        }
        val plain = native.copy(contentJson = """[{"text":"functionCall","thoughtSignature":"opaque"}]""")
        val search = turns[2].copy(contentJson = """[{"type":"server_tool_use","name":"web_search"}]""")
        assertEquals(plain, projected(plain).providerTurn)
        assertEquals(search, projected(search).providerTurn)
    }

    @Test fun maintenanceContinuationIncludesReasoningOnlyWhenReplayIsEnabled() {
        for (enabled in listOf(true, false)) {
            val turn = StateToolTurn(enabled)
            turn.append(StreamEvent.Delta("分析", reasoning = true))
            turn.append(StreamEvent.Delta("步骤", reasoning = true))
            turn.append(StreamEvent.Delta("查询中"))
            val message = turn.message(calls, null)
            assertEquals("查询中", message.content)
            assertEquals(if (enabled) "分析步骤" else null, message.reasoningContent)
            assertFalse(Jsonx.encode(message).contains("分析步骤"))
            assertEquals(batch, message.toolCallsJson)
        }
    }

    @Test fun emptyReasoningFieldIsDistinctFromAnAbsentOne() {
        val turn = StateToolTurn(true)
        assertNull(turn.message(calls, null).reasoningContent)
        turn.append(StreamEvent.Delta("", reasoning = true))
        assertEquals("", turn.message(calls, null).reasoningContent)
        assertEquals("", head.copy(reasoningContent = "").historyContext().reasoningContent)
        assertNull(head.historyContext().reasoningContent)
    }
}
