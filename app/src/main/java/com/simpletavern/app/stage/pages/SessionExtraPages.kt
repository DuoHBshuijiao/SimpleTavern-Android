package com.simpletavern.app.stage.pages

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.Ledger
import com.simpletavern.app.stage.ledger.LedgerButton
import com.simpletavern.app.stage.ledger.LedgerButtons
import com.simpletavern.app.stage.ledger.LedgerConfirm
import com.simpletavern.app.stage.ledger.LedgerField
import com.simpletavern.app.stage.ledger.LedgerNote
import com.simpletavern.app.stage.ledger.LedgerPage
import com.simpletavern.app.stage.ledger.LedgerRow
import com.simpletavern.app.stage.ledger.LedgerSection
import com.simpletavern.core.api.AttachmentCleanReport
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.UsageFilter
import com.simpletavern.core.model.UsageSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * This session's own system prompt (feature S32) and where its context starts (feature S23): the card a long press
 * made the start, and how many messages before it to keep.
 */
@Composable
fun SessionContextPage(core: SimpleTavernCore, chatId: String, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var loaded by remember { mutableStateOf(false) }
    var on by remember { mutableStateOf(true) }
    var mode by remember { mutableStateOf("append") }
    var prompt by remember { mutableStateOf("") }
    var anchor by remember { mutableStateOf<String?>(null) }
    var anchorText by remember { mutableStateOf("") }
    var keep by remember { mutableStateOf("") }
    var budget by remember { mutableStateOf<Int?>(null) }
    var saved by remember { mutableStateOf(listOf<Any?>()) }
    var line by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    fun state() = listOf(on, mode, prompt, anchor, keep, budget)
    LaunchedEffect(chatId) {
        runCatching {
            withContext(Dispatchers.IO) {
                val o = core.getChat(chatId).overrides
                on = o.sessionSystemPromptEnabled
                mode = o.sessionSystemPromptMode
                prompt = o.prompt.orEmpty()
                anchor = o.contextStartMessageId
                keep = o.contextStartKeepBeforeMessages?.takeIf { it > 0 }?.toString().orEmpty()
                budget = SessionPromptWords.budgetOf(o.paramsJson)
                anchorText = o.contextStartMessageId?.let { id ->
                    runCatching { core.getMessageNode(id) }.recoverCatching { core.getMessageNodeForCandidate(id) }.getOrNull()?.selected?.content
                }.orEmpty().trim().replace(Regex("\\s+"), " ").take(60)
            }
        }.onSuccess { saved = state(); loaded = true }.onFailure { line = DataWords.readable(it) to true }
    }
    fun save() = scope.launch {
        runCatching {
            withContext(Dispatchers.IO) {
                val chat = core.getChat(chatId)
                core.saveChat(chat.copy(overrides = chat.overrides.copy(
                    prompt = prompt.ifBlank { null }, sessionSystemPromptMode = mode, sessionSystemPromptEnabled = on,
                    contextStartMessageId = anchor, contextStartKeepBeforeMessages = keep.toIntOrNull()?.takeIf { it > 0 && anchor != null },
                    paramsJson = SessionPromptWords.withBudget(chat.overrides.paramsJson, budget),
                )))
            }
        }.onSuccess { saved = state(); line = "存好了。" to false }.onFailure { line = DataWords.readable(it) to true }
    }
    LedgerPage("系统提示和上下文", "只管这一局", onClose) {
        line?.let { (t, bad) -> BasicText(t, style = if (bad) Ledger.error else Ledger.note, modifier = Modifier.padding(top = 6.dp)) }
        if (!loaded) { LedgerNote("正在读…"); return@LedgerPage }
        LedgerSection("这一局的系统提示")
        LedgerRow((if (on) "开" else "关") + " · 用这段提示", "关着时文字留着，只是不发", picked = on) { on = !on }
        for ((key, words) in SessionPromptWords.modes) {
            LedgerRow(words.first, words.second, picked = mode == key) { mode = key }
        }
        LedgerField("提示内容", prompt, { prompt = it }, hint = "比如：这一局用第一人称写")
        LedgerSection("上下文总长")
        LedgerButtons {
            LedgerButton(if (budget == null) "【跟随预设】" else "跟随预设") { budget = null }
            for ((size, label) in SessionPromptWords.budgets) LedgerButton(if (budget == size) "【$label】" else label) { budget = size }
        }
        budget?.takeIf { b -> SessionPromptWords.budgets.none { it.first == b } }?.let { LedgerNote("现在是 $it token。") }
        LedgerNote("连提示词一起的 token 上限，超过时从最早的消息开始不发。")
        LedgerSection("上下文起点")
        if (anchor == null) LedgerNote("没设起点，所有消息都发给模型。想从某张牌算起：在牌上长按，选「从这张起算上下文」。")
        else {
            LedgerRow("从这张牌起", anchorText.ifEmpty { "（没有正文）" })
            LedgerField("向前再保留几条", keep, { v -> keep = v.filter(Char::isDigit).take(4) }, hint = "不填就是 0", singleLine = true)
            LedgerNote("更早的消息留在牌堆里，只是不发给模型。")
            LedgerButtons { LedgerButton("取消起点") { anchor = null; keep = "" } }
        }
        LedgerButtons { LedgerButton("保存", enabled = saved != state()) { save() } }
    }
}

