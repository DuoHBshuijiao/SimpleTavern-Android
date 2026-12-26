package com.simpletavern.app.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.core.model.*

@Composable
internal fun GroupPortrait(members: List<CharacterCard>) {
    Box(Modifier.size(46.dp).background(Ledger.field, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
        if (members.isEmpty()) Glyph(R.drawable.ic_messages_square)
        members.take(4).forEachIndexed { i, member ->
            val pair = members.size == 2
            val corner = when (i) {
                0 -> Alignment.TopStart
                1 -> if (pair) Alignment.BottomEnd else Alignment.TopEnd
                2 -> if (members.size == 3) Alignment.BottomCenter else Alignment.BottomStart
                else -> Alignment.BottomEnd
            }
            Box(Modifier.align(corner)) {
                Avatar(member.name, member.avatarRelativePath, if (pair) 29 else 22, previewable = false)
            }
        }
    }
}

@Composable
internal fun GroupBar(
    chat: ChatSession, members: Map<String, CharacterCard>, progress: GroupGenerationProgress?,
    generating: Boolean, actions: ChatActions, compact: Boolean,
) {
    val p = progress?.takeIf { it.chatId == chat.id }
    val next = p?.turns?.firstOrNull { it.status == GroupTurnStatus.QUEUED }
    val current = p?.turns?.firstOrNull { it.status == GroupTurnStatus.RUNNING }
    val speaker = (current ?: next)?.let { members[it.characterId]?.name }
    val color by animateColorAsState(if (p?.paused == true) Ledger.highlight else Ledger.paper,
        tween(150), label = "群聊暂停")
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(color)
        .padding(horizontal = if (compact) 2.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        if (p == null && !generating) {
            Row(Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
                .clickable(role = Role.Button, onClick = actions.groupEdit)
                .semantics { contentDescription = "群聊成员与设置" }.padding(start = 4.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                BoxWithConstraints(Modifier.weight(1f, fill = false)) {
                    val limit = ((maxWidth.value - 6f) / 22f).toInt().coerceIn(1, 5)
                    Row(horizontalArrangement = Arrangement.spacedBy((-6).dp)) {
                        chat.memberIds.take(limit).forEach { id ->
                            val member = members[id]
                            Box(Modifier.background(color, RoundedCornerShape(9.dp)).padding(1.dp)) {
                                Avatar(member?.name ?: "?", member?.avatarRelativePath, 26, previewable = false)
                            }
                        }
                    }
                }
                Glyph(R.drawable.ic_chevron_right, size = 14)
            }
            GroupTextButton("指定发言") { actions.rounds(true) }
            GroupTextButton("自动轮次") { actions.rounds(false) }
        } else {
            val label = when {
                p == null -> "正在准备…"
                p.paused -> "已暂停"
                p.pauseRequested -> "本次发言后暂停"
                current != null -> "${speaker ?: "成员"}正在发言"
                next != null -> "下一位 · ${speaker ?: "成员"}"
                else -> "正在收尾…"
            }
            Column(Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp))
                .clickable(enabled = p != null, role = Role.Button, onClickLabel = "查看发言顺序") { actions.rounds(false) }
                .padding(start = 8.dp), verticalArrangement = Arrangement.Center) {
                Line(label, Ledger.body)
                if (p != null) {
                    val total = p.turns.count { it.status != GroupTurnStatus.SKIPPED }
                    val done = p.turns.count { it.status == GroupTurnStatus.SUCCEEDED }
                    val round = (current ?: next)?.round ?: p.rounds
                    Line("第 $round / ${p.rounds} 轮 · 已完成 $done / $total 次", Ledger.note)
                }
            }
            if (p != null && (next != null || p.paused || p.pauseRequested)) {
                val resume = p.paused || p.pauseRequested
                LedgerButton(if (p.paused) "继续" else if (p.pauseRequested) "撤销暂停" else "暂停",
                    selected = p.paused) { actions.pause(p.taskId, resume) }
            }
        }
    }
}

@Composable
private fun GroupTextButton(text: String, action: () -> Unit) {
    val inset = if (LocalDensity.current.fontScale >= 1.7f) 2.dp else 6.dp
    Box(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).clip(RoundedCornerShape(10.dp))
        .clickable(role = Role.Button, onClick = action).padding(horizontal = inset), contentAlignment = Alignment.Center) {
        Line(text, Ledger.action)
    }
}

