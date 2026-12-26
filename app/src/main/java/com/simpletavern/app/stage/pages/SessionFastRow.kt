package com.simpletavern.app.stage.pages

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.ui.Glyph
import com.simpletavern.core.api.FastChoice
import com.simpletavern.core.api.SessionFastMode
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.StError
import kotlinx.coroutines.*

/** Shared by the conversation settings and the current session's model picker. */
@Composable
internal fun SessionFastRow(core: SimpleTavernCore, chatId: String, refreshKey: Any? = null) =
    key(core, chatId, refreshKey) {
        val scope = rememberCoroutineScope()
        var state by remember { mutableStateOf<SessionFastMode?>(null) }
        var revision by remember { mutableIntStateOf(0) }
        var open by remember { mutableStateOf(false) }
        var saving by remember { mutableStateOf(false) }
        var pending by remember { mutableStateOf<FastChoice?>(null) }
        var error by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(revision) {
            error = null
            try {
                state = withContext(Dispatchers.IO) { core.fastModeState(chatId) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "无法读取 Fast 设置。" }
        }
        val value = state
        fun save(next: FastChoice) {
            val before = value ?: return
            if (saving || next == before.choice) return
            error = null
            pending = null
            saving = true
            scope.launch {
                try {
                    state = withContext(NonCancellable + Dispatchers.IO) { core.setSessionFastMode(before, next) }
                } catch (e: CancellationException) { throw e }
                catch (_: StError.Conflict) {
                    state = null
                    error = "设置已变化，请重新读取后再选择。"
                } catch (_: Exception) { error = "Fast 设置未保存，请检查连接。" }
                finally { saving = false }
            }
        }
        val summary = when {
            saving -> "正在保存…"
            value == null -> if (error == null) "正在读取…" else "暂时不可用"
            value.overriddenMembers > 0 && value.followingMembers == 0 -> "全部成员单独设置"
            value.choice == FastChoice.ON && value.enabled == null -> "已请求 · 请检查模型或连接"
            value.choice == FastChoice.OFF -> "此会话关闭"
            value.needsCredential -> "请先配置连接凭据"
            value.enabled == true -> if (value.choice == FastChoice.ON) "已请求 · 可能额外计费" else "跟随默认 · 已请求"
            value.models.isEmpty() -> "请先检查模型和连接"
            !value.canEnable -> "当前模型或连接不支持"
            else -> "跟随默认 · 关闭"
        }
        Row(Modifier.fillMaxWidth().clickable(role = Role.Button, enabled = !saving,
            onClickLabel = if (open) "收起 Fast 设置" else "展开 Fast 设置") {
            open = !open
            pending = null
        }.heightIn(min = 48.dp).padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                BasicText("Fast 模式", style = Ledger.body)
                BasicText(summary, style = if (value?.enabled == true) Ledger.action else Ledger.note,
                    modifier = Modifier.padding(top = 2.dp))
            }
            Glyph(if (open) R.drawable.ic_chevron_down else R.drawable.ic_chevron_right, size = 17)
        }
        AnimatedVisibility(open, enter = expandVertically(tween(155)) + fadeIn(tween(130)),
            exit = shrinkVertically(tween(140)) + fadeOut(tween(100))) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
                error?.let { BasicText(it, style = Ledger.error) }
                if (error != null) LedgerButton("重新读取") { state = null; pending = null; revision++ }
                if (value != null) {
                    if (value.models.isNotEmpty()) LedgerNote(value.models.joinToString("、", limit = 3).take(180))
                    if (value.overriddenMembers + value.followingMembers > 0)
                        LedgerNote("${value.followingMembers} 位成员跟随会话，${value.overriddenMembers} 位单独设置。")
                    if (value.canEnable || value.enabled == true || value.inheritedRequestsFast) {
                        LedgerNote("请求优先处理，可能按普通档的约 2 倍或更高计费，实际以供应商账单为准。下次生成生效。")
                    } else if (value.overriddenMembers == 0 || value.followingMembers != 0) {
                        LedgerNote("需使用支持 Fast 的模型和已配置凭据的官方连接。群聊中，所有跟随的成员都需支持。")
                    }
                    if (value.enabled == true && !value.canDisable)
                        LedgerNote("连接已指定服务档位，请在预设或连接中更改。")
                    if (value.choice == FastChoice.ON && value.enabled == null)
                        LedgerNote("当前连接无法应用此设置。可恢复默认后再发消息。")
                    val confirm = pending
                    if (confirm == null) {
                        LedgerButtons {
                            for ((choice, label) in listOf(FastChoice.INHERIT to "跟随默认",
                                FastChoice.ON to "开启 Fast", FastChoice.OFF to "关闭 Fast")) {
                                val selected = choice == value.choice
                                val available = when (choice) {
                                    FastChoice.INHERIT -> true
                                    FastChoice.ON -> value.canEnable
                                    FastChoice.OFF -> value.canDisable
                                }
                                LedgerButton(label, selected = selected, enabled = !saving && (available || selected)) {
                                    if (!selected) {
                                        if (choice == FastChoice.ON || choice == FastChoice.INHERIT &&
                                            value.inheritedRequestsFast && value.enabled != true) pending = choice
                                        else save(choice)
                                    }
                                }
                            }
                        }
                    } else {
                        LedgerNote(if (confirm == FastChoice.ON) "为此会话开启 Fast？" else "恢复默认后将请求 Fast，继续吗？")
                        LedgerButtons {
                            LedgerButton("确认开启", selected = true) { save(confirm) }
                            LedgerButton("取消") { pending = null }
                        }
                    }
                }
            }
        }
    }
