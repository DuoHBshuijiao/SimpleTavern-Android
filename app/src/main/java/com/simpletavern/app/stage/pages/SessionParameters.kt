package com.simpletavern.app.stage.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.ui.IconAction
import com.simpletavern.core.api.SessionGenerationSettings
import com.simpletavern.core.api.SessionParameterProfile

internal enum class SessionControl(val label: String, val decimal: Boolean = false) {
    TEMPERATURE("温度", true), TOP_P("Top P", true), OUTPUT("最大输出长度"), CONTEXT("上下文总长"), COUNT("消息条数上限");

    fun input(draft: SessionContextDraft) = when (this) {
        TEMPERATURE -> draft.temperature
        TOP_P -> draft.topP
        OUTPUT -> draft.maxTokens
        CONTEXT -> draft.budgetText
        COUNT -> draft.messageLimit
    }

    fun edit(draft: SessionContextDraft, text: String) = when (this) {
        TEMPERATURE -> draft.copy(temperature = text)
        TOP_P -> draft.copy(topP = text)
        OUTPUT -> draft.copy(maxTokens = text)
        CONTEXT -> draft.withBudget(text)
        COUNT -> draft.copy(messageLimit = text)
    }

    private fun number(values: SessionGenerationSettings, size: Int? = null): String? = when (this) {
        TEMPERATURE -> values.temperature?.parameterText()
        TOP_P -> values.topP?.parameterText()
        OUTPUT -> values.maxTokens?.toString()
        CONTEXT -> size?.toString()
        COUNT -> values.messageLimit?.toString()
    }

    fun effective(draft: SessionContextDraft, profile: SessionParameterProfile): String {
        fun describe(value: String, origin: String): String {
            val text = if (value == "0" && (this == CONTEXT || this == COUNT)) "不限" else value
            return "$text · $origin"
        }
        number(profile.member)?.let { return describe(it, "成员") }
        number(draft.generation(), draft.budget)?.let { return describe(it, "会话") }
        for (layer in profile.inherited) {
            number(layer.generation, layer.contextSize)?.let { return describe(it, layer.source) }
        }
        return if (this == COUNT || this == CONTEXT) "不限" else "模型默认"
    }
}

private val decimal = Regex("(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)")

internal fun parameterErrors(draft: SessionContextDraft, temperatureCap: Int): Map<SessionControl, String> = buildMap {
    for (field in SessionControl.entries) {
        val value = field.input(draft).trim()
        if (value.isEmpty()) continue
        val invalid = when (field) {
            SessionControl.TEMPERATURE, SessionControl.TOP_P -> {
                val max = if (field == SessionControl.TEMPERATURE) temperatureCap else 1
                val number = value.toDoubleOrNull()
                if (!decimal.matches(value) || number == null || !number.isFinite() || number !in 0.0..max.toDouble())
                    "${field.label}请输入 0 到 $max 之间的数值。" else null
            }
            else -> {
                val min = if (field == SessionControl.OUTPUT) 1 else 0
                if (value.any { it !in '0'..'9' } || (value.toIntOrNull() ?: -1) < min)
                    "${field.label}请输入 $min 到 ${Int.MAX_VALUE} 之间的整数。" else null
            }
        }
        if (invalid != null) put(field, invalid)
    }
}

@Composable
internal fun SessionParameters(
    page: SessionContextEditor, value: SessionContextDraft, errors: Map<SessionControl, String>,
    editable: Boolean, update: (SessionContextDraft) -> Unit,
) {
    val profiles = page.parameters.profiles
    var details by remember(page) { mutableStateOf(false) }
    LedgerSection("生成参数")
    LedgerNote("留空恢复继承。会话设置优先于预设和全局默认值。模型支持的参数可能不同。")
    if (profiles.any { it.name != null }) {
        LedgerRow(if (details) "收起成员明细" else "查看成员明细", "成员单独设置的温度和 Top P 优先。") { details = !details }
    }
    for (field in SessionControl.entries) {
        val input = field.input(value)
        val failure = errors[field]
        val hint = when (field) {
            SessionControl.TEMPERATURE -> "0–${page.temperatureCap}"
            SessionControl.TOP_P -> "0–1"
            SessionControl.OUTPUT -> "token"
            SessionControl.CONTEXT -> "token · 0 不限"
            SessionControl.COUNT -> "条 · 0 不限"
        }
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            BasicText(field.label, Modifier.weight(1f), Ledger.label)
            Row(Modifier.weight(1.4f).heightIn(min = 48.dp).background(Ledger.field, RoundedCornerShape(12.dp))
                .padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicTextField(input, { update(field.edit(value, it)) },
                    enabled = editable, textStyle = Ledger.body, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = if (field.decimal) KeyboardType.Decimal else KeyboardType.Number),
                    cursorBrush = SolidColor(Ledger.accent),
                    modifier = Modifier.weight(1f).semantics { contentDescription = field.label },
                    decorationBox = { inner ->
                        Box(Modifier.heightIn(min = 48.dp).fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                            if (input.isEmpty()) BasicText(hint, style = Ledger.note)
                            inner()
                        }
                    })
                if (editable && input.isNotEmpty()) IconAction(R.drawable.ic_x, "清空${field.label}") {
                    update(field.edit(value, ""))
                }
            }
        }
        if (failure != null) BasicText(failure, style = Ledger.error)
        fun compare(profile: SessionParameterProfile): String {
            val old = field.effective(page.original, profile)
            val next = field.effective(value, profile)
            return if (failure != null || old == next) "当前 $old" else "当前 $old   保存后 $next"
        }
        val statuses = profiles.map { compare(it) }
        if (details) {
            for ((index, profile) in profiles.withIndex()) LedgerNote("${profile.name} · ${statuses[index]}")
        } else {
            val kinds = statuses.distinct()
            LedgerNote(kinds.singleOrNull() ?: "按成员分别生效 · ${kinds.size} 种设置")
        }
        if (field == SessionControl.CONTEXT) {
            LedgerButtons {
                for ((size, label) in SessionPromptWords.budgets + (0 to "不限")) {
                    LedgerButton(label, selected = value.budget == size, enabled = editable) {
                        update(value.withBudget(size.toString()))
                    }
                }
            }
        }
    }
    LedgerNote("总长和条数独立生效。超限时优先保留近期对话，工具调用与结果会一起保留。")
    LedgerButtons {
        LedgerButton("清空全部覆盖", enabled = editable && value != value.inherit()) { update(value.inherit()) }
    }
}
