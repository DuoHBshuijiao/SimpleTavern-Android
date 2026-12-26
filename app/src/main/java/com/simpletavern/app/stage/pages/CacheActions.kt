package com.simpletavern.app.stage.pages

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.ui.Glyph
import com.simpletavern.app.ui.Line
import com.simpletavern.core.api.*
import com.simpletavern.core.model.*
import kotlinx.coroutines.*
import java.time.Instant
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.platform.LocalFocusManager

@Composable
private fun CachePrompt(
    title: String, message: String, action: String, destructive: Boolean = false,
    cancel: () -> Unit, accept: () -> Unit,
) {
    Dialog(cancel, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.safeDrawingPadding().padding(18.dp).widthIn(max = 480.dp).fillMaxWidth()
            .clip(RoundedCornerShape(20.dp)).background(Ledger.paper)
            .verticalScroll(rememberScrollState()).padding(18.dp)) {
            BasicText(title, style = Ledger.title)
            BasicText(message, Modifier.padding(top = 10.dp), Ledger.body)
            LedgerButtons {
                LedgerButton(action, danger = destructive, selected = !destructive, onClick = accept)
                LedgerButton("取消", onClick = cancel)
            }
        }
    }
}

@Composable
private fun DurationFields(raw: String, update: (String) -> Unit) {
    val seconds = cacheTtl(raw)
    val focus = LocalFocusManager.current
    LedgerField("有效期（秒）", raw, update, "1 到 604800", numeric = true, singleLine = true)
    if (seconds == null) BasicText("请填写 1 到 604800 之间的整数。", style = Ledger.error)
    LedgerButtons {
        listOf(300L, 3600L, 86400L).forEach { value ->
            LedgerButton(cacheDuration(value), selected = seconds == value) {
                focus.clearFocus()
                update(value.toString())
            }
        }
    }
}

@Composable
private fun CacheActionPage(
    title: String, subtitle: String, c: CacheController, back: () -> Unit, content: @Composable ColumnScope.() -> Unit,
) {
    LedgerPage(title, subtitle, back, scrollContent = false) {
        CacheFeedback(c)
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 32.dp),
            content = content)
    }
}

