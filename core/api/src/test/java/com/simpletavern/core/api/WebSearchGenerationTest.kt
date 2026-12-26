package com.simpletavern.core.api

import android.app.Application
import com.simpletavern.core.llm.ProviderConfig
import com.simpletavern.core.model.*
import com.simpletavern.core.tools.WebSearchService
import com.simpletavern.testing.fakes.FakeLlmServer
import kotlinx.coroutines.delay
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
class WebSearchGenerationTest : WebSearchFixture() {
    private suspend fun await(task: TaskSnapshot, success: Boolean = true): TaskSnapshot {
        while (!core.getTask(task.id).status.isTerminal) delay(5)
        return core.getTask(task.id).also {
            assertEquals(it.errorMessage, if (success) TaskStatus.SUCCEEDED else TaskStatus.FAILED, it.status)
        }
    }

    private fun requestSearch() {
        fake.enqueueStream(
            """{"choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"sc1","type":"function","function":{"name":"web_search","arguments":"{\"query\":\"指定问题\"}"}}]}}]}""",
            """{"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}""", "[DONE]")
    }

    private fun geminiDone() = fake.enqueueStream(
        """{"candidates":[{"content":{"role":"model","parts":[{"text":"测试回复"}]},"finishReason":"STOP"}]}""")

    @Test fun offDoesNotExposeToolsAndIndependentSendsOnlyTheRequestedQueryWhenInvoked() = scenario {
        val chat = chat("chat")
        val confirmed = confirm(chat, independent)
        await(core.startGeneration(chat.id, "关闭时的内容"))
        assertFalse(fake.requests.single().body.has("tools"))
        await(core.startGeneration(chat.id, "只提供工具", webSearch = confirmed))
        val tools = fake.requests.last().body.getJSONArray("tools")
        assertEquals(1, tools.length())
        assertEquals("web_search", tools.getJSONObject(0).getJSONObject("function").getString("name"))
        assertTrue(searches.isEmpty())
        requestSearch()
        await(core.startGeneration(chat.id, "不应转交这条原文", webSearch = confirmed))
        assertEquals(4, fake.requests.size)
        val sent = searches.single()
        assertTrue(sent.startsWith("https://api.tavily.com/search"))
        assertTrue("指定问题" in sent)
        assertFalse("不应转交这条原文" in sent || "只提供工具" in sent)
        val messages = core.pageMessages(chat.id, 50, 0).mapNotNull { it.selected }
        val tool = messages.single { it.role == ChatRole.tool }
        assertEquals("sc1", tool.toolCallId)
        val result = JSONObject(tool.toolRecordJson!!)
        assertEquals("tavily", result.getString("provider"))
        assertEquals("https://example.invalid/one", result.getJSONArray("hits").getJSONObject(0).getString("url"))
        assertEquals("tavily", JSONObject(messages.last().generationMetadataJson!!).getString("webSearchProvider"))
        assertTrue("一条模拟结果" in fake.requests.last().body.toString())
        assertFalse(fake.requests.any { "local-secret-for-tests" in it.body.toString() })
        val reply = core.pageMessages(chat.id, 50, 0).last()
        await(core.startRegeneration(chat.id, reply.id, confirmed))
        assertTrue("web_search" in fake.requests.last().body.getJSONArray("tools").toString())
        assertEquals(1, searches.size)
    }

    @Test fun claudeOnlyReceivesTheRequestedNativeTool() = scenario {
        val chat = chat("a")
        for ((choice, expected) in listOf(enabled.copy(fetchEnabled = false) to "web_search",
            enabled.copy(searchEnabled = false) to "web_fetch")) {
            fake.enqueueStream(
                """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":"收到"}}""",
                """{"type":"content_block_stop","index":0}""",
                """{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""",
                """{"type":"message_stop"}""")
            await(core.startGeneration(chat.id, "测试工具权限", webSearch = confirm(chat, choice)))
            val tools = fake.requests.last().body.getJSONArray("tools")
            assertEquals(1, tools.length())
            assertEquals(expected, tools.getJSONObject(0).getString("name"))
        }
        assertEquals(2, fake.requests.size)
        assertTrue(searches.isEmpty())
    }

    @Test fun aQuotaErrorNeverTriggersAnotherCallOrAProviderSwitch() = scenario {
        val chat = chat("chat")
        val options = confirm(chat, independent)
        searchStatus = 429
        requestSearch()
        await(core.startGeneration(chat.id, "检索", webSearch = options), success = false)
        assertEquals(1, fake.requests.size)
        assertEquals(1, searches.size)
        assertTrue(searches.single().startsWith("https://api.tavily.com/search"))
        searchStatus = 200
        await(core.startGeneration(chat.id, "由用户再次请求", webSearch = options))
        assertEquals(1, searches.size)
    }

    @Test fun groupMembersReceiveOnlyTheirOwnToolsAndGeminiOverrideCanReplaceNativeOnTheWire() = scenario {
        val group = chat("g", "chat")
        val options = GroupGenerationOptions(respectProbability = false)
        val mixed = confirm(group, enabled)
        geminiDone()
        await(core.startGroupGeneration(group.id, "甲和乙", options, mixed))
        assertEquals(2, fake.requests.size)
        val first = fake.requests[0].body.getJSONArray("tools").toString()
        val second = fake.requests[1].body.getJSONArray("tools").toString()
        assertTrue("google_search" in first && "web_search" !in first)
        assertTrue("google_search" !in second && "web_search" in second)
        val external = confirm(group, enabled.copy(geminiSearch = "independent"))
        geminiDone()
        await(core.startGroupGeneration(group.id, "下一轮", options, external))
        for (request in fake.requests.takeLast(2)) {
            val tools = request.body.getJSONArray("tools").toString()
            assertTrue("google_search" !in tools && "web_search" in tools)
        }
        assertTrue(searches.isEmpty())
    }

    @Test fun disabledRequestNeverAuthorizesInjectedToolAndChangedCacheSelectionInvalidatesConsent() = scenario {
        val chat = chat("chat")
        val injected = ProviderConfig("chat", LlmProtocol.OPENAI_COMPATIBLE, fake.baseUrl, FakeLlmServer.KEY,
            "fake-fast", toolsJson = "[${WebSearchService.TOOL}]")
        await(core.startGeneration(chat.id, "不要联网", injected), success = false)
        assertTrue(fake.requests.isEmpty() && searches.isEmpty())
        val gemini = chat("g")
        val options = confirm(gemini, independent)
        val owner = GeminiCacheOwner(gemini.id, null, null, "g", "gemini-2.5-flash", fake.baseUrl, null, "g")
        val provider = ProviderConfig("g", LlmProtocol.GEMINI_GENERATE_CONTENT, fake.baseUrl, FakeLlmServer.KEY,
            owner.model, presetId = "g")
        assertEquals("tavily", resolver.forGeneration(gemini, provider, options).session?.provider)
        val changed = provider.copy(cachePlan = GeminiCachePlan(owner, selection = GeminiCacheGenerationSelection("another")))
        conflict { resolver.forGeneration(gemini, changed, options) }
        assertTrue(fake.requests.isEmpty() && searches.isEmpty())
    }
}
