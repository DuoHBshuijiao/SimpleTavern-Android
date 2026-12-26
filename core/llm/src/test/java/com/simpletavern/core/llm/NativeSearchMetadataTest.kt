package com.simpletavern.core.llm

import com.simpletavern.core.model.NativeSearchTrace
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class NativeSearchMetadataTest {
    private val secrets = listOf("sample-secret", "sample-secret-more")
    private fun obj(raw: String) = Json.parseToJsonElement(raw).jsonObject
    private fun NativeSearchTrace.entries() = Json.parseToJsonElement(metadataJson).jsonArray

    @Test fun groundingKeepsFrameLocalOffsetsEvenWhenInvalidWebLinksAreRemoved() {
        fun frame(name: String) = obj("""{
          "webSearchQueries":["sample-secret-more $name"],
          "groundingChunks":[{"web":{"uri":"javascript:alert(1)"}},{"web":{"title":"$name","uri":"https://example.org/$name"}},
              {"web":{"uri":"https://user:password@example.org"}},{"web":{"uri":"https://example.org/?key=sample-secret"}}],
          "groundingSupports":[{"segment":{"startIndex":0,"endIndex":6,"text":"说明"},"groundingChunkIndices":[0,1,3,7]}],
          "searchEntryPoint":{"renderedContent":"do-not-render"},"untrusted":"sample-secret"}""")
        val trace = NativeSearchMetadata.gemini(listOf(frame("one"), frame("one"), frame("two")), secrets)!!
        assertEquals("gemini_generate_content", trace.provider)
        assertEquals(2, trace.entries().size)
        for ((index, entry) in trace.entries().withIndex()) {
            val chunks = entry.jsonObject.getValue("groundingChunks").jsonArray
            assertTrue(chunks[0].jsonObject.isEmpty())
            assertEquals(listOf("one", "two")[index], chunks[1].jsonObject.getValue("web").jsonObject.getValue("title").jsonPrimitive.content)
            val support = entry.jsonObject.getValue("groundingSupports").jsonArray.single().jsonObject
            assertEquals("[1]", support.getValue("groundingChunkIndices").toString())
            assertEquals(6, support.getValue("segment").jsonObject.getValue("endIndex").jsonPrimitive.int)
        }
        for (bad in listOf("javascript:", "password", "sample-secret", "do-not-render", "untrusted"))
            assertFalse(bad in trace.metadataJson)
        assertTrue("<redacted> one" in trace.metadataJson)
    }

    @Test fun missingAndMalformedOptionalFieldsProduceNoFakeSources() {
        assertNull(NativeSearchMetadata.gemini(listOf(obj("""{"searchEntryPoint":{"renderedContent":"html"}}"""),
            obj("""{"groundingSupports":[{}],"groundingChunks":[null,{},{"web":{"uri":5}}],"webSearchQueries":{}}""")), secrets))
        assertNull(NativeSearchMetadata.responses(JsonArray(listOf(
            obj("""{"type":"message","content":[{"annotations":[{"type":"file_citation","filename":"file"}]}]}"""))), secrets))
        assertNull(NativeSearchMetadata.anthropic(JsonArray(listOf(
            obj("""{"type":"text","citations":[{"type":"char_location","document_title":"file"}]}"""))), secrets))
    }

    @Test fun hugeMixedLanguageSourcesStayBoundedAndTruncationPreservesWholeLinks() {
        val input = NativeSearchMetadata.Grounding(secrets)
        repeat(340) { n ->
            input.add(obj("""{"webSearchQueries":["问题 $n"],
                "groundingChunks":[{"web":{"uri":"https://example.org/$n","title":"${"词".repeat(511)}🌸sample-secret"}}]}"""))
        }
        val trace = input.finish()!!
        assertTrue(trace.truncated)
        assertTrue(trace.metadataJson.toByteArray().size <= 131_072)
        assertTrue(trace.entries().isNotEmpty())
        assertFalse("sample-secret" in trace.metadataJson)
        val first = trace.entries().first().jsonObject.getValue("groundingChunks").jsonArray.first().jsonObject.getValue("web").jsonObject
        assertEquals("https://example.org/0", first.getValue("uri").jsonPrimitive.content)
        assertEquals("词".repeat(511), first.getValue("title").jsonPrimitive.content)
    }

    @Test fun fetchedDocumentsAndSignedToolBodiesNeverEnterTheSourceProjection() {
        val trace = NativeSearchMetadata.anthropic(Json.parseToJsonElement("""[
            {"type":"server_tool_use","name":"web_fetch","id":"fetch","input":{"url":"https://example.org","private":"remove"}},
            {"type":"web_fetch_tool_result","tool_use_id":"fetch","content":{"type":"web_fetch_result","url":"https://example.org",
                "content":{"type":"document","title":"参考","source":{"type":"base64","data":"private-data"}}}},
            {"type":"text","text":"answer","citations":[{"type":"web_search_result_location","url":"https://example.org",
                "title":"参考","cited_text":"quote sample-secret","encrypted_index":"private-index"}]}]""").jsonArray, secrets)!!
        assertTrue("参考" in trace.metadataJson && "quote <redacted>" in trace.metadataJson)
        assertFalse("private" in trace.metadataJson || "answer" in trace.metadataJson || "base64" in trace.metadataJson)
        assertEquals("fetch", trace.entries()[1].jsonObject.getValue("tool_use_id").jsonPrimitive.content)
    }

    @Test fun splitSupportFramesJoinOnlyWhenTheyHaveOnePossibleSourceSet() {
        fun chunk(id: String) = obj("""{"groundingChunks":[{"web":{"uri":"https://example.org/$id"}}]}""")
        val single = obj("""{"groundingSupports":[{"segment":{"text":"quoted"},"groundingChunkIndices":[0]}]}""")
        val item = NativeSearchMetadata.gemini(listOf(single, chunk("one")), secrets)!!.entries().single().jsonObject
        assertTrue("groundingChunks" in item && "groundingSupports" in item)
        val ambiguous = NativeSearchMetadata.gemini(listOf(chunk("one"), single, chunk("two")), secrets)!!
        assertFalse(ambiguous.entries().any { "groundingChunks" in it.jsonObject && "groundingSupports" in it.jsonObject })
        val clipped = NativeSearchMetadata.gemini(listOf(chunk("one"), single, chunk("x".repeat(4100))), secrets)!!
        assertTrue(clipped.truncated)
        assertFalse(clipped.entries().any { "groundingChunks" in it.jsonObject && "groundingSupports" in it.jsonObject })
    }

    @Test fun aHugeCitationArrayDoesNotDiscardTheEarlierValidSource() {
        val frame = buildJsonObject {
            put("groundingChunks", JsonArray(listOf(obj("""{"web":{"uri":"https://example.org/source"}}"""))))
            put("groundingSupports", JsonArray(List(128) {
                buildJsonObject { put("groundingChunkIndices", JsonArray(List(32) { JsonPrimitive(0) })) }
            }))
        }
        val trace = NativeSearchMetadata.gemini(listOf(frame), secrets)!!
        assertTrue(trace.truncated)
        assertTrue("https://example.org/source" in trace.metadataJson)
        assertTrue(trace.metadataJson.toByteArray().size <= 131_072)
    }

    @Test fun offsetsNeverSliceAcrossContentBlocksOrAmbiguousSurrogatePairs() {
        fun part(text: String, from: Int, through: Int) = obj("""{"type":"output_text","text":"$text",
            "annotations":[{"type":"url_citation","url":"https://example.org","start_index":$from,"end_index":$through}]}""")
        val blocks = JsonArray(listOf(part("前文", 0, 9), part("后文注释", 2, 4), part("前🌿后", 1, 2)))
        val trace = NativeSearchMetadata.responses(JsonArray(listOf(buildJsonObject {
            put("type", "message"); put("content", blocks)
        })), emptyList())!!
        val annotations = trace.entries().map { it.jsonObject.getValue("annotations").jsonArray.single().jsonObject }
        assertFalse("cited_text" in annotations[0])
        assertEquals("注释", annotations[1].getValue("cited_text").jsonPrimitive.content)
        assertFalse("cited_text" in annotations[2])
        assertEquals(2, annotations[2].getValue("end_index").jsonPrimitive.int)
    }
}
