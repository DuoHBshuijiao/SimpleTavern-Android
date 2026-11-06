package com.simpletavern.core.llm

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class StreamedResponseTest {
    private fun assembled(vararg events: String): JsonObject =
        Json.parseToJsonElement(StreamedResponse.assemble(events.joinToString("\n") + "\n")!!).jsonObject

    private val JsonElement.o get() = jsonObject
    private val JsonElement.a get() = jsonArray
    private val JsonElement.s get() = jsonPrimitive.content

    @Test fun openAiChunksBecomeOneCompletion() {
        val r = assembled(
            """{"id":"c1","object":"chat.completion.chunk","model":"m","choices":[{"index":0,"delta":{"role":"assistant","content":"","reasoning_content":"想"},"finish_reason":null}]}""",
            """{"id":"c1","object":"chat.completion.chunk","model":"m","choices":[{"index":0,"delta":{"content":"你"},"finish_reason":null}]}""",
            """{"id":"c1","object":"chat.completion.chunk","model":"m","choices":[{"index":0,"delta":{"content":"好","tool_calls":[{"index":0,"id":"t1","type":"function","function":{"name":"read_file","arguments":"{\"pa"}}]},"finish_reason":null}]}""",
            """{"id":"c1","object":"chat.completion.chunk","model":"m","choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"id":"","function":{"arguments":"th\":1}"}},{"index":1,"id":"t2","type":"function","function":{"name":"shell","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}""",
            """{"id":"c1","object":"chat.completion.chunk","model":"m","choices":[],"usage":{"prompt_tokens":3,"completion_tokens":2}}""",
            "[DONE]",
        )
        assertEquals("chat.completion", r["object"]!!.s)
        assertEquals(3, r["usage"]!!.o["prompt_tokens"]!!.jsonPrimitive.int)
        val choice = r["choices"]!!.a.single().o
        assertEquals("tool_calls", choice["finish_reason"]!!.s)
        assertFalse("the stream's word for it is gone", "delta" in choice)
        val message = choice["message"]!!.o
        assertEquals("assistant", message["role"]!!.s)
        assertEquals("你好", message["content"]!!.s)
        assertEquals("想", message["reasoning_content"]!!.s)
        val calls = message["tool_calls"]!!.a
        assertEquals(2, calls.size)
        assertEquals("t1", calls[0].o["id"]!!.s)
        assertEquals("read_file", calls[0].o["function"]!!.o["name"]!!.s)
        assertEquals("""{"path":1}""", calls[0].o["function"]!!.o["arguments"]!!.s)
        assertEquals("shell", calls[1].o["function"]!!.o["name"]!!.s)
    }

    @Test fun anthropicEventsBecomeOneMessage() {
        val r = assembled(
            """{"type":"message_start","message":{"id":"m1","type":"message","role":"assistant","content":[],"stop_reason":null,"usage":{"input_tokens":5,"output_tokens":1}}}""",
            """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"想"}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"sig"}}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"ping"}""",
            """{"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""",
            """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"你"}}""",
            """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"好"}}""",
            """{"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"t1","name":"shell","input":{}}}""",
            """{"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{\"command\":"}}""",
            """{"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"\"ls\"}"}}""",
            """{"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":9}}""",
            """{"type":"message_stop"}""",
        )
        assertEquals("tool_use", r["stop_reason"]!!.s)
        assertEquals(5, r["usage"]!!.o["input_tokens"]!!.jsonPrimitive.int)
        assertEquals(9, r["usage"]!!.o["output_tokens"]!!.jsonPrimitive.int)
        val content = r["content"]!!.a
        assertEquals("想", content[0].o["thinking"]!!.s)
        assertEquals("sig", content[0].o["signature"]!!.s)
        assertEquals("你好", content[1].o["text"]!!.s)
        assertEquals("ls", content[2].o["input"]!!.o["command"]!!.s)
    }

    @Test fun geminiFramesBecomeOneResponse() {
        val r = assembled(
            """{"candidates":[{"index":0,"content":{"role":"model","parts":[{"text":"想","thought":true}]}}],"modelVersion":"g"}""",
            """{"candidates":[{"index":0,"content":{"role":"model","parts":[{"text":"你"}]}}]}""",
            """{"candidates":[{"index":0,"content":{"role":"model","parts":[{"text":"好"},{"functionCall":{"name":"shell","args":{}}}]},"finishReason":"STOP"}],"usageMetadata":{"totalTokenCount":7}}""",
        )
        assertEquals("g", r["modelVersion"]!!.s)
        assertEquals(7, r["usageMetadata"]!!.o["totalTokenCount"]!!.jsonPrimitive.int)
        val candidate = r["candidates"]!!.a.single().o
        assertEquals("STOP", candidate["finishReason"]!!.s)
        val parts = candidate["content"]!!.o["parts"]!!.a
        assertEquals(3, parts.size)
        assertEquals("想", parts[0].o["text"]!!.s)
        assertEquals("你好", parts[1].o["text"]!!.s)
        assertEquals("shell", parts[2].o["functionCall"]!!.o["name"]!!.s)
    }

    @Test fun aFinishedResponsesStreamIsItsLastEvent() {
        val r = assembled(
            """{"type":"response.created","response":{"id":"r1","status":"in_progress","output":[]}}""",
            """{"type":"response.output_text.delta","output_index":0,"content_index":0,"delta":"你"}""",
            """{"type":"response.completed","response":{"id":"r1","status":"completed","output":[{"type":"message"}]}}""",
        )
        assertEquals("completed", r["status"]!!.s)
        assertEquals(1, r["output"]!!.a.size)
    }

    @Test fun anInterruptedResponsesStreamIsWhatArrived() {
        val r = assembled(
            """{"type":"response.created","response":{"id":"r1","status":"in_progress","output":[]}}""",
            """{"type":"response.output_item.added","output_index":0,"item":{"type":"message","role":"assistant","content":[]}}""",
            """{"type":"response.output_text.delta","output_index":0,"content_index":0,"delta":"你"}""",
            """{"type":"response.output_text.delta","output_index":0,"content_index":0,"delta":"好"}""",
            """{"type":"response.output_item.added","output_index":1,"item":{"type":"function_call","name":"shell","arguments":""}}""",
            """{"type":"response.function_call_arguments.delta","output_index":1,"delta":"{}"}""",
        )
        val output = r["output"]!!.a
        assertEquals("你好", output[0].o["content"]!!.a[0].o["text"]!!.s)
        assertEquals("{}", output[1].o["arguments"]!!.s)
    }

    @Test fun aLogCutHalfwayThroughAnEventStillAssembles() {
        val raw = """{"object":"chat.completion.chunk","choices":[{"index":0,"delta":{"content":"你好"}}]}""" + "\n" + """{"object":"chat.completion.ch"""
        val r = Json.parseToJsonElement(StreamedResponse.assemble(raw)!!).jsonObject
        assertEquals("你好", r["choices"]!!.a.single().o["message"]!!.o["content"]!!.s)
    }

    @Test fun whatIsNotAStreamIsLeftAlone() {
        assertNull("plain text", StreamedResponse.assemble("502 Bad Gateway\nupstream down\n"))
        assertNull("nothing", StreamedResponse.assemble(""))
        val body = Json.parseToJsonElement(StreamedResponse.assemble("""{"error":{"message":"坏了"}}""" + "\n")!!).jsonObject
        assertEquals("坏了", body["error"]!!.o["message"]!!.s)
        val spread = StreamedResponse.assemble("{\n  \"choices\": [],\n  \"id\": \"x\"\n}\n")!!
        assertEquals("x", Json.parseToJsonElement(spread).jsonObject["id"]!!.s)
    }
}