@Composable
internal fun NewCachePage(c: CacheController, owner: GeminiCacheOwner, back: () -> Unit) {
    var seconds by rememberSaveable(owner.model) { mutableStateOf("3600") }
    var history by rememberSaveable { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    val ttl = cacheTtl(seconds)
    var preview by remember(history, ttl, revision) { mutableStateOf<GeminiCachePrefixPreview?>(null) }
    var problem by remember(history, ttl, revision) { mutableStateOf<String?>(null) }
    var confirm by remember(history, ttl, revision) { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    LaunchedEffect(history, ttl, revision) {
        if (ttl == null) return@LaunchedEffect
        delay(220)
        try {
            val result = withContext(Dispatchers.IO) { c.source.preview(c.member.id, history, ttl) }
            if (result.owner != owner) problem = "模型或连接已更改，请返回后重新打开。"
            else preview = result
        } catch (e: Exception) { problem = cacheProblem(e) }
    }
    CacheActionPage("新建缓存", owner.model, c, back) {
        LedgerSection("发送范围")
        LedgerNote("包含当前会话的系统提示和工具定义。预览只在本机计算。")
        LedgerRow("附带历史消息", if (history) "已包含较早的消息，保留最后一条或完整工具组" else "未包含 · 点按加入较早的会话内容",
            picked = history) { if (!c.working) { focus.clearFocus(); history = !history } }
        DurationFields(seconds) { if (!c.working) seconds = it }
        val value = preview
        if (ttl == null || c.working) return@CacheActionPage
        if (value == null) {
            if (problem == null) LedgerNote("正在计算前缀…")
            else {
                BasicText(problem.orEmpty(), style = Ledger.error)
                LedgerButton("重新预览") { revision++ }
            }
            return@CacheActionPage
        }
        LedgerSection("本机预览")
        LedgerRow("约 ${value.estimatedTokens} token", "系统提示 ${value.systemCharacters} 字 · 工具 ${value.toolCount} 个" +
            "\n历史消息 ${value.historyMessages} 条 · 附件 ${value.attachmentCount} 个")
        value.warning?.let { BasicText(it, style = if (value.canCreate) Ledger.note else Ledger.error) }
        if (history && value.availableHistoryMessages == 0) LedgerNote("当前没有可加入的历史消息。")
        if (!value.canCreate) return@CacheActionPage
        val quote = remember(value) {
            try { GeminiCachePricing.quote(value.pricing, owner, Instant.now().toString(), value.estimatedTokens.toLong(), ttl) }
            catch (_: StError) { null }
        }
        if (quote != null) CacheCostLines(quote) else LedgerNote("当前价格不可用。")
        LedgerNote("创建和存储可能收费。预估量不代表实际计费或缓存命中。")
        LedgerButtons {
            LedgerButton("创建缓存", selected = true, enabled = !c.working) { focus.clearFocus(); confirm = true }
            LedgerButton("重新预览", enabled = !c.working) { revision++ }
        }
        if (confirm) CachePrompt("发送到 Gemini？",
            "为「${c.member.name}」创建有效期为 ${cacheDuration(ttl)} 的云端缓存。\n\n" +
                "将发送 ${value.systemCharacters} 字系统提示、${value.toolCount} 个工具定义、${value.historyMessages} 条历史消息和 ${value.attachmentCount} 个附件。创建和存储可能产生费用。",
            "确认创建", cancel = { confirm = false }) {
                confirm = false
                preview = null
                problem = "本次确认已使用。再次创建前请核对资源并重新预览。"
                c.run(CacheCommand.Create(value))
            }
    }
}

@Composable
internal fun CloudCachePage(c: CacheController, owner: GeminiCacheOwner, back: () -> Unit) {
    val current = c.cloud
    val page = current?.listing
    val list = rememberLazyListState()
    LaunchedEffect(current?.taskId) { list.scrollToItem(0) }
    LedgerPage("云端列表", if (page == null) owner.model else "第 ${c.page} 页 · ${page.caches.size} 项",
        back, scrollContent = false) {
        CacheFeedback(c)
        LazyColumn(Modifier.fillMaxWidth().weight(1f), state = list, contentPadding = PaddingValues(bottom = 28.dp)) {
            item("query") {
                LedgerNote("查询当前服务账号下的缓存，可能包含其他模型和会话。每次最多读取 25 项。账户列表仅供查看。")
                LedgerButtons {
                    LedgerButton(if (page == null) "查询云端" else "从首页重新查询", selected = page == null, enabled = !c.working) {
                        c.run(CacheCommand.ListAccount(owner))
                    }
                }
                if (page?.caches?.isEmpty() == true) LedgerNote("本页没有缓存。")
            }
            items(page?.caches.orEmpty()) { metadata ->
                val tokens = metadata.totalTokenCount?.let { "$it token" } ?: "用量未知"
                LedgerRow(metadata.name.substringAfterLast('/'),
                    "${metadata.model.substringAfterLast('/')} · $tokens\n${cacheTime(metadata.expireTime)} 到期")
            }
            if (page?.hasNextPage == true) item("more") {
                LedgerButton("查询下一页", enabled = !c.working) { c.run(CacheCommand.ListAccount(owner, current.taskId)) }
            }
        }
    }
}

@Composable
internal fun CacheCleanupPage(c: CacheController, panel: CachePanel, back: () -> Unit) {
    val candidates = panel.inspection.entries.filter { it.state.status == "expired" && it.currentOwner }
    val allowed = candidates.filter { it.mutable && !it.selected }
    var selected by remember(panel) { mutableStateOf(emptySet<String>()) }
    var confirm by remember(panel) { mutableStateOf(false) }
    LedgerPage("清理已过期缓存", "已选 ${selected.size} / ${allowed.size}", back, scrollContent = false) {
        CacheFeedback(c)
        LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp),
            contentPadding = PaddingValues(bottom = 28.dp)) {
            item("choices") {
                LedgerNote("仅清理当前连接下已核对的过期资源。使用中或已选择的资源不参与。云端状态发生变化时停止。")
                LedgerButtons {
                    LedgerButton(if (selected.isNotEmpty() && selected.size == allowed.size) "取消全选" else "全选",
                        enabled = allowed.isNotEmpty() && !c.working) {
                        selected = if (selected.size == allowed.size) emptySet() else allowed.map { it.state.name }.toSet()
                    }
                    LedgerButton("删除所选", danger = true, enabled = selected.isNotEmpty() && !c.working) { confirm = true }
                }
            }
            items(candidates, key = { it.state.name }) { entry ->
                val name = entry.state.name
                val checked = name in selected
                val detail = when {
                    entry.selected -> "先取消选择"
                    entry.busy -> "使用中，暂时无法清理"
                    !entry.mutable -> "请在详情页重新核对"
                    else -> if (checked) "已选" else "未选"
                }
                LedgerRow(name.substringAfterLast('/'), detail, picked = checked,
                    onClick = if (entry.mutable && !entry.selected && !c.working) ({
                        selected = if (checked) selected - name else selected + name
                    }) else null)
            }
        }
        if (confirm) CachePrompt("确认清理 ${selected.size} 项？",
            "逐项删除所选的云端缓存，无法撤销。离开页面会停止提交余下的请求，已发送的请求可能仍会完成。",
            "确认清理", true, { confirm = false }) {
            confirm = false
            c.cleanup(allowed.filter { it.state.name in selected })
        }
    }
}


