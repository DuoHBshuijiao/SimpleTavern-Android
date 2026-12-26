package com.simpletavern.app.stage.pages

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

private enum class ContextDiscard { CLOSE, RELOAD }

/** The cutoff buttons edit a draft. Only the footer writes to the chat. */
@Composable
fun SessionContextPage(core: SimpleTavernCore, chatId: String, onClose: () -> Unit) = key(chatId) {
    val scope = rememberCoroutineScope()
    var editor by remember { mutableStateOf<SessionContextEditor?>(null) }
    var draft by remember { mutableStateOf<SessionContextDraft?>(null) }
    var busy by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf<ContextDiscard?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reloads by remember { mutableIntStateOf(0) }
    // Both the pinned header and Back can retain the close callback across edits. Read the
    // latest draft when either invokes it, including after a clear or a reload.
    val dirty by remember { derivedStateOf { draft != editor?.original } }

    LaunchedEffect(reloads) {
        error = null
        try {
            val loaded = SessionContextEditor.read(core, chatId)
            editor = loaded
            draft = loaded.original
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = DataWords.readable(e)
        } finally {
            busy = false
        }
    }
    fun reload() {
        if (busy) return
        discard = null
        error = null
        editor = null
        draft = null
        busy = true
        reloads++
    }
    fun update(value: SessionContextDraft) {
        if (!busy) {
            error = null
            draft = value
        }
    }
    fun close() {
        if (busy) return
        when {
            discard != null -> discard = null
            dirty -> discard = ContextDiscard.CLOSE
            else -> onClose()
        }
    }

    LedgerPage("系统提示和上下文", if (dirty) "有未保存的更改" else "仅当前会话", ::close) {
        val page = editor
        val value = draft
        if (page == null || value == null) {
            val message = error
            if (message == null) LedgerNote("正在读取会话…") else {
                BasicText(message, style = Ledger.error)
                LedgerButtons { LedgerButton("重新载入", onClick = ::reload) }
            }
            return@LedgerPage
        }
        val pending = discard
        if (pending != null) {
            LedgerSection("放弃未保存的更改？")
            LedgerNote("系统提示、上下文起点和生成参数将保留上次保存的设置。")
            LedgerButtons {
                LedgerButton("继续编辑", selected = true) { discard = null }
                if (pending == ContextDiscard.RELOAD) LedgerButton("放弃并重新载入", danger = true, onClick = ::reload)
                else LedgerButton("放弃更改", danger = true, onClick = onClose)
            }
            return@LedgerPage
        }

        LedgerSection("上下文起点")
        val preview = page.preview(value)
        when {
            value.start == null -> LedgerNote("未设起点。也可以长按消息，选择「从这里开始上下文」。")
            preview == null -> BasicText("原起点已失效，请恢复完整上下文或重新选择起点。", style = Ledger.error)
            else -> LedgerRow("从这条消息起", preview, picked = true)
        }
        when {
            page.marker == null -> LedgerNote("此会话还没有已存记忆标记。完成一次记忆总结后即可使用。")
            page.markerText == null -> LedgerNote("记忆对应的消息已删除或切换了版本，请重新核对记忆。")
            page.marker == value.start -> LedgerNote("起点位于已存记忆处。")
            else -> LedgerRow("已存记忆处", page.markerText)
        }
        LedgerButtons {
            LedgerButton("从已存记忆处截断", enabled = !busy && page.markerText != null && value.start != page.marker) {
                update(page.fromMemory(value))
            }
            LedgerButton("恢复完整上下文", enabled = !busy && value.start != null) { update(value.copy(start = null)) }
        }
        LedgerField("向前保留（条）", value.keep, { text ->
            if (text.all { it in '0'..'9' }) update(value.copy(keep = text))
        }, hint = "不填就是 0", singleLine = true, numeric = true)
        if (!value.validKeep) BasicText("请输入 0 到 ${Int.MAX_VALUE} 之间的整数。", style = Ledger.error)
        LedgerNote("截断时会保留起点及其后的消息，也会带上指定条数的更早消息。恢复后保留这个数值。两项操作都不会删除聊天记录。")

        val validation = parameterErrors(value, page.temperatureCap)
        SessionParameters(page, value, validation, !busy, ::update)

        LedgerSection("当前会话的系统提示")
        LedgerRow((if (value.enabled) "开" else "关") + " · 用这段提示", "关闭时保留文字，发送时略过", picked = value.enabled) {
            update(value.copy(enabled = !value.enabled))
        }
        for ((mode, words) in SessionPromptWords.modes) {
            LedgerRow(words.first, words.second, picked = value.mode == mode) { update(value.copy(mode = mode)) }
        }
        LedgerField("提示内容", value.prompt, { update(value.copy(prompt = it)) }, hint = "例如，当前会话用第一人称写")
        error?.let { BasicText(it, style = Ledger.error, modifier = Modifier.padding(top = 10.dp)) }
        LedgerButtons {
            LedgerButton(if (busy) "保存中…" else "保存", enabled = dirty && value.validKeep && validation.isEmpty() && !busy, selected = true) {
                if (!busy) {
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            page.save(core, value)
                            onClose()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = DataWords.readable(e)
                        } finally {
                            busy = false
                        }
                    }
                }
            }
            LedgerButton("撤销更改", enabled = dirty && !busy) { update(page.original) }
            if (!dirty || error != null) LedgerButton("重新载入", enabled = !busy) {
                if (dirty) discard = ContextDiscard.RELOAD else reload()
            }
        }
    }
}

