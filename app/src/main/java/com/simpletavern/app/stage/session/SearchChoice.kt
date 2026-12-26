package com.simpletavern.app.stage.session

import com.simpletavern.core.model.WebSearchOptions

/** A confirmed route remains tied to the open LiveSession, including retries and group turns. */
internal class SearchChoice(
    val chatId: String,
    val preference: WebSearchOptions,
    val confirmed: WebSearchOptions,
) {
    override fun toString() = "SearchChoice(<session>)"
}
