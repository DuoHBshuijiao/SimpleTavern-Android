package com.simpletavern.app.stage.pages

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.core.model.CharacterCard
import com.simpletavern.core.model.CharacterSettings
import com.simpletavern.core.model.StatusTableDef

data class CharacterStateDraft(
    val enabled: Boolean = false,
    val mode: String = "regex",
    val directive: String? = null,
    val initialJson: String? = null,
) {
    constructor(card: CharacterCard) : this(card.mvuEnabled, card.mvuMode, card.mvuDirective, card.initialStateTablesJson)

    fun withDirective(value: String) = copy(directive = value.takeUnless { it.isBlank() })
}

/** The page owner and the table editor must restore together. Keep text, bitmap and settings out of the saved state bundle. */
internal class CharacterEdits : ViewModel() {
    private var current: CharacterEdit? = null
    val active get() = current != null
    val characterId get() = current?.let { it.original.value?.id ?: it.initialId }

    fun open(id: String?): CharacterEdit {
        current?.takeIf { it.initialId == id || characterId == id }?.let { return it }
        return CharacterEdit(id).also { current = it }
    }

    fun close(edit: CharacterEdit) {
        if (current === edit) current = null
    }
}

internal class CharacterEdit(val initialId: String?) {
    val avatar = mutableStateOf<AvatarChange?>(null)
    val loaded = mutableStateOf(initialId == null)
    val original = mutableStateOf<CharacterCard?>(null)
    val saved = mutableStateOf(CharacterDraft())
    val draft = mutableStateOf(CharacterDraft())
    val sessions = mutableIntStateOf(0)
    val settings = mutableStateOf(CharacterSettings())
    val savedSettings = mutableStateOf(CharacterSettings())
    val importedTools = mutableStateOf(false)
    var settingsLoaded = initialId == null
    var tablesOpen by mutableStateOf(false)
    var directiveOpen by mutableStateOf(false)
    val expanded = mutableStateOf<CharacterField?>(null)
    val expandedOpening = mutableStateOf<CharacterOpeningEdit?>(null)
    var fullText by mutableStateOf<TextFieldValue?>(null)
}

@Composable
internal fun CharacterStateFields(
    value: CharacterStateDraft,
    tables: Result<List<StatusTableDef>>,
    onChange: (CharacterStateDraft) -> Unit,
    onDirective: () -> Unit,
    onTables: () -> Unit,
) {
    LedgerSection("状态栏")
    Row(Modifier.fillMaxWidth().toggleable(value.enabled, role = Role.Switch) { onChange(value.copy(enabled = it)) }
        .heightIn(min = 52.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        BasicText("启用状态更新", Modifier.weight(1f).padding(end = 8.dp), style = Ledger.body)
        SettingSwitch(value.enabled)
    }
    LedgerNote("启用后，收到回复时可能自动调用模型更新状态，产生额外费用。")
    if (value.enabled) {
        LedgerButtons {
            LedgerButton("正则模式", selected = value.mode == "regex") { onChange(value.copy(mode = "regex")) }
            LedgerButton("指令模式", selected = value.mode == "directive") { onChange(value.copy(mode = "directive")) }
        }
        when (value.mode) {
            "regex" -> LedgerNote("使用下方「正文正则」中的提取规则识别变化。")
            "directive" -> {
                Column(Modifier.semantics { isTraversalGroup = true }) {
                    LedgerField("状态更新指令", value.directive.orEmpty(), { onChange(value.copy(directive = it)) },
                        hint = "说明如何根据回复更新状态。留空使用默认指令。", onExpand = onDirective)
                }
                if (value.directive.orEmpty().length > 20_000)
                    BasicText("指令最多 20000 个字符", style = Ledger.error)
            }
            else -> BasicText("无法识别原来的更新模式。请选择正则模式或指令模式。", style = Ledger.error)
        }
    } else {
        LedgerNote("关闭后保留配置，新会话仍会复制初始表。")
    }
    val initial = tables.getOrNull()
    if (initial == null) {
        BasicText(tables.exceptionOrNull()?.message ?: "无法读取初始状态表", style = Ledger.error)
        LedgerNote("已保留原始数据。请检查表格后再编辑。")
    } else {
        LedgerRow("编辑初始状态栏", if (initial.isEmpty()) "新建表格，设置新会话的初始值"
            else "${initial.size} 张表 · ${initial.sumOf { it.rows.size }} 行 · 仅用于新会话", onClick = onTables)
    }
}
