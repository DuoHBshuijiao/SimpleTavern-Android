package com.simpletavern.core.llm

import com.simpletavern.core.model.LlmProtocol
import org.junit.Assert.*
import org.junit.Test

class ToolReasoningTest {
    private val provider = ProviderConfig("local", LlmProtocol.OPENAI_COMPATIBLE,
        "https://api.deepseek.com/v1", "", "deepseek-flash")
    private val tools = """[{"type":"function","function":{"name":"read_file"}}]"""

    @Test fun toolRequestsToTheOfficialChatEndpointKeepPriorReasoning() {
        assertTrue(provider.requiresToolReasoning(tools))
        assertTrue(provider.copy(model = "deepseek-v4-flash").requiresToolReasoning(tools))
        assertFalse(provider.requiresToolReasoning(null))
        assertFalse(provider.requiresToolReasoning("[ ]"))
        assertFalse(provider.copy(protocol = LlmProtocol.OPENAI_RESPONSES).requiresToolReasoning(tools))
    }

    @Test fun compatibilityNamesAndLookalikeHostsCannotOptInAGateway() {
        for (address in listOf("https://gateway.example/v1", "http://api.deepseek.com/",
            "https://api.deepseek.com.example/", "https://api.deepseek.com@other.example",
            "https://api.deepseek.com:8080/", "https://other.example/api.deepseek.com")) {
            assertFalse(provider.copy(baseUrl = address).requiresToolReasoning(tools))
        }
    }
}