@Composable
internal fun GroupRoundsPage(
    chat: ChatSession, members: Map<String, CharacterCard>, single: Boolean,
    progress: GroupGenerationProgress?, watching: String?, busy: Boolean,
    start: (GroupGenerationOptions, Boolean) -> Unit, close: () -> Unit,
) {
    if (watching != null) {
        val p = progress?.takeIf { it.taskId == watching && it.chatId == chat.id }
        LedgerPage("发言顺序", chat.title, close, scrollContent = p == null) {
            if (p == null) {
                LedgerNote("这次发言已结束。返回群聊查看消息。")
                LedgerButton("返回群聊", onClick = close)
            } else {
                LedgerNote(if (p.paused) "当前轮次已暂停，返回群聊后可继续或停止。" else
                    "暂停会等待当前成员说完，停止会立即中断本次任务。")
                // Open at the current speaker, then let the reader inspect earlier rounds without jumping.
                val position = p.turns.indexOfFirst {
                    it.status == GroupTurnStatus.RUNNING || it.status == GroupTurnStatus.QUEUED
                }
                val state = rememberLazyListState(initialFirstVisibleItemIndex = (position - 1).coerceAtLeast(0))
                LazyColumn(Modifier.weight(1f), state = state, contentPadding = PaddingValues(bottom = 36.dp)) {
                    items(p.turns) { turn ->
                        val label = when (turn.status) {
                            GroupTurnStatus.SKIPPED -> "已跳过"
                            GroupTurnStatus.QUEUED -> "等待发言"
                            GroupTurnStatus.RUNNING -> "正在发言"
                            GroupTurnStatus.SUCCEEDED -> "已完成"
                            GroupTurnStatus.FAILED -> "失败"
                            GroupTurnStatus.INTERRUPTED -> "已中断"
                            GroupTurnStatus.STOPPED -> "已停止"
                        }
                        LedgerRow("第 ${turn.round} 轮 · ${members[turn.characterId]?.name ?: "已移除成员"}",
                            label, picked = turn.status == GroupTurnStatus.RUNNING)
                    }
                }
            }
        }
        return
    }
    var one by remember(chat.id) { mutableStateOf(single) }
    var speaker by remember(chat.memberIds) { mutableStateOf<String?>(null) }
    var selected by remember(chat.memberIds) { mutableStateOf(chat.memberIds.filter { members.containsKey(it) }) }
    var rounds by remember { mutableStateOf("1") }
    var random by remember { mutableStateOf(true) }
    val ids = if (one) listOfNotNull(speaker) else selected
    val count = if (one) 1 else rounds.toIntOrNull() ?: 0
    val valid = ids.isNotEmpty() && ids.all { it in members } && count in 1..20 && ids.size.toLong() * count <= 200
    LedgerPage("安排发言", chat.title, close) {
        LedgerButtons {
            LedgerButton("指定发言", selected = one) { one = true }
            LedgerButton("自动轮次", selected = !one) { one = false }
        }
        LedgerNote(if (one) "只请求选中的成员回复一次，忽略发言概率。输入框中的文字和附件会保留。"
            else "按选中的顺序依次发言。不会发送输入框中的文字和附件。")
        if (!one) {
            LedgerField("轮数", rounds, { rounds = it.filter(Char::isDigit).take(2) }, singleLine = true, numeric = true)
            LedgerRow(if (random) "按成员概率发言" else "每位成员都发言",
                if (random) "若一轮无人入选，将从所选成员中随机选一位。" else "忽略个人概率，按顺序逐一发言。",
                picked = random) { random = !random }
            LedgerButtons {
                LedgerButton("全选") { selected = chat.memberIds.filter { it in members } }
                LedgerButton("清空") { selected = emptyList() }
            }
        }
        LedgerSection(if (one) "选择成员" else "发言顺序 · ${selected.size} 人")
        val order = if (one) chat.memberIds else selected + chat.memberIds.filterNot { it in selected }
        for (id in order) {
            val member = members[id]
            if (member == null) {
                LedgerNote("成员已移除，请先调整群聊设置。")
                continue
            }
            key(id) {
                val index = ids.indexOf(id)
                val active = index >= 0
                val fill by animateColorAsState(if (active) Ledger.highlight else Ledger.paper, tween(140), label = "发言成员")
                Row(Modifier.fillMaxWidth().padding(vertical = 2.dp).clip(RoundedCornerShape(10.dp)).background(fill)
                    .clickable(role = if (one) Role.RadioButton else Role.Checkbox) {
                        if (one) speaker = id else selected = if (active) selected - id else selected + id
                    }.semantics { this.selected = active }
                    .heightIn(min = 56.dp).padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Avatar(member.name, member.avatarRelativePath, 34, previewable = false)
                    Column(Modifier.weight(1f)) {
                        Line(member.name, Ledger.body.copy(fontWeight = FontWeight.Medium))
                        val settings = chat.memberSettings[id]
                        val probability = java.math.BigDecimal.valueOf(settings?.probability?.takeIf { it.isFinite() } ?: 1.0)
                            .movePointRight(2).stripTrailingZeros()
                        val hint = listOfNotNull(settings?.model?.takeIf { it.isNotBlank() } ?: "跟随会话",
                            if (!one && random) "${probability.toPlainString()}%" else null)
                        Line(hint.joinToString(" · "), Ledger.note)
                    }
                    if (active) BasicText(if (one) "已选" else "${index + 1}", style = Ledger.action)
                }
            }
        }
        if (busy) LedgerNote("群聊正在生成回复，请先结束本次发言。")
        else if (ids.isEmpty()) LedgerNote("请选择至少一位成员。")
        else if (!valid) LedgerNote("每次可安排 1 到 20 轮，合计不超过 200 次发言。")
        else if (!one) LedgerNote("共 $count 轮，最多 ${ids.size * count} 次发言。模型调用可能产生费用。")
        LedgerButtons {
            LedgerButton(if (one) "请求发言" else "开始轮次", selected = true, enabled = valid && !busy) {
                start(GroupGenerationOptions(count, ids, respectProbability = !one && random), one)
            }
            LedgerButton("取消", onClick = close)
        }
    }
}
