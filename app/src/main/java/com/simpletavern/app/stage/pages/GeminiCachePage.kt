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
import com.simpletavern.app.stage.session.ModelPanel

@Composable
internal fun SessionCachePage(core: SimpleTavernCore, chatId: String, close: () -> Unit) {
    val source = remember(core, chatId) { DeviceCacheSource(core, chatId) }
    var presets by remember { mutableStateOf(false) }
    if (presets) ModelPanel(core, null, null, {}, {}, onDismiss = { presets = false })
    else CachePage(source, onPresets = { presets = true }, onClose = close)
}

@Composable
internal fun CachePage(source: CacheSessionSource, onPresets: () -> Unit, onClose: () -> Unit) {
    var members by remember(source) { mutableStateOf<List<CacheMember>>(emptyList()) }
    var memberId by rememberSaveable { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    LaunchedEffect(source, retry) {
        failed = false
        try { members = withContext(Dispatchers.IO) { source.members() } }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { failed = true }
    }
    val member = if (memberId == null) members.firstOrNull() else members.find { it.id == memberId }
    if (member == null && members.isNotEmpty()) {
        LedgerPage("选择发言成员", "原成员已离开，请重新选择", onClose) {
            members.forEach { actor -> LedgerRow(actor.name) { memberId = actor.id } }
        }
        return
    }
    if (member == null) {
        LedgerPage("提示缓存", null, onClose) {
            if (failed) LedgerButton("重新读取") { retry++ } else LedgerNote("正在读取会话…")
        }
        return
    }
    key(source, member.id) {
        val scope = rememberCoroutineScope()
        val c = remember { CacheController(source, member, scope) }
        val list = rememberLazyListState()
        LaunchedEffect(c) {
            memberId = member.id
            c.refresh()
            source.generationChanges().collect {
                if (c.screen == CacheScreen.Overview || c.screen == CacheScreen.Resource) c.refresh()
            }
        }
        val panel = c.panel
        val entry = c.selected
        val owner = panel?.owner
        // Re-evaluate local expiry once at the next deadline. No network or foreground timer loop.
        val expiry = remember(panel) { panel?.inspection?.entries?.asSequence()?.map { it.state }
            ?.filter { it.status == "available" }?.mapNotNull { it.metadata?.expireTime?.let(Instant::parse) }?.minOrNull() }
        var observedExpiry by remember { mutableStateOf<Instant?>(null) }
        LaunchedEffect(expiry, c.working, c.screen) {
            if (expiry != null && observedExpiry != expiry && !c.working && c.screen in listOf(CacheScreen.Overview, CacheScreen.Resource, CacheScreen.Cleanup)) {
                delay((expiry.toEpochMilli() - System.currentTimeMillis()).coerceAtLeast(0) + 150L)
                observedExpiry = expiry
                c.refresh()
            }
        }
        val back = { if (!c.working) c.open(CacheScreen.Overview) else onClose() }
        when {
            c.screen == CacheScreen.Resource && entry != null -> CacheResourcePage(c, entry, back)
            c.screen == CacheScreen.New && owner != null -> NewCachePage(c, owner, back)
            c.screen == CacheScreen.Prices && owner != null -> CachePricesPage(c, owner, back)
            c.screen == CacheScreen.Cloud && owner != null -> CloudCachePage(c, owner, back)
            c.screen == CacheScreen.Cleanup && panel != null -> CacheCleanupPage(c, panel, back)
            else -> CacheOverview(c, members.size > 1, list, { menu = true }, onPresets, onClose)
        }
        if (menu) OptionMenu("选择发言成员", "按成员使用的连接分别管理缓存",
            members.map { actor -> MenuItem(actor.name, if (actor.id == member.id) "当前成员" else null) {
                menu = false
                memberId = actor.id
            } }) { menu = false }
    }
}

@Composable
internal fun CacheFeedback(c: CacheController) {
    val failure = c.failure
    val message = c.message
    if (message != null) LedgerNote(message)
    if (failure != null) BasicText(failure, Modifier.padding(vertical = 4.dp), style = Ledger.error)
    if (c.working && !c.resumed) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (c.activeId == null) LedgerNote("正在处理…")
            else {
                LedgerNote("离开后已提交的请求仍可能完成。", Modifier.weight(1f))
                LedgerButton(if (c.stopping) "正在停止" else "停止", enabled = !c.stopping, onClick = c::stop)
            }
        }
    }
}

