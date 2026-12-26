package com.simpletavern.app.stage.pages

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.stage.session.LiveSession
import com.simpletavern.app.stage.session.SearchChoice
import com.simpletavern.core.api.*
import com.simpletavern.core.model.*
import kotlinx.coroutines.*

private data class SearchMember(val title: String, val route: WebSearchPreview)
private class SearchSettings(val assistant: String?)

internal fun webProviderName(id: String?): String = when (id?.lowercase()) {
    "native", "google", "gemini", "gemini_generate_content" -> "Google 搜索"
    "openai", "openai_responses" -> "OpenAI"
    "anthropic", "anthropic_messages" -> "Claude"
    "deepseek" -> "DeepSeek"
    "tavily" -> "Tavily"
    "bocha" -> "博查"
    "brave" -> "Brave"
    else -> "未指定服务"
}

private suspend fun routes(core: SimpleTavernCore, id: String, options: WebSearchOptions): List<SearchMember> {
    val chat = core.getChat(id)
    if (!chat.isGroup) return listOf(SearchMember(chat.title, core.previewWebSearch(id, null, options)))
    return chat.memberIds.mapIndexed { index, actor ->
        val title = try { core.getCharacter(actor).name } catch (_: StError.NotFound) { "成员 ${index + 1}" }
        SearchMember(title, core.previewWebSearch(id, actor, options))
    }
}

private fun WebSearchPreview.serviceText(): String {
    val kind = when (mode) {
        "native" -> "原生"
        "independent" -> "第三方"
        else -> "未启用"
    }
    val capabilities = when {
        fetchEnabled && searchEnabled -> "搜索与读取网页"
        fetchEnabled -> "读取网页"
        searchEnabled -> "搜索"
        else -> null
    }
    return listOfNotNull(model, kind, capabilities.takeIf { available }).joinToString(" · ")
}