object SessionPromptWords {
    val budgets = listOf(128_000 to "128K", 256_000 to "256K", 512_000 to "512K", 1_000_000 to "1M")

    /** The session's own context_size in its parameters; null leaves it to the preset. */
    fun budgetOf(params: String?): Int? = runCatching {
        val values = JSONObject(params ?: "{}")
        val name = if (values.has("context_size")) "context_size" else "contextSize"
        if (!values.has(name)) null else if (values.isNull(name)) 0 else values.getInt(name)
    }.getOrNull()

    fun withBudget(params: String?, budget: Int?): String? {
        val p = runCatching { JSONObject(params ?: "{}") }.getOrDefault(JSONObject())
        p.remove("contextSize")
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
    var prices by remember { mutableStateOf(false) }
    LaunchedEffect(range) {
        summary = null
        runCatching { withContext(Dispatchers.IO) { core.usageSummary(UsageFilter(chatId = chatId, since = UsageWords.since(range))) } }
            .onSuccess { summary = it; line = null }.onFailure { line = DataWords.readable(it) }
    }
    if (prices) {
        PricingPage(core, chatId) { prices = false }
        return
    }
    LedgerPage("用量", if (chatId == null) "所有会话" else "当前会话", onClose) {
        line?.let { BasicText(it, style = Ledger.error, modifier = Modifier.padding(top = 6.dp)) }
        LedgerButtons {
            for ((key, label) in UsageWords.ranges) LedgerButton(if (key == range) "【$label】" else label) { range = key }
        }
        LedgerRow("模型价格", "自定义规则、参考目录和费用试算") { prices = true }
        val s = summary
        if (s == null) { if (line == null) LedgerNote("正在算…"); return@LedgerPage }
        LedgerRow("请求 ${s.eventCount} 次")
        LedgerRow("输入 ${s.reportedInputTokens} token", "缓存读 ${s.cacheReadInputTokens}，缓存写 ${s.cacheWriteInputTokens}")
        LedgerRow("输出 ${s.reportedOutputTokens} token")
        UsageWords.cacheRate(s)?.let { LedgerRow("缓存命中 $it", "缓存读占全部输入的比例") }
        if (s.searchEventCount > 0) LedgerRow("搜索 ${s.searchEventCount} 次")
        if (s.speechEventCount > 0) LedgerRow("语音 ${s.speechEventCount} 次", "${s.speechInputCharacters} 字")
        LedgerSection("费用")
        if (s.eventCount == 0L) LedgerNote("所选时段还没有用量记录。")
        else if (s.costsByCurrency.isEmpty()) LedgerNote("暂无可确认的费用。历史记录不会按新价格补算。")
        if (s.unknownCostCount > 0) LedgerNote("${s.unknownCostCount} 条费用未知，未计入合计。")
        s.costsByCurrency.forEach { c ->
            LedgerRow("${c.totalKnownAmount} ${c.currency}", "供应商报告 ${c.providerAmount}，按价格估算 ${c.estimatedOnlyAmount}")
        }
        if (s.unknownInputCount > 0 || s.unknownOutputCount > 0)
            LedgerNote("未提供输入数量 ${s.unknownInputCount} 次，未提供输出数量 ${s.unknownOutputCount} 次。")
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
        LedgerRow("全部", "也算上不属于哪个会话的文件，比如导出的文件、试听语音", picked = everything) { everything = true; asking = false }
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