@Composable
internal fun CacheResourcePage(c: CacheController, entry: GeminiCacheEntry, back: () -> Unit) {
    val state = entry.state
    val id = entry.inspectTaskId ?: state.frontierTaskIds.first()
    var renew by remember(entry) { mutableStateOf(false) }
    var seconds by remember(entry) { mutableStateOf("3600") }
    var prompt by remember(entry) { mutableStateOf<CacheCommand?>(null) }
    var storage by remember(entry) { mutableStateOf<GeminiCacheStorageView?>(null) }
    var storageError by remember(entry) { mutableStateOf(false) }
    val available = !c.working && !entry.busy
    val view = cacheStatus(state)
    val editable = available && entry.mutable
    val name = state.name.substringAfterLast('/')
    val focus = LocalFocusManager.current
    LaunchedEffect(entry) {
        try { storage = withContext(Dispatchers.IO) { c.source.storage(id) } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { storageError = true }
    }
    CacheActionPage("缓存详情", state.owner.model, c, back) {
        LedgerRow(name, listOfNotNull(view, if (entry.automatic) "自动创建" else "手动创建",
            state.metadata?.totalTokenCount?.let { "$it token" } ?: "用量未知").joinToString(" · "))
        state.metadata?.expireTime?.let { LedgerNote("到期时间　${cacheTime(it)}") }
        LedgerNote("最近操作　${cacheTime(state.latestOperationAt)}")
        if (entry.selected) {
            LedgerRow("已为当前会话选择", "取消选择后资源保留至到期或手动删除。", picked = true)
            LedgerButton("取消选择", enabled = available) { c.choose(null) }
        }
        when {
            !entry.currentOwner -> LedgerNote("其他模型、连接或成员的资源，仅展示本机记录。")
            entry.busy -> LedgerNote("正在使用或处理这项缓存，结束后可刷新状态。")
            state.status == "deleted" -> LedgerNote("云端资源已删除，保留本机操作记录。")
            !entry.confirmed -> LedgerNote("请先核对云端状态。重启或更换凭据后，之前的确认不能用来修改缓存。")
            view == "已过期" -> LedgerNote("本机记录显示已过期。云端可能已自动回收。")
            !entry.usable -> LedgerNote("本次运行没有保留原始前缀。核对云端可以更新状态，重新使用需要新建缓存。")
            c.panel?.canBind != true -> LedgerNote("当前连接策略不会使用显式缓存。")
            !entry.selected -> {
                LedgerButton("选择使用", selected = true, enabled = available) { c.choose(entry) }
                LedgerNote("仅在本次运行中生效。发送时精确核对系统提示、工具和已缓存的历史，不匹配时会中止发送。")
            }
        }
        if (entry.currentOwner && state.status != "deleted") {
            LedgerSection("云端操作")
            LedgerButtons {
                LedgerButton("核对云端", enabled = available && entry.inspectTaskId != null) {
                    prompt = CacheCommand.Inspect(entry)
                }
                if (view == "可用") LedgerButton("更改有效期", enabled = editable, selected = renew) { renew = !renew }
                LedgerButton("删除缓存", enabled = editable && !entry.selected, danger = true) {
                    prompt = CacheCommand.Delete(entry)
                }
            }
            if (entry.selected) LedgerNote("删除前请先取消选择。")
            if (entry.inspectTaskId == null) LedgerNote("没有可核对的确认记录，请改用云端列表。")
            AnimatedVisibility(renew && view == "可用" && entry.mutable) {
                Column {
                    DurationFields(seconds) { seconds = it }
                    val ttl = cacheTtl(seconds)
                    LedgerButton("确认时长", enabled = ttl != null && editable, selected = true) {
                        focus.clearFocus()
                        if (ttl != null) prompt = CacheCommand.Renew(entry, ttl)
                    }
                }
            }
        }
        val costs = storage
        LedgerSection("存储费估算")
        when {
            storageError -> LedgerNote("无法读取本机费用记录。")
            costs == null -> LedgerNote("正在计算…")
            else -> {
                costs.totals.forEach { total ->
                    val amount = if (total.estimatedMinimumAmount == total.estimatedMaximumAmount) total.estimatedMaximumAmount
                        else "${total.estimatedMinimumAmount} – ${total.estimatedMaximumAmount}"
                    LedgerRow((if (total.phase == "elapsed") "已用时段" else "剩余时段") + " · $amount ${total.currency}")
                }
                if (costs.totals.isEmpty() || costs.unpricedSegmentCount > 0 || costs.gaps.isNotEmpty())
                    LedgerNote("缺少完整价格、用量或存储记录，未定价的时段不会按零元计算。")
                LedgerNote("按操作当时的规则和本机观察时间估算，不含生成费。实际费用以服务商账单为准。")
            }
        }
        val command = prompt
        if (command != null) {
            val (title, detail, action) = when (command) {
                is CacheCommand.Inspect -> Triple("核对云端状态？", "向当前服务商查询 $name 的有效期和用量。", "查询状态")
                is CacheCommand.Renew -> Triple("更改云端有效期？",
                    "将 $name 的到期时间改为从现在起 ${cacheDuration(command.seconds)}。可能缩短有效期或增加存储费。", "确认更改")
                else -> Triple("删除云端缓存？", "将永久删除 $name。已发送的聊天消息和情景记忆保留。", "确认删除")
            }
            CachePrompt(title, detail, action, command is CacheCommand.Delete, { prompt = null }) {
                prompt = null
                renew = false
                c.run(command)
            }
        }
    }
}