object SessionPromptWords {
    val budgets = listOf(128_000 to "128K", 256_000 to "256K", 512_000 to "512K", 1_000_000 to "1M")

    /** The session's own context_size in its parameters; null leaves it to the preset. */
    fun budgetOf(params: String?): Int? = runCatching { JSONObject(params ?: "{}").takeIf { it.has("context_size") }?.getInt("context_size") }.getOrNull()

    fun withBudget(params: String?, budget: Int?): String? {
        val p = runCatching { JSONObject(params ?: "{}") }.getOrDefault(JSONObject())
        if (budget == null) p.remove("context_size") else p.put("context_size", budget)
        return if (p.length() == 0) null else p.toString()
    }

    /** The backend's three modes, in the words the page uses. */
    val modes = listOf(
        "append" to ("加在原有提示后面" to "全局提示和角色设定都还在"),
        "override_global" to ("替换全局提示" to "角色设定还在"),
        "override" to ("全部替换" to "全局提示和角色设定都不发"),
    )
}

/** Tokens and money spent (feature G09): everywhere, or in one session. */
@Composable
fun UsagePage(core: SimpleTavernCore, chatId: String?, onClose: () -> Unit) {
    var range by remember { mutableStateOf(UsageWords.ranges.first().first) }
    var summary by remember { mutableStateOf<UsageSummary?>(null) }
    var line by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(range) {
        summary = null
        runCatching { withContext(Dispatchers.IO) { core.usageSummary(UsageFilter(chatId = chatId, since = UsageWords.since(range))) } }
            .onSuccess { summary = it; line = null }.onFailure { line = DataWords.readable(it) }
    }
    LedgerPage("用量", if (chatId == null) "所有会话" else "这一局", onClose) {
        line?.let { BasicText(it, style = Ledger.error, modifier = Modifier.padding(top = 6.dp)) }
        LedgerButtons {
            for ((key, label) in UsageWords.ranges) LedgerButton(if (key == range) "【$label】" else label) { range = key }
        }
        val s = summary
        if (s == null) { if (line == null) LedgerNote("正在算…"); return@LedgerPage }
        LedgerRow("请求 ${s.eventCount} 次")
        LedgerRow("输入 ${s.reportedInputTokens} token", "缓存读 ${s.cacheReadInputTokens}，缓存写 ${s.cacheWriteInputTokens}")
        LedgerRow("输出 ${s.reportedOutputTokens} token")
        UsageWords.cacheRate(s)?.let { LedgerRow("缓存命中 $it", "缓存读占全部输入的比例") }
        if (s.searchEventCount > 0) LedgerRow("搜索 ${s.searchEventCount} 次")
        if (s.speechEventCount > 0) LedgerRow("语音 ${s.speechEventCount} 次", "${s.speechInputCharacters} 字")
        LedgerSection("费用")
        if (s.costsByCurrency.isEmpty()) LedgerNote("算不出费用：模型预设里没有价格，供应商也没报。")
        s.costsByCurrency.forEach { c ->
            LedgerRow("${c.totalKnownAmount} ${c.currency}", "供应商报告 ${c.providerAmount}，按价格估算 ${c.estimatedOnlyAmount}")
        }
        val unknown = maxOf(s.unknownInputCount, s.unknownOutputCount)
        if (unknown > 0) LedgerNote("有 $unknown 次供应商没报用量，没算在里面。")
    }
}