/** Preview is local. Only a confirmed route may be used, never a remembered toggle alone. */
@Composable
internal fun WebAccessPage(core: SimpleTavernCore, session: LiveSession, close: () -> Unit) {
    val active = session.searchChoice
    var options by remember(session) { mutableStateOf(active?.preference ?: WebSearchOptions(enabled = true)) }
    var configuring by remember { mutableStateOf<SearchSettings?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var members by remember(session) { mutableStateOf<List<SearchMember>?>(null) }
    var resolved by remember(options, revision) { mutableStateOf(false) }
    var problem by remember(options, revision) { mutableStateOf<String?>(null) }
    val generating by session.generating.collectAsState()
    val id = session.chatId
    val editor = configuring
    if (editor != null) {
        WebSearchSettingsPage(core, editor.assistant) {
            configuring = null
            revision++
        }
        return
    }
    LaunchedEffect(session, options, revision) {
        val preference = options
        try {
            val rows = withContext(Dispatchers.IO) { routes(core, id, preference) }
            if (rows.isEmpty()) problem = "请先添加群成员。" else {
                members = rows
                resolved = true
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { problem = "无法读取当前会话的联网方式，请核对模型和成员设置。" }
    }
    val rows = members.orEmpty()
    val group = rows.size > 1
    val ready = resolved && rows.isNotEmpty() && rows.all { it.route.available }
    val plan = remember(rows, ready) {
        if (!ready) null else try { confirmedWebSearch(rows.map { it.route }) } catch (_: StError) { null }
    }
    val hasNative = rows.any { it.route.canNative }
    val gemini = rows.any { it.route.protocol == LlmProtocol.GEMINI_GENERATE_CONTENT }
    val services = rows.map { it.route.assistantId }.distinct()
    val mixed = gemini && rows.any { it.route.protocol != LlmProtocol.GEMINI_GENERATE_CONTENT }
    val current = active != null
    val changed = active != null && active.preference == options && resolved &&
        active.confirmed.confirmedRoutes != plan?.confirmedRoutes
    val subtitle = when {
        changed -> "联网设置已变化"
        current -> "本次会话已开启"
        else -> "本次会话已关闭"
    }
    LedgerPage("联网搜索", subtitle, close) {
        if (current) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                LedgerNote(if (changed) "原确认已失效，请核对服务后重新确认。" else "关闭后，下次发送不再提供联网工具。",
                    Modifier.weight(1f))
                LedgerButton("关闭联网", enabled = !generating) { if (session.chooseSearch(null)) close() }
            }
        }
        if (generating) LedgerNote("正在回复，结束后可更改联网设置。")
        if (problem != null) {
            BasicText(problem.orEmpty(), style = Ledger.error)
            LedgerButton("重新读取") { revision++ }
        }
        if (rows.isEmpty()) {
            if (problem == null) LedgerNote("正在核对模型与来源…")
            return@LedgerPage
        }
        if (gemini || hasNative || options.source != null) {
            LedgerSection("搜索来源")
            LedgerButtons {
                LedgerButton("跟随默认", selected = options.source == null && options.geminiSearch == null) {
                    options = WebSearchOptions(enabled = true)
                }
                if (gemini) {
                    LedgerButton("Google 搜索", selected = options.geminiSearch == "native") {
                        options = WebSearchOptions(enabled = true, geminiSearch = "native")
                    }
                    LedgerButton("第三方", selected = options.geminiSearch == "independent") {
                        options = WebSearchOptions(enabled = true, geminiSearch = "independent")
                    }
                } else {
                    LedgerButton("原生", selected = options.source == "native") {
                        options = WebSearchOptions(enabled = true, source = "native")
                    }
                }
                if (!gemini || mixed) LedgerButton(if (group) "全部用第三方" else "第三方",
                    selected = options.source == "independent") {
                    options = WebSearchOptions(enabled = true, source = "independent")
                }
            }
            if (mixed) LedgerNote("Google 搜索和第三方选项只调整 Gemini 成员，其余成员沿用各自的默认设置。")
        }
        if (!resolved) {
            if (problem == null) LedgerNote("正在核对来源…")
            return@LedgerPage
        }
        if (rows.any { it.route.canFetch && it.route.mode == "native" }) {
            LedgerSection("联网范围")
            LedgerButtons {
                LedgerButton("搜索", selected = options.searchEnabled && !options.fetchEnabled) {
                    options = options.copy(searchEnabled = true, fetchEnabled = false)
                }
                LedgerButton("读取网页", selected = !options.searchEnabled) {
                    options = options.copy(searchEnabled = false, fetchEnabled = true)
                }
                LedgerButton("两者", selected = options.searchEnabled && options.fetchEnabled) {
                    options = options.copy(searchEnabled = true, fetchEnabled = true)
                }
            }
        }
        LedgerSection(if (group) "各成员使用的服务" else "使用的服务")
        rows.forEach { (title, item) ->
            val label = listOfNotNull(title.takeIf { group }, webProviderName(item.provider)).joinToString(" · ")
            LedgerRow(label, item.serviceText())
            if (item.viaGateway) LedgerNote("请求由 ${item.modelHost ?: "当前网关"} 转发，实际联网能力由网关决定。")
            item.reason?.let { BasicText(it, Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                style = if (item.available) Ledger.note else Ledger.error) }
        }
        services.forEach { assistant ->
            val owner = rows.first { it.route.assistantId == assistant }
            val suffix = if (services.size == 1) "" else " · ${owner.title}"
            LedgerButton("配置搜索服务$suffix", enabled = !generating) { configuring = SearchSettings(assistant) }
        }
        if (plan == null) {
            LedgerNote("请先处理上面的提示。搜索失败时不会自动改用另一家服务。")
        } else {
            LedgerSection("发送前确认")
            LedgerNote("每次发送、重试和重新生成都会允许模型按需联网。搜索词和网页地址可能包含会话内容，服务商可能收费。")
            if (rows.any { it.route.mode == "independent" })
                LedgerNote("第三方服务接收模型提交的搜索词。实际查询取决于模型是否调用搜索工具。")
            LedgerNote("仅在本次打开的会话中生效，离开后自动关闭。更换服务需重新确认。")
            val action = when { changed -> "重新确认"; current -> "确认更改"; else -> "开启联网" }
            LedgerButton(action, selected = true, enabled = !generating) {
                if (session.chooseSearch(SearchChoice(id, options, plan))) close()
                else problem = "会话正在变化，请稍后重试。"
            }
        }
    }
}
