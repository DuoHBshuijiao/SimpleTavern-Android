package com.simpletavern.core.api

import com.simpletavern.core.model.LlmProtocol
import com.simpletavern.core.model.StError
import com.simpletavern.core.model.WebSearchOptions

/** Immutable display data, with no credentials, headers, URLs or source configuration JSON. */
class WebSearchPreview internal constructor(
    val chatId: String, val characterId: String?, val assistantId: String?,
    val protocol: LlmProtocol?, val model: String?, val mode: String, val provider: String?,
    val available: Boolean, val reason: String?, val presetSource: String? = null,
    val presetSearchEnabled: Boolean = true, val presetFetchEnabled: Boolean = true,
    val searchEnabled: Boolean = false, val fetchEnabled: Boolean = false,
    val canSearch: Boolean = false, val canFetch: Boolean = false,
    val canNative: Boolean = false, val canIndependent: Boolean = false,
    val viaGateway: Boolean = false, val modelHost: String? = null,
    internal val options: WebSearchOptions, internal val fingerprint: String = "",
) {
    internal fun checkRoute(request: WebSearchOptions) {
        val confirmed = request.confirmedRoutes
        if (confirmed != null && (!available || confirmed[characterId.orEmpty()] != fingerprint))
            throw StError.Conflict("联网搜索的会话、成员、模型或服务已变化，请重新确认")
        if (!available) throw StError.Validation(reason ?: "联网搜索不可用")
    }
}

/** Bind one explicit confirmation to the displayed routes. No selector is inferred from the first speaker's provider. */
fun confirmedWebSearch(previews: List<WebSearchPreview>): WebSearchOptions {
    val first = previews.firstOrNull() ?: throw StError.Validation("请选择参与联网搜索的成员")
    val routes = linkedMapOf<String, String>()
    for (row in previews) {
        if (!row.options.enabled || !row.available || row.fingerprint.isBlank())
            throw StError.Validation(row.reason ?: "联网搜索不可用")
        if (row.chatId != first.chatId || row.options != first.options ||
            routes.put(row.characterId.orEmpty(), row.fingerprint) != null)
            throw StError.Validation("联网搜索预览与当前会话或选项不一致，请重新确认")
    }
    return first.options.copy(confirmedRoutes = routes.toMap())
}