private fun cacheMode(value: String?): String = when (value) {
    "auto" -> "自动"
    "explicit" -> "显式缓存"
    "implicit" -> "隐式缓存"
    "off" -> "关闭"
    "best_effort" -> "尽力缓存"
    "native" -> "原生配置"
    else -> "服务默认"
}

private fun cacheDescription(policy: PromptCachePreview?): String {
    if (policy == null) return "未指定缓存策略，服务商可能自动缓存重复前缀。"
    val notes = mutableListOf<String>()
    if (policy.requestedMode == "auto") notes += "自动选择"
    notes += cacheMode(policy.mode)
    policy.ttl?.let { notes += it.toLongOrNull()?.let(::cacheDuration) ?: it }
    if (policy.breakpoints.isNotEmpty()) notes += policy.breakpoints.joinToString("、") {
        when (it) { "system" -> "系统"; "tools" -> "工具"; "history_tail" -> "历史尾部"; else -> "其他" }
    }
    policy.cacheKey?.let {
        notes += when (it) { "per_character" -> "按角色"; "per_chat" -> "按会话"; "global" -> "全局共享"
            "off" -> "不指定键"; else -> "自定义范围" }
    }
    if (policy.explicitMarkers) notes += "消息标记"
    return notes.joinToString(" · ")
}

