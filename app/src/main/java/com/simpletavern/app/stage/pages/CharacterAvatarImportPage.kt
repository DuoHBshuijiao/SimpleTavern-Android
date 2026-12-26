package com.simpletavern.app.stage.pages

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.ui.Avatar
import com.simpletavern.core.api.CharacterAvatarPreview
import com.simpletavern.core.api.CharacterCardImportDraft
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.CharacterCard
import com.simpletavern.core.model.StError
import kotlinx.coroutines.*

@Composable
internal fun CharacterAvatarImportPage(core: SimpleTavernCore, draft: CharacterCardImportDraft,
                                      onDone: (String) -> Unit, onBack: () -> Unit) {
    key(core, draft) { AvatarContents(core, draft, onDone, onBack) }
}

@Composable
private fun AvatarContents(core: SimpleTavernCore, draft: CharacterCardImportDraft,
                           onDone: (String) -> Unit, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val list = rememberLazyListState()
    var query by remember { mutableStateOf("") }
    var avatar by remember { mutableStateOf<CharacterAvatarPreview?>(null) }
    var targets by remember { mutableStateOf<List<CharacterCard>?>(null) }
    var selected by remember { mutableStateOf<CharacterCard?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    var stale by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(reload) {
        error = null
        try {
            if (avatar == null) avatar = core.previewCharacterAvatar(draft)
            targets = withContext(Dispatchers.IO) { core.listCharacters() }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            error = if (avatar == null) (e as? StError.Validation)?.message ?: "无法读取卡内头像。"
            else "无法读取角色列表，请稍后重试。"
        }
    }
    val image = avatar
    val rows = targets
    val target = selected
    fun cancel() {
        if (saving) return
        if (selected == null) { onBack(); return }
        selected = null
        error = null
        if (stale) { stale = false; targets = null; reload++ }
    }
    if (image == null || rows == null) {
        LedgerPage("只用头像", "从角色卡提取图片", { onBack() }) {
            val problem = error
            if (problem == null) LedgerNote("正在读取头像和角色…")
            else {
                BasicText(problem, style = Ledger.error)
                LedgerButtons {
                    LedgerButton("返回角色卡", onClick = onBack)
                    if (image != null) LedgerButton("重新读取") { reload++ }
                }
            }
        }
        return
    }
    val duplicateNames = remember(rows) {
        rows.groupingBy { it.displayName() }.eachCount().filterValues { it > 1 }.keys
    }
    if (target != null) {
        LedgerPage("只用头像", "确认目标角色", { cancel() }) {
            val replacing = target.avatarRelativePath != null
            LedgerSection(target.displayName())
            LedgerNote(target.origin(duplicateNames))
            Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
                    Avatar(target.name, target.avatarRelativePath, 88)
                    LedgerNote(if (replacing) "当前头像" else "尚无头像")
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
                    CardImage(image, 88)
                    LedgerNote("新头像")
                }
            }
            LedgerNote("只更新这个角色的头像。角色资料、聊天、世界书和情景记忆都会保留。")
            if (replacing) LedgerNote("历史消息已使用的旧头像会保留。")
            error?.let { BasicText(it, style = Ledger.error) }
            LedgerButtons {
                if (!stale) LedgerButton(if (saving) "正在保存…" else if (replacing) "确认替换" else "确认设置",
                    enabled = !saving, danger = replacing, selected = !replacing) {
                    if (saving || stale) return@LedgerButton
                    saving = true
                    error = null
                    scope.launch {
                        try {
                            core.commitCharacterAvatar(image, target)
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) {
                            stale = e is StError.Conflict || e is StError.NotFound
                            error = if (stale) "角色已更改或删除，请重新选择。" else "头像保存失败，请检查存储空间后重试。"
                            saving = false
                            return@launch
                        }
                        onDone(target.id)
                    }
                }
                LedgerButton(if (stale) "重新选择" else "取消", enabled = !saving) { cancel() }
            }
        }
        return
    }
    val visible = remember(rows, query) {
        val filter = query.trim()
        if (filter.isEmpty()) rows else rows.filter { it.name.contains(filter, ignoreCase = true) }
    }
    LaunchedEffect(query) { if (query.isNotEmpty()) list.scrollToItem(0) }
    LedgerPage("只用头像", "选择已有角色", { cancel() }, scrollContent = false) {
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 36.dp)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
                    CardImage(image, 84)
                    Column(Modifier.padding(start = 12.dp).weight(1f)) {
                        BasicText("卡内头像", style = Ledger.section)
                        LedgerNote("只保存图片，不导入角色资料和世界书。")
                    }
                }
                if (rows.isNotEmpty()) {
                    LedgerSection("选择目标角色")
                    if (rows.size > 6) LedgerField("查找角色", query, { query = it }, "输入角色名", singleLine = true)
                }
            }
            if (visible.isEmpty()) item {
                if (rows.isEmpty()) {
                    LedgerNote("还没有可设置头像的角色。请先创建角色，或返回导入完整角色卡。")
                    LedgerButton("返回角色卡", onClick = onBack)
                } else LedgerNote("没有匹配的角色。")
            }
            items(visible, key = { it.id }) { card ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .clickable(role = Role.Button) { focus.clearFocus(); selected = card }
                    .padding(vertical = 10.dp, horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Avatar(card.name, card.avatarRelativePath, 46, previewable = false)
                    Column(Modifier.padding(start = 12.dp).weight(1f)) {
                        BasicText(card.displayName(), style = Ledger.body, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val status = if (card.avatarRelativePath == null) "尚无头像" else "已有头像"
                        BasicText("${card.origin(duplicateNames)} · $status", style = Ledger.note)
                    }
                }
            }
        }
    }
}

private fun CharacterCard.displayName() = name.trim().ifEmpty { "未命名角色" }
private fun CharacterCard.origin(duplicateNames: Set<String>): String {
    val source = when (sourceNamespace?.substringBefore(':')) {
        null -> "本机角色"
        "rikka_hub" -> "来自 RikkaHub"
        "simple_tavern" -> "来自桌面端"
        else -> "导入角色"
    }
    return if (displayName() in duplicateNames) "$source · ${id.takeLast(8)}" else source
}

@Composable
private fun CardImage(image: CharacterAvatarPreview, side: Int) {
    val bitmap = remember(image) { image.bitmap.asImageBitmap() }
    Image(bitmap, "新头像预览", Modifier.size(side.dp).clip(RoundedCornerShape((side * .3f).dp))
        .background(Ledger.field), contentScale = ContentScale.Crop)
}
