package com.simpletavern.core.llm

import com.simpletavern.core.model.LlmProtocol
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Never infer permission to replay hidden text from a model name or an arbitrary proxy URL. */
fun isDeepSeekChatEndpoint(baseUrl: String): Boolean {
    val url = baseUrl.trim().toHttpUrlOrNull() ?: return false
    return url.isHttps && url.host == "api.deepseek.com" && url.port == 443 &&
        url.username.isEmpty() && url.password.isEmpty()
}

fun ProviderConfig.requiresToolReasoning(toolsJson: String?): Boolean =
    protocol == LlmProtocol.OPENAI_COMPATIBLE && !toolsJson.isNullOrBlank() &&
        toolsJson.any { it == '{' } && isDeepSeekChatEndpoint(baseUrl)