object UsageWords {
    /** The share of all input read from the cache; null with no input to speak of. */
    fun cacheRate(s: UsageSummary): String? {
        val all = s.fullInputTokens.toBigDecimalOrNull()?.takeIf { it.signum() > 0 } ?: return null
        val read = s.cacheReadInputTokens.toBigDecimalOrNull() ?: return null
        return "%.1f%%".format(read.toDouble() / all.toDouble() * 100)
    }

    val ranges = listOf("today" to "今天", "7" to "7 天", "30" to "30 天", "all" to "全部")

    fun since(range: String, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String? = when (range) {
        "all" -> null
        "today" -> LocalDate.ofInstant(now, zone).atStartOfDay(zone).toInstant().toString()
        else -> now.minus(range.toLong(), ChronoUnit.DAYS).toString()
    }
}

/** Removes attachment files nothing uses any more (feature I13). */
@Composable
fun AttachmentCleanPage(core: SimpleTavernCore, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var everything by remember { mutableStateOf(false) }
    var found by remember { mutableStateOf<AttachmentCleanReport?>(null) }
    var asking by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var line by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var reloads by remember { mutableIntStateOf(0) }
    LaunchedEffect(everything, reloads) {
        found = null
        runCatching { withContext(Dispatchers.IO) { core.findUnusedAttachments(everything) } }
            .onSuccess { found = it }.onFailure { line = DataWords.readable(it) to true }
    }
    LedgerPage("清理附件", "只清没人用的文件", onClose) {
        line?.let { (t, bad) -> BasicText(t, style = if (bad) Ledger.error else Ledger.note, modifier = Modifier.padding(top = 6.dp)) }
        LedgerNote("消息、头像、语音还在用的文件不会动。一天内存进来的也不动，它们可能正等着发出去。清掉的文件不再出现在「用过的…」里。")
        LedgerRow("只算会话附件", "主要是删掉的会话留下的文件", picked = !everything) { everything = false; asking = false }
        LedgerRow("全部", "也算上不属于哪一局的文件，比如导出的文件、试听语音", picked = everything) { everything = true; asking = false }
        LedgerSection("查到的")
        val f = found
        when {
            f == null -> LedgerNote("正在查，文件多时要一会儿…")
            f.files == 0 -> LedgerNote("没有可以清的文件。")
            asking -> LedgerConfirm("删掉这 ${f.files} 个文件？删了找不回来，备份里的除外。", yes = "删掉",
                onYes = {
                    asking = false
                    busy = true
                    scope.launch {
                        runCatching { withContext(Dispatchers.IO) { core.cleanUnusedAttachments(everything) } }
                            .onSuccess { r -> line = "清掉了 ${r.files} 个文件，腾出 ${DataWords.size(r.bytes)}。" to false }
                            .onFailure { line = DataWords.readable(it) to true }
                        busy = false
                        reloads++
                    }
                }, onNo = { asking = false })
            else -> {
                LedgerRow("${f.files} 个文件", "占 ${DataWords.size(f.bytes)}")
                LedgerButtons { LedgerButton("清理", danger = true, enabled = !busy) { asking = true } }
            }
        }
    }
}
