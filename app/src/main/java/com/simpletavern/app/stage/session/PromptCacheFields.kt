package com.simpletavern.app.stage.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.core.api.*
import com.simpletavern.core.model.LlmProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val modes = linkedMapOf("" to "继承默认", "auto" to "自动", "off" to "关闭",
    "implicit" to "隐式", "explicit" to "显式", "best_effort" to "尽力缓存")
private val scopes = linkedMapOf("per_chat" to "按会话", "per_character" to "按角色", "off" to "不指定")
private val points = linkedMapOf("system" to "系统提示", "tools" to "工具定义", "history_tail" to "历史末尾")
private fun duration(ttl: String) = when (ttl) {
    "in_memory" -> "内存"
    "5m" -> "5 分钟"
    "30m" -> "30 分钟"
    "1h" -> "1 小时"
    "24h" -> "24 小时"
    "" -> "默认时长"
    else -> "$ttl 秒"
}

@Composable
private fun CacheButton(label: String, active: Boolean, enabled: Boolean = true, action: () -> Unit) {
    Box(Modifier.semantics { selected = active }) { LedgerButton(label, enabled = enabled, selected = active, onClick = action) }
}

@Composable
internal fun PromptCacheFields(
    source: PromptCacheSource, choice: PromptCacheChoice, protocol: String?, baseUrl: String, model: String,
    providerId: String?, onChange: (PromptCacheChoice) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val label = when {
        source.readOnly -> "保留来源设置"
        choice.mode.isEmpty() -> "继承默认"
        else -> listOfNotNull(modes[choice.mode], choice.ttl.takeIf { it.isNotEmpty() }?.let(::duration),
            "消息标记".takeIf { choice.explicitMarkers }).joinToString(" · ")
    }
    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
            .clickable(role = Role.Button) { focus.clearFocus(); open = !open }
            .heightIn(min = 48.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                BasicText("提示词缓存", style = Ledger.body)
                if (!open) BasicText(label, style = Ledger.note)
            }
            BasicText(if (open) "收起" else "展开", style = Ledger.action, modifier = Modifier.padding(start = 8.dp))
        }
        AnimatedVisibility(open, enter = expandVertically(tween(160)) + fadeIn(tween(125)),
            exit = shrinkVertically(tween(135)) + fadeOut(tween(100))) {
            Column(Modifier.fillMaxWidth()) {
                if (source.readOnly) {
                    LedgerNote("此连接含原生参数、自定义缓存键或暂不支持的字段。已保留原值，请在来源应用中管理。")
                } else key(protocol, baseUrl, model, providerId) {
                    var loaded by remember { mutableStateOf(false) }
                    var policy by remember { mutableStateOf<PromptCachePolicy?>(null) }
                    LaunchedEffect(Unit) {
                        policy = withContext(Dispatchers.IO) {
                            runCatching { PromptCacheEditor.preview(protocol, baseUrl, model, providerId) }.getOrNull()
                        }
                        loaded = true
                    }
                    if (!loaded) LedgerNote("正在核对协议…")
                    else CacheOptions(policy, choice, source.value, onChange)
                }
                CacheGuide()
            }
        }
    }
}

