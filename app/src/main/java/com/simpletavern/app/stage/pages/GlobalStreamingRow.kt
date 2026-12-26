package com.simpletavern.app.stage.pages

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.Ledger
import com.simpletavern.app.stage.ledger.LedgerButton
import com.simpletavern.app.stage.ledger.LedgerNote
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.StError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun GlobalStreamingRow(core: SimpleTavernCore) {
    var current by remember(core) { mutableStateOf<Boolean?>(null) }
    var saving by remember(core) { mutableStateOf(false) }
    var problem by remember(core) { mutableStateOf<String?>(null) }
    var attempt by remember(core) { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(core, attempt) {
        try {
            current = core.globalStreaming()
        } catch (ex: CancellationException) {
            throw ex
        } catch (_: Exception) {
            problem = "无法读取流式设置"
        }
    }
    val enabled = current == true
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
            .toggleable(value = enabled, enabled = current != null && !saving, role = Role.Switch) { next ->
                val previous = current ?: return@toggleable
                if (saving || next == previous) return@toggleable
                saving = true
                problem = null
                scope.launch {
                    try {
                        current = withContext(NonCancellable) { core.saveGlobalStreaming(next, previous) }
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (_: StError.Conflict) {
                        current = null
                        problem = "流式设置已在其他位置更改，请核对最新状态。"
                        attempt++
                    } catch (_: Exception) {
                        problem = "保存失败，请重试。"
                    } finally {
                        saving = false
                    }
                }
            }
            .heightIn(min = 60.dp).padding(horizontal = 8.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            BasicText("流式传输", style = Ledger.body)
            val description = when {
                current == null -> if (problem == null) "正在读取…" else "暂时不可用"
                saving -> "正在保存…"
                enabled -> "边生成边显示"
                else -> "生成完成后一次显示"
            }
            BasicText(description, style = Ledger.note, modifier = Modifier.padding(top = 2.dp))
        }
        if (current != null) {
            SettingSwitch(enabled)
        }
    }
    problem?.let {
        BasicText(it, style = Ledger.error, modifier = Modifier.padding(horizontal = 8.dp))
        if (current == null) LedgerButton("重新读取") { problem = null; attempt++ }
    }
    LedgerNote("下次请求生效。会话、预设和连接中的单独设置优先，导入来源沿用自身设置。")
    if (current == false) LedgerNote("ChatGPT 订阅连接始终流式返回，Codex 后端不支持关闭。")
}


@Composable
internal fun SettingSwitch(enabled: Boolean) {
    val fill by animateColorAsState(if (enabled) Ledger.actionFill else Ledger.field, tween(140), label = "开关颜色")
    val position by animateDpAsState(if (enabled) 23.dp else 3.dp, tween(140), label = "开关位置")
    Box(Modifier.size(48.dp, 28.dp).background(fill, CircleShape)) {
        Box(Modifier.offset(x = position, y = 3.dp).size(22.dp)
            .background(if (enabled) Ledger.onAction else Ledger.muted, CircleShape))
    }
}
