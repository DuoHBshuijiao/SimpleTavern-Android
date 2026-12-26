package com.simpletavern.app.stage.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.ui.Avatar
import com.simpletavern.app.ui.Glyph
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private fun Exception.detailsError(): String = when (this) {
    is StError.Conflict, is StError.Validation -> message ?: "当前消息已变化，请重新打开"
    is StError.NotFound -> "消息已删除，或该版本已不可用"
    else -> "暂时无法读写这条消息，请重试"
}

@Composable
fun MessageDetailsPage(
    core: SimpleTavernCore, chatId: String, nodeId: String, candidateId: String,
    onSaved: () -> Unit, onClose: () -> Unit,
) {
    key(chatId, nodeId, candidateId) {
        var details by remember { mutableStateOf<SimpleTavernCore.MessageDetails?>(null) }
        var failure by remember { mutableStateOf<String?>(null) }
        var request by remember { mutableIntStateOf(0) }
        LaunchedEffect(core, request) {
            failure = null
            try {
                details = core.messageDetails(chatId, nodeId, candidateId)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { failure = e.detailsError() }
        }
        val initial = details
        if (initial == null) {
            LedgerPage("编辑发言方与思考", null, onClose) {
                LedgerNote(failure ?: "正在读取消息…")
                if (failure != null) LedgerButton("重试") { request++ }
            }
        } else {
            val generating by remember(core, chatId) {
                core.observeActiveTasks().map { tasks ->
                    tasks.any { it.chatId == chatId && (it.kind == TaskKind.CHAT_GENERATION || it.kind == TaskKind.GROUP_GENERATION) }
                }.distinctUntilChanged()
            }.collectAsState(initial = true)
            DetailsEditor(initial, generating, onClose, onSaved) { role, thought ->
                core.editMessageDetails(chatId, nodeId, initial, role, thought)
            }
        }
    }
}

@Composable
private fun DetailsEditor(
    initial: SimpleTavernCore.MessageDetails, generating: Boolean, onClose: () -> Unit,
    onSaved: () -> Unit, save: suspend (ChatRole, String) -> Unit,
) {
    val original = initial.selected
    val start = original.reasoningContent.orEmpty()
    var role by remember { mutableStateOf(original.role) }
    var thought by remember { mutableStateOf(TextFieldValue(start, TextRange(start.length))) }
    var expanded by remember { mutableStateOf<TextFieldValue?>(null) }
    var saving by remember { mutableStateOf(false) }
    var confirmClose by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val dirty = role != original.role || thought.text != start
    val enabled = !generating && !saving
    // Keep private text and selection in memory. Discarding the full editor restores the inline draft.
    if (expanded != null && !generating) {
        FullEditor("思考内容", thought.text, onDone = { text ->
            thought = TextFieldValue(text, expanded?.selection ?: TextRange(text.length))
            expanded = null
        }, onClose = { expanded = null }, saveLabel = "完成", restored = expanded, onField = { expanded = it })
        return
    }
    LaunchedEffect(generating) {
        if (generating) {
            expanded?.let { thought = it.copy(composition = null) }
            expanded = null
        }
    }
    fun close() {
        if (saving) return
        if (generating && dirty) confirmClose = true else onClose()
    }
    fun commit() {
        if (generating || saving || !dirty) return
        saving = true
        failure = null
        scope.launch {
            try {
                save(role, thought.text)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                failure = e.detailsError()
                return@launch
            } finally { saving = false }
            onSaved()
        }
    }
    LedgerPage("编辑发言方与思考", "仅修改当前版本 · ${initial.index + 1} / ${initial.count}",
        { close() }, dirty = dirty && enabled, onSave = { commit() }) {
        if (saving) LedgerNote("正在保存…")
        if (generating) LedgerNote("正在生成回复，结束后可继续编辑。")
        failure?.let { BasicText(it, style = Ledger.note.copy(color = Ledger.red)) }
        if (confirmClose) LedgerConfirm("放弃未保存的更改？", "不保存", onYes = onClose, onNo = { confirmClose = false })
        if (original.content.isNotBlank()) {
            BasicText(original.content, Modifier.fillMaxWidth().background(Ledger.field, RoundedCornerShape(12.dp))
                .padding(12.dp), Ledger.note, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        LedgerSection("发言方")
        LedgerButtons {
            for ((choice, label) in listOf(ChatRole.system to "系统", ChatRole.assistant to "角色", ChatRole.user to "用户")) {
                val actor = when (choice) {
                    ChatRole.user -> initial.user
                    ChatRole.assistant -> initial.character
                    else -> null
                }
                val same = original.role == choice
                val name = original.senderName?.takeIf { same } ?: actor?.name ?: label
                val avatar = original.senderAvatar?.takeIf { same } ?: actor?.avatar
                val available = enabled && initial.roleLock == null && (choice != ChatRole.assistant || actor != null)
                SpeakerChoice(label, name, avatar, choice == ChatRole.system, role == choice, available) { role = choice }
            }
        }
        initial.roleLock?.let { LedgerNote(it) }
        val signature = when {
            role == ChatRole.system -> null
            role == original.role && !original.senderName.isNullOrBlank() -> original.senderName
            role == ChatRole.user -> initial.user.name
            else -> initial.character?.name
        }
        if (signature != null) LedgerNote("署名 · $signature")
        LedgerSection("思考内容")
        Row(verticalAlignment = Alignment.CenterVertically) {
            val seconds = original.reasoningDurationSec
            LedgerNote(if (seconds == null) "${thought.text.length} 字" else "${thought.text.length} 字 · 原用时 $seconds 秒",
                Modifier.weight(1f))
            LedgerButton("全屏编辑", enabled = enabled) { expanded = thought.copy(composition = null) }
        }
        Box(Modifier.fillMaxWidth().padding(top = 6.dp).background(Ledger.field, RoundedCornerShape(12.dp)).padding(12.dp)) {
            if (thought.text.isEmpty()) BasicText("可留空", style = Ledger.body.copy(color = Ledger.muted))
            BasicTextField(thought, { thought = it }, readOnly = !enabled, textStyle = Ledger.body,
                cursorBrush = SolidColor(Ledger.accent), minLines = 6, maxLines = 14,
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "思考内容" })
        }
    }
}

@Composable
private fun SpeakerChoice(
    label: String, name: String, avatar: String?, system: Boolean, picked: Boolean, enabled: Boolean, choose: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    val tint = when { picked -> Ledger.accent; !enabled -> Ledger.muted; else -> Ledger.ink }
    Row(Modifier.heightIn(min = 48.dp).clip(shape)
        .background(if (picked) Ledger.highlight else Ledger.field)
        .border(1.dp, if (picked) Ledger.accent else Ledger.rule, shape)
        .selectable(picked, enabled, Role.RadioButton, choose).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (system) Glyph(R.drawable.ic_settings, tint) else Avatar(name, avatar, 20)
        BasicText(label, style = Ledger.label.copy(color = tint))
    }
}