@Composable
private fun CacheOptions(policy: PromptCachePolicy?, choice: PromptCacheChoice, initial: PromptCacheChoice,
    onChange: (PromptCacheChoice) -> Unit) {
    val focus = LocalFocusManager.current
    fun change(next: PromptCacheChoice) { focus.clearFocus(); onChange(next) }
    val cap = policy?.options
    val problem = policy?.problem(choice)
    LedgerButtons {
        for ((id, text) in modes) {
            val allowed = when (id) {
                "explicit" -> cap?.explicit == true
                "implicit" -> cap?.implicit == true
                else -> id.isEmpty() || policy != null
            }
            CacheButton(text, id == choice.mode, allowed) {
                if (id != choice.mode || problem != null) change(PromptCacheChoice(id))
            }
        }
    }
    if (policy == null || cap == null) LedgerNote("请先补全地址和协议，再选择缓存策略。")
    else {
        val mode = policy.mode(choice)
        val gemini = policy.protocol == LlmProtocol.GEMINI_GENERATE_CONTENT
        val fallback = if (choice == initial && !choice.explicitMarkers &&
            policy.protocol in setOf(LlmProtocol.OPENAI_COMPATIBLE, LlmProtocol.OPENAI_RESPONSES)) when {
            mode in setOf("implicit", "explicit") && !cap.implicit && !cap.explicit -> "当前网关会降为尽力缓存，不发送专用缓存参数。"
            mode == "explicit" && !cap.explicit -> "当前模型会降为隐式缓存，不发送显式断点。"
            else -> null
        } else null
        val hint = when (mode) {
            "" -> "沿用生成参数中的缓存设置。没有设置时由服务商决定。"
            "off" -> "不发送缓存参数。服务商仍可能自动复用相同的内容。"
            "implicit" -> when {
                policy.protocol == LlmProtocol.ANTHROPIC_MESSAGES -> "通过顶层缓存参数，让服务商自动选择断点。"
                else -> "由服务商识别重复前缀，无需手动标记断点。"
            }
            "explicit" -> when {
                gemini -> "发送时创建或复用 Gemini 云端缓存，写入和存储可能收费。"
                cap.explicitMarkers -> "按断点发送消息标记，缓存时长固定为 5 分钟。"
                else -> "按所选断点缓存前缀，写入和读取可能分别计费。"
            }
            else -> "不强制缓存，由服务商决定是否复用相同前缀。"
        }
        if (fallback != null) LedgerNote(fallback) else {
            LedgerNote((if (choice.mode == "auto") "自动采用${modes[mode]}。 " else "") + hint)
            if (!cap.implicit && !cap.explicit) LedgerNote("当前地址和模型没有可用的显式或隐式控制。")
            else if (!cap.explicit) LedgerNote("当前连接不支持显式断点。")
            problem?.let { BasicText(it, style = Ledger.error) }
        }
        if (cap.explicitMarkers && choice.mode in setOf("auto", "best_effort")) {
            LedgerRow("消息级缓存标记", if (choice.explicitMarkers) "已开启 · 按断点标记，保留 5 分钟" else "已关闭 · 由百炼自动识别",
                picked = choice.explicitMarkers) {
                change(choice.copy(explicitMarkers = !choice.explicitMarkers, ttl = "", breakpoints = listOf("system")))
            }
        }
        if (policy.ttl(choice) && !cap.explicitMarkers) {
            if (cap.ttlSeconds) GeminiDuration(choice.ttl) { onChange(choice.copy(ttl = it)) }
            else if (cap.ttlOptions.size == 1) LedgerNote("固定时长 · ${duration(cap.ttlOptions.single())}")
            else if (cap.ttlOptions.isNotEmpty()) {
                CacheLabel("缓存时长")
                LedgerButtons {
                    for (ttl in listOf("") + cap.ttlOptions) {
                        CacheButton(duration(ttl), choice.ttl == ttl) { change(choice.copy(ttl = ttl)) }
                    }
                }
            }
        }
        if (policy.key(choice)) {
            CacheLabel("缓存范围")
            LedgerButtons {
                for ((id, text) in scopes) CacheButton(text, choice.cacheKey == id) { change(choice.copy(cacheKey = id)) }
                if (initial.cacheKey == "global") CacheButton("全局", choice.cacheKey == "global") { change(choice.copy(cacheKey = "global")) }
            }
            LedgerNote("按角色可在同一角色的多个会话间复用前缀。不指定时不发送缓存键。")
        }
        if (policy.points(choice) && cap.breakpoints.isNotEmpty()) {
            CacheLabel(if (gemini) "缓存内容" else "缓存断点")
            if (gemini) LedgerNote("系统提示和工具定义一起缓存。加入历史后，保留最后一条消息单独发送。")
            else LedgerNote("固定包含系统提示与角色卡。")
            LedgerButtons {
                for ((id, text) in points) {
                    if (id !in cap.breakpoints || gemini && id != "history_tail") continue
                    val active = id in choice.breakpoints
                    CacheButton(if (gemini) "加入历史" else text, active, enabled = id != "system") {
                        val next = if (active) choice.breakpoints - id else choice.breakpoints + id
                        change(choice.copy(breakpoints = points.keys.filter { it in next }))
                    }
                }
            }
        }
    }
    if (choice != initial) LedgerButton("撤销缓存修改") { change(initial) }
}

@Composable
private fun CacheLabel(label: String) {
    BasicText(label, style = Ledger.label, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
}

@Composable
private fun GeminiDuration(value: String, update: (String) -> Unit) {
    val focus = LocalFocusManager.current
    CacheLabel("缓存时长（秒）")
    BasicTextField(value, onValueChange = update, singleLine = true, textStyle = Ledger.body,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), cursorBrush = SolidColor(Ledger.accent),
        modifier = Modifier.fillMaxWidth().background(Ledger.field, RoundedCornerShape(10.dp))
            .heightIn(min = 48.dp).padding(12.dp).semantics { contentDescription = "缓存时长（秒）" },
        decorationBox = { input -> Box {
            if (value.isEmpty()) BasicText("默认 3600 秒", style = Ledger.body.copy(color = Ledger.muted))
            input()
        } })
    LedgerButtons {
        for ((seconds, text) in listOf("" to "默认时长", "300" to "5 分钟", "3600" to "1 小时")) {
            CacheButton(text, value == seconds) { focus.clearFocus(); update(seconds) }
        }
    }
}

@Composable
private fun CacheGuide() {
    var expanded by remember { mutableStateOf(false) }
    LedgerRow("缓存指南", if (expanded) "收起" else "如何复用提示词，怎样核对费用") { expanded = !expanded }
    if (expanded) {
        LedgerNote("把稳定的角色卡、系统提示和工具放在前面。相同前缀达到服务商要求的长度后，后续回复才可能命中缓存。")
        LedgerNote("断点之前的内容发生变化时，可能需要重新写入。频繁改动历史或延长保留时间会增加费用。")
        LedgerNote("连接测试不创建缓存。生成后查看消息用量中的缓存读取与写入。服务商未报告时，无法据此判断是否命中。")
        LedgerNote("关闭策略不会删除已经创建的云端资源。它们可能持续计费，直到到期或主动删除。")
    }
}