@Composable
private fun CacheOverview(
    c: CacheController, group: Boolean, list: androidx.compose.foundation.lazy.LazyListState,
    chooseMember: () -> Unit, onPresets: () -> Unit, onClose: () -> Unit,
) {
    val panel = c.panel
    val rows = panel?.inspection?.entries.orEmpty()
    var showAll by rememberSaveable { mutableStateOf(false) }
    var recent by rememberSaveable { mutableStateOf(false) }
    val visible = remember(rows, showAll) { rows.filter { showAll || it.selected || it.state.status != "deleted" } }
    LedgerPage("提示缓存", c.member.name, onClose, scrollContent = false) {
        CacheFeedback(c)
        if (panel == null) {
            if (!c.working) LedgerButton("重新读取", onClick = c::refresh)
            return@LedgerPage
        }
        val inspection = panel.inspection
        val selection = inspection.selection
        val chosen = rows.find { it.selected }
        LazyColumn(Modifier.fillMaxWidth().weight(1f), state = list, contentPadding = PaddingValues(bottom = 28.dp)) {
            if (group) item("member") {
                LedgerRow("发言成员", "${c.member.name} · 点按切换", onClick = chooseMember.takeUnless { c.working })
            }
            item("strategy") {
                val model = panel.connection?.model ?: "尚未连接"
                LedgerRow(model, "${panel.preset ?: "默认连接"} · ${cacheDescription(panel.connection?.promptCache)}",
                    onClick = onPresets.takeUnless { c.working })
                panel.explain?.let { LedgerNote(it) }
                if (panel.mode == "off") LedgerNote("不发送缓存控制。服务商的透明缓存仍可能生效。")
                if (panel.owner != null && panel.mode == "explicit" && selection == null)
                    LedgerNote("发送时会尝试复用匹配的前缀，必要时创建新资源，可能产生创建费和存储费。")
                if (panel.owner == null) LedgerButton("管理模型预设", enabled = !c.working, onClick = onPresets)
            }
            if (selection != null) item("selected") {
                val text = when {
                    chosen == null || !chosen.usable -> "之前选择的缓存已失效或连接发生变化。请取消选择后再发送。"
                    !panel.canBind -> "已选择缓存，当前策略不会使用。"
                    else -> "当前选择 · ${chosen.state.name.substringAfterLast('/')}"
                }
                LedgerNote(text)
                LedgerButton("取消选择", enabled = !c.working) { c.choose(null) }
            }
            if (panel.owner != null) item("manage") {
                LedgerSection("Gemini 显式缓存")
                LedgerButtons {
                    LedgerButton("新建缓存", enabled = !c.working && panel.canBind, selected = true) { c.open(CacheScreen.New) }
                    LedgerButton("云端列表", enabled = !c.working) { c.open(CacheScreen.Cloud) }
                    LedgerButton("价格与试算", enabled = !c.working) { c.open(CacheScreen.Prices) }
                }
                LedgerNote("以下为本机记录。打开页面不会查询云端。")
            }
            if (panel.owner != null || rows.isNotEmpty() || inspection.recent.isNotEmpty()) item("heading") {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    BasicText("本机会话记录 · ${visible.size}", Modifier.weight(1f), Ledger.section)
                    CacheActionText("刷新", !c.working, c::refresh)
                }
                if (rows.size > visible.size || showAll)
                    CacheActionText(if (showAll) "隐藏已删除" else "显示已删除", true) { showAll = !showAll }
                if (visible.isEmpty()) LedgerNote("本会话还没有可查看的缓存。")
            }
            items(visible, key = { "row:${it.state.frontierTaskIds.first()}" }) { item ->
                CacheRow(item, !c.working) { c.open(CacheScreen.Resource, item) }
            }
            if (rows.any { it.state.status == "expired" && it.currentOwner }) item("cleanup") {
                LedgerButton("清理已过期缓存", enabled = !c.working) { c.open(CacheScreen.Cleanup) }
            }
            if (inspection.recent.isNotEmpty()) item("operations") {
                LedgerRow("最近操作", if (recent) "收起" else "查看本机会话的创建、续期和删除记录") { recent = !recent }
                AnimatedVisibility(recent, enter = expandVertically(tween(180)) + fadeIn(tween(100)),
                    exit = shrinkVertically(tween(135)) + fadeOut(tween(85))) {
                    Column {
                        inspection.recent.forEach { operation ->
                            val name = cacheAction(operation.action) + if (operation.automatic) " · 自动" else ""
                            val result = if (operation.endedAt == null) "处理中" else cacheResult(operation)
                            LedgerRow("$name · ${cacheTime(operation.updatedAt)}", result)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun CacheActionText(label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(Modifier.clip(RoundedCornerShape(10.dp)).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .heightIn(min = 48.dp).padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
        BasicText(label, style = if (enabled) Ledger.action else Ledger.note)
    }
}

@Composable
internal fun CacheRow(entry: GeminiCacheEntry, enabled: Boolean, open: () -> Unit) {
    val state = entry.state
    val title = state.name.substringAfterLast('/')
    val status = if (entry.busy) "使用中" else cacheStatus(state)
    val info = listOfNotNull(if (entry.selected) "已选" else null, if (!entry.currentOwner) "其他连接" else null,
        if (entry.automatic) "自动" else null, state.metadata?.totalTokenCount?.let { "$it token" },
        state.metadata?.let { "${cacheTime(it.expireTime)} 到期" }).joinToString(" · ")
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
        .clickable(enabled = enabled, role = Role.Button, onClick = open)
        .heightIn(min = 64.dp).padding(horizontal = 6.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Line(title, Ledger.body.copy(fontWeight = FontWeight.Medium))
            if (info.isNotEmpty()) BasicText(info, style = Ledger.note)
        }
        BasicText(status, Modifier.padding(horizontal = 6.dp),
            style = if (status == "可用") Ledger.action else Ledger.note)
        Glyph(R.drawable.ic_chevron_right, size = 16)
    }
}
