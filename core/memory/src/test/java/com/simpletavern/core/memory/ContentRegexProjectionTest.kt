package com.simpletavern.core.memory

import com.simpletavern.core.data.Jsonx
import com.simpletavern.core.model.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ContentRegexProjectionTest {
    private val change = ContentRegexRule("rewrite", pattern = "cat", action = "replace", replacement = "dog",
        applyToReasoning = true)
    private val visual = change.copy(id = "visual", pattern = "dog", replacement = "fox", visualOnly = true, order = 1)
    private val candidate = MessageCandidate("one", ChatRole.assistant, "cat", "cat", createdAt = "now")
    private fun projector(vararg rules: ContentRegexRule) = RegexProjector(ContentRegexService.Rules(rules.toList(), 2))

    @Test fun displayIsIndependentOfRequestCutoffOpeningAndStreamStatus() = runBlocking {
        val p = projector(change, visual)
        assertEquals(2, p.maxDepth)
        assertTrue(p.active)
        val shown = p.display(candidate)
        assertEquals("cat", shown.content)
        assertEquals("cat", shown.reasoningContent)
        assertEquals("fox", shown.displayContent)
        assertEquals("fox", shown.displayReasoningContent)
        assertEquals(shown, p.project(candidate, true, 1))
        assertEquals(shown, p.project(candidate, false, 3))
        assertEquals("dog", p.project(candidate, false, 2).content)
        val user = candidate.copy(role = ChatRole.user)
        assertEquals("dog", p.project(user, true, 1).content)
        assertEquals("cat", p.project(user, true, 1).reasoningContent)
        listOf("running", "failed", "stopped").forEach { status ->
            val partial = candidate.copy(generationMetadataJson = Jsonx.encode(GenerationMetadata(requestId = "r", status = status)))
            assertFalse(p.eligible(partial))
            assertEquals(shown, p.project(partial, false, 1))
        }
        val tool = candidate.copy(role = ChatRole.tool)
        assertFalse(p.eligible(tool))
        assertEquals("cat", p.display(tool).displayContent)
        val all = projector(change.copy(scanAllHistory = true))
        assertEquals(Int.MAX_VALUE, all.maxDepth)
        assertEquals("dog", all.project(candidate, false, 5_000).content)
        assertNotEquals(all.signature, p.signature)
        assertEquals(p.signature, projector(change, visual).signature)
        assertFalse(projector(change.copy(action = "extract")).active)
    }

    @Test fun importedBodyAndReasoningAreComparedIndependentlyBeforeReapplyingKotlin() = runBlocking {
        val p = projector(change.copy(engine = "kotlin", pattern = "cat", replacement = "cat!"),
            visual.copy(engine = "kotlin", pattern = "cat", replacement = "dog"))
        val imported = candidate.copy(extraJson = """{"rikkaRegexProcessed":true,"parts":[
            {"type":"text","text":"cat"},{"type":"reasoning","reasoning":"cat"}]}""")
        val initial = p.project(imported, false, 1)
        assertEquals("cat", initial.content)
        assertEquals("cat", initial.reasoningContent)
        assertEquals("dog", initial.displayReasoningContent)
        assertEquals("dog", initial.displayContent)
        val edited = p.project(imported.copy(reasoningContent = "my cat"), false, 1)
        assertEquals("cat", edited.content)
        assertEquals("my cat!", edited.reasoningContent)
        assertEquals("my dog!", edited.displayReasoningContent)
        val bodyOnly = p.project(imported.copy(content = "my cat"), false, 1)
        assertEquals("my cat!", bodyOnly.content)
        assertEquals("cat", bodyOnly.reasoningContent)
    }

    @Test fun toolReasoningEditDropsReplayOnlyForChangedRequest() = runBlocking {
        val native = ProviderTurn(LlmProtocol.GEMINI_GENERATE_CONTENT, "fixture", """[{"thought":true,"text":"cat"}]""")
        val metadata = Jsonx.encode(GenerationMetadata(requestId = "r", status = "awaiting_tools", providerTurn = native))
        val pending = candidate.copy(content = "", toolCallsJson = """[{"id":"call"}]""", generationMetadataJson = metadata)
        val p = projector(change)
        assertTrue(p.eligible(pending))
        val sent = p.request(pending, false, 1)
        assertEquals("", sent.content)
        assertEquals("dog", sent.reasoningContent)
        assertEquals(pending.toolCallsJson, sent.toolCallsJson)
        assertNull(sent.historyContext().providerTurn)
        assertEquals("awaiting_tools", Jsonx.decode<GenerationMetadata>(sent.generationMetadataJson!!).status)
        assertEquals(native, pending.historyContext().providerTurn)
        assertSame(pending, p.request(pending, false, 3))
        assertSame(pending, projector(change.copy(visualOnly = true)).request(pending, false, 1))
        assertSame(pending, projector(change.copy(pattern = "none")).request(pending, false, 1))
    }
}
