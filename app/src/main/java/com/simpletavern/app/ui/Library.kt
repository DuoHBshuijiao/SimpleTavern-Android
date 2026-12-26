@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.simpletavern.app.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.stage.pages.thumbnail
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.*
import java.time.format.DateTimeFormatter

internal data class Library(
    val characters: List<CharacterCard>,
    val chats: List<ChatSession>,
    val personas: List<UserPersona>,
    val defaultId: String?,
) {
    val defaultPersona = personas.find { it.id == defaultId }
    val charactersById = characters.associateBy { it.id }
    val history = chats.filterNot { it.isGroup }.groupBy { it.characterId }
    val groups = chats.filter { it.isGroup }
    fun groupOwner(chat: ChatSession) = charactersById[chat.characterId]
        ?: chat.memberIds.firstNotNullOfOrNull { charactersById[it] }
        ?: CharacterCard(chat.characterId, "已移除的角色", createdAt = chat.createdAt, updatedAt = chat.updatedAt)
    companion object {
        suspend fun read(core: SimpleTavernCore) = withContext(Dispatchers.IO) {
            val chats = core.listChats().sortedByDescending { time(it.updatedAt) }
            val last = chats.filterNot { it.isGroup }.distinctBy { it.characterId }.associate { it.characterId to time(it.updatedAt) }
            Library(core.listCharacters().sortedByDescending { last[it.id] ?: Instant.EPOCH }, chats,
                core.listPersonas(), core.getSettings().selectedPersonaId)
        }
    }
}

private fun time(value: String) = runCatching { Instant.parse(value) }.getOrDefault(Instant.EPOCH)
private fun date(value: String): String {
    val local = time(value).atZone(ZoneId.systemDefault())
    val today = LocalDate.now()
    return when (local.toLocalDate()) {
        today -> local.format(DateTimeFormatter.ofPattern("HH:mm"))
        today.minusDays(1) -> "昨天"
        else -> local.format(DateTimeFormatter.ofPattern(if (local.year == today.year) "M月d日" else "yyyy/M/d"))
    }
}

@Composable
internal fun Glyph(id: Int, color: Color = Ledger.muted, size: Int = 20) {
    Image(painterResource(id), null, Modifier.size(size.dp), colorFilter = ColorFilter.tint(color))
}

@Composable
internal fun IconAction(id: Int, label: String, color: Color = Ledger.muted, action: () -> Unit) {
    Box(Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)).clickable(
        onClickLabel = label, role = Role.Button, onClick = action
    ).semantics { contentDescription = label }, contentAlignment = Alignment.Center) { Glyph(id, color) }
}

@Composable
internal fun Line(text: String, style: TextStyle, modifier: Modifier = Modifier) =
    BasicText(text, modifier, style, maxLines = 1, overflow = TextOverflow.Ellipsis)

internal val LocalCore = staticCompositionLocalOf<SimpleTavernCore?> { null }

@Composable
internal fun Avatar(name: String, path: String?, size: Int, previewable: Boolean = true) {
    val core = LocalCore.current
    var preview by remember(path) { mutableStateOf(false) }
    val image by key(path) { produceState<ImageBitmap?>(null, core, path) {
        value = if (path == null || core == null) null else withContext(Dispatchers.IO) { thumbnail(core, path) }
    } }
    val tap = if (previewable && path != null && image != null && core != null) {
        if (preview) com.simpletavern.app.stage.pages.AvatarPreview(core, path, name) { preview = false }
        Modifier.clickable(onClickLabel = "查看${name}的头像") { preview = true }
    } else Modifier
    val colors = listOf(0xFF824E67, 0xFF3C686A, 0xFF615787, 0xFF875A43, 0xFF405D7E)
    val tint = Color(colors[Math.floorMod(name.hashCode(), colors.size)])
    Box(Modifier.size(size.dp).clip(RoundedCornerShape((size * .3f).dp)).background(tint).then(tap), contentAlignment = Alignment.Center) {
        image?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            ?: BasicText(name.trim().take(1).uppercase(), style = TextStyle(color = Color.White,
                fontWeight = FontWeight.Medium, fontSize = (size * .44f).sp))
    }
}

@Composable
internal fun LibraryPane(
    library: Library, selected: CharacterCard?, current: String?, stories: Map<String, String>,
    onCharacter: (CharacterCard) -> Unit, onCharacterMenu: (CharacterCard) -> Unit,
    onOpen: (String) -> Unit, onChatMenu: (ChatSession) -> Unit, onNew: () -> Unit,
    onAdd: () -> Unit, onCard: () -> Unit, onPersona: () -> Unit, onImport: () -> Unit, onModel: () -> Unit,
    onSearch: () -> Unit, onSettings: () -> Unit, modifier: Modifier = Modifier, drafted: Set<String> = emptySet(),
    showGroups: Boolean = false, onGroups: (Boolean) -> Unit = {}, onCreateGroup: () -> Unit = {},
    rounds: Map<String, GroupGenerationProgress> = emptyMap(),
) {
    val history = library.history[selected?.id].orEmpty()
    val groupsAvailable = library.groups.isNotEmpty() || library.characters.size >= 2
    val groupTab = groupsAvailable && showGroups
    val tabs: @Composable () -> Unit = {
        if (groupsAvailable) Row(Modifier.fillMaxWidth().padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (groups in listOf(false, true)) {
                val chosen = groups == groupTab
                val caption = if (groups) "群聊" else "角色列表"
                val tone by animateColorAsState(if (chosen) Ledger.accent else Ledger.muted, tween(150), label = "列表标签")
                Column(Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp))
                    .clickable(role = Role.Tab) { onGroups(groups) }
                    .semantics { this.selected = chosen },
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Line(caption, Ledger.body.copy(color = tone, fontWeight = FontWeight.SemiBold))
                    val underline by animateColorAsState(if (chosen) Ledger.accent else Color.Transparent,
                        tween(150), label = "当前标签")
                    Spacer(Modifier.padding(top = 4.dp).height(2.dp).width(24.dp)
                        .background(underline, RoundedCornerShape(2.dp)))
                }
            }
            IconAction(R.drawable.ic_plus, if (groupTab) "新建群聊" else "新建角色", Ledger.accent,
                if (groupTab) onCreateGroup else onAdd)
        } else SectionHeader("角色列表", "新建角色", false, onAdd)
    }
    val heading: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Line("SimpleTavern", Ledger.title, Modifier.weight(1f).padding(start = 4.dp))
            IconAction(R.drawable.ic_search, "搜索全部会话", action = onSearch)
            IconAction(R.drawable.ic_settings, "设置", action = onSettings)
        }
        val persona = library.defaultPersona
        Row(Modifier.fillMaxWidth().padding(top = 6.dp).clip(RoundedCornerShape(12.dp))
            .background(Ledger.field).clickable(onClick = onPersona).padding(12.dp, 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Avatar(persona?.name ?: "我", persona?.avatarRelativePath, 32)
            Line("我的身份", Ledger.note)
            Line(persona?.name ?: "设置身份", Ledger.action, Modifier.weight(1f))
            Glyph(R.drawable.ic_chevron_down, size = 16)
        }
    }
    val panel = if (LocalHasBackdrop.current) Ledger.panel.copy(alpha = .74f) else Ledger.panel
    BoxWithConstraints(modifier.background(panel, RoundedCornerShape(20.dp)).padding(horizontal = 14.dp)) {
        if (groupTab) {
            val rows = library.groups
            val list = rememberLazyListState()
            val scrollingHeader = maxHeight < 460.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
            LaunchedEffect(current, scrollingHeader) {
                val index = rows.indexOfFirst { it.id == current }
                if (index > 0 && list.layoutInfo.visibleItemsInfo.none { it.key == "group:" + current }) {
                    list.scrollToItem(if (scrollingHeader) index + 1 else index)
                }
            }
            Column(Modifier.fillMaxSize()) {
                if (!scrollingHeader) { heading(); tabs() }
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, verticalArrangement = Arrangement.spacedBy(6.dp),
                    contentPadding = PaddingValues(bottom = 14.dp)) {
                    if (scrollingHeader) item("group-heading") { Column { heading(); tabs() } }
                    if (rows.isEmpty()) item {
                        Column(Modifier.fillMaxWidth().padding(6.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            BasicText("让几位角色一起聊天", style = Ledger.title)
                            LedgerNote("选择两位或更多角色，安排发言顺序。也可以从单聊的会话设置中复制为群聊。")
                            LedgerButton("创建第一个群聊", selected = true, onClick = onCreateGroup)
                        }
                    }
                    items(rows, key = { "group:" + it.id }) { chat ->
                        val progress = rounds[chat.id]
                        val icons = remember(library, chat.memberIds) { chat.memberIds.take(4).mapNotNull { library.charactersById[it] } }
                        val title = chat.title.ifBlank { "未命名群聊" }
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                            .background(if (chat.id == current) Ledger.highlight else Ledger.ink.copy(alpha = .035f))
                            .combinedClickable(onClick = { onOpen(chat.id) }, onLongClick = { onChatMenu(chat) })
                            .padding(start = 10.dp, top = 10.dp, bottom = 10.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            GroupPortrait(icons)
                            Column(Modifier.weight(1f).padding(horizontal = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Line(title, Ledger.body.copy(fontWeight = FontWeight.SemiBold,
                                    color = if (chat.id == current) Ledger.accent else Ledger.ink))
                                val hint = when {
                                    progress?.paused == true -> "已暂停"
                                    progress?.pauseRequested == true -> "即将暂停"
                                    progress != null -> "正在发言"
                                    chat.id in drafted -> "草稿"
                                    else -> "${chat.memberIds.size} 人"
                                }
                                val names = remember(chat.memberIds, library) {
                                    chat.memberIds.take(5).joinToString("、") { library.charactersById[it]?.name ?: "已移除" }
                                }
                                Line("$hint · $names", if (progress != null || chat.id in drafted)
                                    Ledger.note.copy(color = Ledger.accent) else Ledger.note)
                            }
                            Line(date(chat.updatedAt), Ledger.note.copy(fontSize = 12.sp))
                            IconAction(R.drawable.ic_ellipsis, "${title}的会话操作") { onChatMenu(chat) }
                        }
                    }
                }
            }
            return@BoxWithConstraints
        }
        if (selected == null) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                heading()
                Column(Modifier.fillMaxWidth().padding(6.dp, 24.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    BasicText("开始第一段对话", style = Ledger.title)
                    BasicText("先创建角色，或导入已有的角色和会话。", style = Ledger.body.copy(color = Ledger.muted))
                    LedgerButton("新建角色", selected = true, onClick = onAdd)
                    Spacer(Modifier.height(6.dp))
                    Box(Modifier.fillMaxWidth().height(1.dp).background(Ledger.rule))
                    EntryAction(R.drawable.ic_contact, "导入角色卡", "SillyTavern PNG 或 JSON", onCard)
                    EntryAction(R.drawable.ic_folder_input, "导入或恢复", "桌面端 ZIP、RikkaHub 或原生备份", onImport)
                    EntryAction(R.drawable.ic_settings, "模型预设", "配置连接、模型和 API Key", onModel)
                }
            }
            return@BoxWithConstraints
        }

        fun LazyListScope.characters(choose: (CharacterCard) -> Unit) {
            items(library.characters, key = { "character:" + it.id }) { character ->
                val picked = character.id == selected.id
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .background(if (picked) Ledger.highlight else Ledger.ink.copy(alpha = .035f))
                    .combinedClickable(onClick = { choose(character) }, onLongClick = { onCharacterMenu(character) })
                    .padding(start = 12.dp, top = 10.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Avatar(character.name, character.avatarRelativePath, 46)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Line(character.name, Ledger.body.copy(fontWeight = FontWeight.SemiBold,
                            color = if (picked) Ledger.accent else Ledger.ink))
                        val preview = character.description.trimStart().take(90).substringBefore('\n')
                        Line(preview.ifBlank { "${library.history[character.id].orEmpty().size} 个会话" }, Ledger.note)
                    }
                    IconAction(R.drawable.ic_ellipsis, "${character.name}的角色操作") { onCharacterMenu(character) }
                }
            }
        }
        fun LazyListScope.sessions() {
            if (history.isEmpty()) item { LedgerNote("还没有与${selected.name}的会话") }
            items(history, key = { "chat:" + it.id }) { chat ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                    .background(if (chat.id == current) Ledger.highlight else Color.Transparent)
                    .combinedClickable(onClick = { onOpen(chat.id) }, onLongClick = { onChatMenu(chat) })
                    .padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Glyph(R.drawable.ic_messages_square, size = 17)
                    Column(Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 6.dp)) {
                        Line(chat.title.ifBlank { "新会话" }, Ledger.body.copy(color = if (chat.id == current) Ledger.accent else Ledger.ink))
                        stories[chat.overrides.scenarioId]?.let { name ->
                            Line(name, Ledger.note.copy(color = Ledger.accent, fontSize = 12.sp))
                        }
                    }
                    if (chat.id in drafted) Line("草稿", Ledger.note.copy(color = Ledger.accent, fontSize = 12.sp))
                    else Line(date(chat.updatedAt), Ledger.note.copy(fontSize = 12.sp))
                    IconAction(R.drawable.ic_ellipsis, "${chat.title}的会话操作") { onChatMenu(chat) }
                }
            }
        }
        val list = rememberLazyListState()
        val spacing = Arrangement.spacedBy(6.dp)
        // Small landscape windows and large accessibility type need one continuous scroll range.
        if (maxHeight < 460.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)) {
            val scope = rememberCoroutineScope()
            LazyColumn(Modifier.fillMaxSize(), state = list, verticalArrangement = spacing) {
                item { Column { heading(); tabs() } }
                characters {
                    onCharacter(it)
                    scope.launch { list.scrollToItem(library.characters.size + 1) }
                }
                item { SectionHeader("历史会话 · ${selected.name}", "新建会话", true, onNew) }
                sessions()
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                heading()
                tabs()
                LaunchedEffect(selected.id) {
                    if (list.layoutInfo.visibleItemsInfo.none { it.key == "character:" + selected.id }) {
                        list.scrollToItem(library.characters.indexOfFirst { it.id == selected.id }.coerceAtLeast(0))
                    }
                }
                LazyColumn(Modifier.weight(1f, fill = false), state = list, verticalArrangement = spacing) {
                    characters(onCharacter)
                }
                Spacer(Modifier.height(14.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(Ledger.rule))
                SectionHeader("历史会话", "新建会话", true, onNew)
                key(selected.id) {
                    LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 14.dp)) { sessions() }
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String, button: String, primary: Boolean, action: () -> Unit) {
    Row(Modifier.padding(vertical = 4.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Line(title, Ledger.body.copy(fontWeight = FontWeight.SemiBold), Modifier.weight(1f).padding(start = 4.dp))
        val tint = if (primary) Ledger.onAction else Ledger.accent
        Box(Modifier.heightIn(min = 48.dp).clickable(role = Role.Button, onClick = action), contentAlignment = Alignment.Center) {
            Row(Modifier.background(if (primary) Ledger.actionFill else Color.Transparent, RoundedCornerShape(10.dp))
                .padding(10.dp, 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Glyph(R.drawable.ic_plus, tint, 16)
                Line(button, Ledger.action.copy(color = tint), Modifier.padding(start = 4.dp))
            }
        }
    }
}

@Composable
private fun EntryAction(icon: Int, title: String, detail: String, action: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = action).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Glyph(icon, Ledger.accent)
        Column(Modifier.weight(1f)) {
            BasicText(title, style = Ledger.body)
            BasicText(detail, style = Ledger.note)
        }
        Glyph(R.drawable.ic_chevron_right, size = 16)
    }
}
