@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package com.simpletavern.app.ui

import androidx.compose.foundation.*
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.saveable.rememberSaveable
import com.simpletavern.app.stage.pages.SessionSearchBar
import com.simpletavern.app.stage.pages.SearchHit
import com.simpletavern.app.stage.pages.AttachmentThumbnail
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.stage.session.*
import com.simpletavern.core.model.*
import kotlinx.coroutines.launch

internal data class FindRequest(val query: String = "", val candidateId: String? = null)

internal class ChatActions(
    val back: () -> Unit, val settings: () -> Unit, val search: () -> Unit,
    val editDraft: (TextFieldValue) -> Unit, val submit: () -> Unit, val model: () -> Unit,
    val memory: () -> Unit, val closeSearch: () -> Unit, val expand: () -> Unit, val recover: () -> Unit,
    val add: () -> Unit, val quick: () -> Unit, val remove: (AttachmentRef) -> Unit,
    val menu: (String) -> Unit, val version: (String, Int) -> Unit, val retry: () -> Unit,
    val attachments: (StageCard) -> Unit,
    val backLabel: String = "返回会话列表",
    val webAccess: () -> Unit = {}, val webEnabled: Boolean = false,
    val rounds: (Boolean) -> Unit = {}, val groupEdit: () -> Unit = {},
    val pause: (String, Boolean) -> Unit = { _, _ -> },
    val previewFile: (AttachmentRef) -> Unit = {}, val loadOlder: () -> Unit = {}, val retrySave: () -> Unit = {},
    val results: (() -> Unit)? = null, val resumeQuestion: () -> Unit = {}, val retryDelivery: () -> Unit = {},
)

@Composable
internal fun Conversation(
    chat: ChatSession, character: CharacterCard, persona: UserPersona?, cards: List<StageCard>,
    generating: Boolean, draft: TextFieldValue, files: List<AttachmentRef>, copying: Boolean,
    model: String, scenario: String?, summary: TaskStatus?, unsent: Int, find: FindRequest?, actions: ChatActions, modifier: Modifier = Modifier,
    hasOlder: Boolean = false, loadingOlder: Boolean = false, saveFailed: Boolean = false, deferredTool: String? = null, compact: Boolean = false, delivering: Boolean = false, uncertain: Boolean = false,
    jumpNodeId: String? = null, onJumped: (Boolean) -> Unit = {}, compressing: Boolean = false,
    members: Map<String, CharacterCard> = emptyMap(), progress: GroupGenerationProgress? = null, pureAi: Boolean = false,
    stateStrip: @Composable () -> Unit = {},
) {
    val state = rememberLazyListState()
    val scope = rememberCoroutineScope()
    // With a reverse list, offset zero anchors the end. Open long replies at their first line.
    var entering by rememberSaveable { mutableStateOf(true) }
    var hit by remember(find) { mutableStateOf<SearchHit?>(null) }
    var locate by remember(find) { mutableIntStateOf(0) }
    val nearStart by remember(state) {
        derivedStateOf {
            val layout = state.layoutInfo
            val last = layout.visibleItemsInfo.lastOrNull()?.index
            last != null && last >= layout.totalItemsCount - 7
        }
    }
    LaunchedEffect(nearStart, hasOlder, find, cards.firstOrNull()?.key) {
        if (nearStart && hasOlder && !loadingOlder && find == null && jumpNodeId == null) actions.loadOlder()
    }
    val selected = hit?.takeIf { result ->
        val card = cards.getOrNull(result.card) ?: return@takeIf false
        result.version in card.texts.indices && card.candidateIds.getOrNull(result.version) == result.candidateId
    }
    val currentVersion = selected?.let { cards[it.card].version }
    val selectedText = selected?.let {
        val card = cards[it.card]
        (if (it.original) card.rawTexts else card.texts).getOrNull(it.version)
    }
    val anchor = remember(selected, currentVersion, selectedText, locate) { selected?.let { HitAnchor() } }
    val viewport = remember(state) { ReadingViewport() }
    TrackReading(state, viewport, cards, selected, anchor, jumpNodeId, hasOlder || loadingOlder, onJumped)
    LaunchedEffect(Unit) {
        if (!entering) return@LaunchedEffect
        entering = false
        if (cards.isNotEmpty() && !generating && find == null && jumpNodeId == null) state.revealCard(0)
    }
    val newest = cards.lastOrNull()
    LaunchedEffect(newest?.key) {
        if (find == null && jumpNodeId == null && (newest?.key == "live" || newest?.key == "pending")) state.scrollToItem(0)
    }
    val style = readingStyle()
    Column(modifier) {
        if (find != null) key(find) {
            SessionSearchBar(
                if (hasOlder) emptyList() else cards, onGo = { hit = it }, onClose = actions.closeSearch,
                initialQuery = find.query, initialCandidateId = find.candidateId, pendingHistory = hasOlder,
                onResults = actions.results, onLocate = { locate++ },
            )
            if (hasOlder) {
                if (loadingOlder) LedgerNote("正在读取会话记录…")
                else LedgerButton("读取全部记录后搜索", onClick = actions.loadOlder)
            }
            if (selected != null && selected.version != currentVersion) {
                val card = cards[selected.card]
                // Long previews can span many screens. Keep the version and explicit choice visible.
                Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Line("第 ${card.number} 条消息 · 预览版本 ${selected.version + 1} / ${card.versions}",
                        Ledger.note, Modifier.weight(1f))
                    LedgerButton("设为当前版本", enabled = !generating && !card.live) {
                        actions.version(card.key, selected.version)
                    }
                }
            }
        } else Row(Modifier.fillMaxWidth().background(Ledger.panel, RoundedCornerShape(16.dp)).padding(2.dp, 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconAction(R.drawable.ic_arrow_left, actions.backLabel, action = actions.back)
            Column(Modifier.weight(1f).clickable(onClick = actions.settings)) {
                Line(if (chat.isGroup) chat.title.ifBlank { "群聊" } else character.name, Ledger.title.copy(fontSize = 17.sp))
                val caption = if (chat.isGroup) "${chat.memberIds.size} 位成员" else chat.title
                Line(listOfNotNull(if (pureAi) "纯 AI" else null, scenario, caption).joinToString(" · "), Ledger.note)
            }
            IconAction(R.drawable.ic_book, "情景记忆", if (scenario == null) Ledger.muted else Ledger.accent, actions.memory)
            IconAction(R.drawable.ic_search, "搜索当前会话", action = actions.search)
            IconAction(R.drawable.ic_ellipsis, "会话设置", action = actions.settings)
        }
        if (chat.isGroup) {
            val strip = remember(chat.id) { MutableTransitionState(false) }
            strip.targetState = find == null
            androidx.compose.animation.AnimatedVisibility(
                visibleState = strip,
                enter = expandVertically(tween(180), expandFrom = Alignment.Top) +
                    fadeIn(tween(130)) + slideInVertically(tween(170)) { -it / 3 },
                exit = shrinkVertically(tween(140), shrinkTowards = Alignment.Top) +
                    fadeOut(tween(110)) + slideOutVertically(tween(140)) { -it / 3 },
            ) {
                GroupBar(chat, members, progress, generating, actions, compact)
            }
        }
        // Leave room for messages and the composer in landscape or when an approval is pending.
        if (find == null && !compact && deferredTool == null && summary == null) stateStrip()
        if (find == null && deferredTool != null) {
            Row(Modifier.fillMaxWidth().padding(top = 4.dp).clip(RoundedCornerShape(12.dp))
                .background(Ledger.highlight).clickable(onClick = actions.resumeQuestion)
                .heightIn(min = 48.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                val asking = deferredTool == "ask_user"
                Line(if (asking) "角色正在等你回答" else "工具调用等待确认", Ledger.body, Modifier.weight(1f))
                Line(if (asking) "继续回答" else "查看请求", Ledger.action)
                Glyph(R.drawable.ic_chevron_right, size = 16)
            }
        }
        if (find == null && summary != null) {
            val waiting = summary == TaskStatus.AWAITING_APPROVAL
            Row(Modifier.fillMaxWidth().padding(top = 4.dp).clip(RoundedCornerShape(12.dp))
                .background(Ledger.highlight).clickable(onClick = actions.memory).heightIn(min = 48.dp)
                .padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                val title = when {
                    compressing -> "正在生成历史摘要…"
                    waiting -> "自动总结等待确认"
                    else -> "正在总结情景记忆…"
                }
                Line(title, Ledger.body, Modifier.weight(1f))
                Line(if (waiting) "去确认" else "看进度", Ledger.action)
                Glyph(R.drawable.ic_chevron_right, size = 16)
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (cards.isEmpty() && !hasOlder) BasicText(if (chat.isGroup) "发一条消息，或指定一位成员开场" else "给${character.name}发第一条消息", Modifier.align(Alignment.Center).captionSurface(), Ledger.body.copy(color = Ledger.muted))
            LazyColumn(Modifier.fillMaxSize().onGloballyPositioned { viewport.coordinates = it }, state, reverseLayout = true,
                verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.Bottom),
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 18.dp)) {
                items(cards.size, key = { cards[cards.lastIndex - it].key }) { index ->
                    val i = cards.lastIndex - index
                    val card = cards[i]
                    val match = selected?.takeIf { it.card == i }
                    if (match != null && (match.version != card.version || match.original)) {
                        // Searching must never change what the next model request will see.
                        Column(Modifier.fillMaxWidth().background(Ledger.bubble, RoundedCornerShape(16.dp)).padding(14.dp)) {
                            if (chat.isGroup) PreviewSpeaker(card, match.version, members)
                            if (match.original) LedgerNote("原文预览 · 关闭搜索后恢复阅读显示")
                            Markdown(selectedText.orEmpty(), match, anchor)
                        }
                    } else Message(card, character, persona, members = members, menu = { actions.menu(card.key) },
                        version = { actions.version(card.key, it) }, files = { actions.attachments(card) }, preview = actions.previewFile,
                        retry = if (index == 0 && !generating && card.suit == Suit.USER) actions.retry else null,
                        hit = match, anchor = if (match == null) null else anchor,
                        modifier = viewport.highlight(card.key),
                        busy = generating)
                }
                if (hasOlder && find == null) item(key = "older-history") {
                    Box(Modifier.fillMaxWidth().heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
                        Box(Modifier.captionSurface()) {
                            if (loadingOlder) LedgerNote("正在读取更早的消息…")
                            else LedgerButton("查看更早的消息", onClick = actions.loadOlder)
                        }
                    }
                }
            }
            androidx.compose.animation.AnimatedVisibility(state.canScrollBackward && find == null, Modifier.align(Alignment.BottomEnd),
                enter = fadeIn(tween(130)) + scaleIn(tween(160), .85f), exit = fadeOut(tween(100))) {
                Box(Modifier.padding(8.dp).background(Ledger.field, RoundedCornerShape(24.dp))) {
                    IconAction(R.drawable.ic_arrow_down, "回到最新消息") {
                        scope.launch {
                            if (state.firstVisibleItemIndex > 6) state.scrollToItem(3)
                            state.animateScrollToItem(0)
                        }
                    }
                }
            }
        }
        if (find != null) return@Column
        Column(Modifier.fillMaxWidth().background(Ledger.panel, RoundedCornerShape(18.dp))
            .border(1.dp, if (Ledger.dark) Ledger.rule else Color.Transparent, RoundedCornerShape(18.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp)) {
            if (uncertain) LedgerButton("发送状态未知，点此重新核实", onClick = actions.retryDelivery)
            if (saveFailed) LedgerButton("草稿未保存，点此重试", onClick = actions.retrySave)
            if (unsent > 0) LedgerButton("切换到未发送的草稿（$unsent）", enabled = !copying, onClick = actions.recover)
            if (files.isNotEmpty() || copying) Row(Modifier.horizontalScroll(rememberScrollState())) {
                if (copying) LedgerNote("正在添加附件…")
                files.forEach { file ->
                    Row(Modifier.padding(end = 5.dp).background(Ledger.field, RoundedCornerShape(10.dp)),
                        verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.clickable(onClickLabel = "预览附件") { actions.previewFile(file) }.heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            LocalCore.current?.let { AttachmentThumbnail(it, file) }
                            Line(file.originalName ?: file.filename, Ledger.note, Modifier.widthIn(max = 150.dp).padding(start = 8.dp))
                        }
                        IconAction(R.drawable.ic_x, "移除附件") { actions.remove(file) }
                    }
                }
            }
            val editor: @Composable (Modifier) -> Unit = { area ->
                BasicTextField(draft, actions.editDraft, area.heightIn(min = 48.dp, max = if (compact) 80.dp else 130.dp)
                    .padding(horizontal = 8.dp, vertical = 10.dp), textStyle = style, cursorBrush = SolidColor(Ledger.accent),
                    decorationBox = { field ->
                        Box { if (draft.text.isEmpty()) BasicText(if (pureAi) "以系统身份推动剧情…" else "发送消息…", style = style.copy(color = Ledger.muted)); field() }
                    })
            }
            val actionsRow: @Composable (Modifier) -> Unit = { area ->
                Row(area, verticalAlignment = Alignment.CenterVertically) {
                    IconAction(R.drawable.ic_paperclip, "添加附件", action = actions.add)
                    IconAction(R.drawable.ic_message_square_text, "快捷消息", action = actions.quick)
                    WebAction(actions.webEnabled, actions.webAccess)
                    BoxWithConstraints(Modifier.weight(1f).height(48.dp).clip(RoundedCornerShape(10.dp))
                        .clickable(role = Role.Button, onClickLabel = "选择模型", onClick = actions.model)
                        .semantics { contentDescription = "会话模型，$model" }, contentAlignment = Alignment.CenterEnd) {
                        if (maxWidth < 58.dp * LocalDensity.current.fontScale + 24.dp) {
                            Row(Modifier.align(Alignment.Center), verticalAlignment = Alignment.CenterVertically) {
                                Glyph(R.drawable.ic_model)
                                Glyph(R.drawable.ic_chevron_down, size = 14)
                            }
                        } else Row(Modifier.padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Line(model, Ledger.note, Modifier.weight(1f, fill = false))
                            Glyph(R.drawable.ic_chevron_down, size = 15)
                        }
                    }
                    LedgerButton(if (generating) "停止" else "发送", danger = generating,
                        selected = true, enabled = generating || ((draft.text.isNotBlank() || files.isNotEmpty()) && !copying && !delivering), onClick = actions.submit)
                }
            }
            if (compact) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    editor(Modifier.weight(1f))
                    IconAction(R.drawable.ic_expand, "全屏编辑草稿", action = actions.expand)
                    Box(Modifier.width(1.dp).height(28.dp).background(Ledger.rule))
                    actionsRow(Modifier.width(310.dp))
                }
            } else {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                    editor(Modifier.weight(1f))
                    IconAction(R.drawable.ic_expand, "全屏编辑草稿", action = actions.expand)
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(Ledger.rule))
                actionsRow(Modifier.fillMaxWidth().padding(top = 4.dp))
            }
        }
    }
}

@Composable
private fun WebAction(enabled: Boolean, open: () -> Unit) {
    val surface by animateColorAsState(if (enabled) Ledger.actionFill else Color.Transparent,
        tween(150), label = "联网状态")
    Box(Modifier.size(48.dp).clip(RoundedCornerShape(12.dp))
        .clickable(role = Role.Button, onClickLabel = "设置联网搜索", onClick = open)
        .semantics {
            contentDescription = "联网搜索"
            stateDescription = if (enabled) "已开启" else "已关闭"
            selected = enabled
        }, contentAlignment = Alignment.Center) {
        Box(Modifier.size(36.dp).background(surface, RoundedCornerShape(11.dp)), contentAlignment = Alignment.Center) {
            Glyph(R.drawable.ic_globe, if (enabled) Ledger.onAction else Ledger.muted, 21)
        }
    }
}

@Composable
private fun Message(
    card: StageCard, character: CharacterCard, persona: UserPersona?, menu: () -> Unit,
    version: (Int) -> Unit, files: () -> Unit, preview: (AttachmentRef) -> Unit, retry: (() -> Unit)?, hit: SearchHit?, busy: Boolean,
    anchor: HitAnchor?, modifier: Modifier, members: Map<String, CharacterCard>,
) {
    val mine = card.suit == Suit.USER
    val speaker = card.messageSignature(card.version, members, character, persona)
    val name = speaker.name
    val path = speaker.avatar
    val thought = card.reasonings.getOrNull(card.version).orEmpty()
    val shape = RoundedCornerShape(if (mine) 16.dp else 4.dp, if (mine) 4.dp else 16.dp, 16.dp, 16.dp)
    val align = if (mine) Alignment.End else Alignment.Start
    Column(modifier.fillMaxWidth(), horizontalAlignment = align) {
        if (card.contextStart) Line("上下文起点", Ledger.action, Modifier.align(Alignment.CenterHorizontally).padding(bottom = 12.dp).captionSurface())
        Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
            if (!mine) Avatar(name, path, 32)
            Column(Modifier.weight(1f, fill = false).widthIn(max = 660.dp).padding(horizontal = 8.dp),
                horizontalAlignment = align) {
                Line(speaker.label, Ledger.label.copy(color = Ledger.ink, fontWeight = FontWeight.SemiBold),
                    Modifier.padding(bottom = 4.dp).captionSurface())
                Column(Modifier.clip(shape).background(if (mine) Ledger.highlight.compositeOver(Ledger.bubble) else Ledger.bubble)
                    .combinedClickable(onClickLabel = "消息操作", onClick = menu, onLongClick = menu).padding(14.dp, 11.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ProcessRows(card.process, card.live)
                    if (thought.isNotBlank()) Details(if (card.thinking) "思考中" else "思考", thought, card.thinking,
                        card.usages.getOrNull(card.version)?.thinkingSeconds)
                    if (!card.live && card.markdown.isBlank() && card.rawMarkdown.isNotBlank()) LedgerNote("正文已被正则隐藏")
                    else if (card.markdown.isNotEmpty()) Markdown(card.markdown, hit, anchor, streaming = card.live)
                    else if (card.live && thought.isBlank() && (card.process.lastOrNull() as? ProcessBlock.ToolUse)?.let {
                        it.result == null && !it.ambiguous
                    } != true) LedgerNote("正在回复…")
                    if (!mine && !card.live) WebSources(card.web)
                    if (card.attachments.isNotEmpty()) {
                        val core = LocalCore.current
                        if (core != null) Row(Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            card.attachments.take(4).forEach { file ->
                                AttachmentThumbnail(core, file, Modifier.clickable(onClickLabel = "查看${file.filename}") { preview(file) })
                            }
                        }
                        LedgerButton("查看附件（${card.attachments.size}）", onClick = files)
                    }
                }
                if (!mine && !card.live && !card.processOnly) {
                    ReplyStats(card.usages.getOrNull(card.version), card.rawReasoning, card.rawMarkdown)
                }
                if (card.versions > 1 && !busy) Row(Modifier.captionSurface(), verticalAlignment = Alignment.CenterVertically) {
                    IconAction(R.drawable.ic_chevron_left, "上一个版本") { version(Math.floorMod(card.version - 1, card.versions)) }
                    Line("${card.version + 1} / ${card.versions}", Ledger.note)
                    IconAction(R.drawable.ic_chevron_right, "下一个版本") { version((card.version + 1) % card.versions) }
                }
                retry?.let { LedgerButton("重新请求回复", onClick = it) }
            }
            if (mine) Avatar(name, path, 32)
        }
    }
}

@Composable
internal fun ReplyStats(usage: ReplyUsage?, thought: String, text: String) {
    val line = CardStats.line(usage, thought, text) ?: return
    val style = Ledger.note.copy(fontSize = 12.sp)
    if (usage == null) {
        BasicText(line, Modifier.padding(top = 4.dp).captionSurface(), style)
        return
    }
    var open by remember(usage) { mutableStateOf(false) }
    val accent = Ledger.accent
    val summary = remember(line, usage, accent) {
        buildAnnotatedString {
            append(line)
            usage.fastStatus?.takeIf { line.endsWith(it) }?.let {
                addStyle(SpanStyle(color = accent, fontWeight = FontWeight.Medium), line.length - it.length, line.length)
            }
        }
    }
    Column {
        Row(Modifier.clickable(role = Role.Button, onClickLabel = if (open) "收起统计" else "查看统计") { open = !open }
            .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicText(summary, Modifier.weight(1f, fill = false).padding(end = 4.dp).captionSurface(), style.copy(lineBreak = LineBreak.Heading))
            Glyph(if (open) R.drawable.ic_chevron_down else R.drawable.ic_chevron_right, size = 14)
        }
        AnimatedVisibility(open, enter = expandVertically(tween(155)) + fadeIn(tween(110)),
            exit = shrinkVertically(tween(120)) + fadeOut(tween(90))) {
            BasicText(remember(usage, thought) { CardStats.detail(usage, thought.isNotBlank()) },
                Modifier.background(Ledger.field, RoundedCornerShape(10.dp)).padding(10.dp), Ledger.note)
        }
    }
}

internal class MessageSignature(val name: String, val avatar: String?, former: Boolean = false) {
    val label = if (former) "$name · 已退出" else name
}

/** Historical signatures win. An absent member must never borrow the group's owner's avatar. */
internal fun StageCard.messageSignature(
    index: Int, members: Map<String, CharacterCard>, solo: CharacterCard? = null, persona: UserPersona? = null,
): MessageSignature {
    val speaker = speakers.getOrNull(index)
    val author = (speaker?.name ?: senderName?.takeIf { index == version })?.takeIf { it.isNotBlank() }
    val picture = speaker?.avatar ?: senderAvatar?.takeIf { index == version }
    return when (speaker?.suit ?: suit) {
        Suit.SYSTEM -> MessageSignature(author ?: "系统", null)
        Suit.USER -> MessageSignature(author ?: persona?.name ?: "我",
            picture ?: persona?.takeIf { author == null || it.name == author }?.avatarRelativePath)
        Suit.CHARACTER -> {
            val member = if (speaker == null && speakers.isEmpty() && members.isEmpty()) solo
                else speaker?.characterId?.let(members::get)
            val name = author ?: member?.name ?: if (live && index == version) "群成员" else "原群成员"
            val avatar = picture ?: member?.takeIf { author == null || it.name == author }?.avatarRelativePath
            MessageSignature(name, avatar, speaker?.former == true)
        }
    }
}

@Composable
private fun PreviewSpeaker(card: StageCard, version: Int, members: Map<String, CharacterCard>) {
    val speaker = card.messageSignature(version, members)
    Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Avatar(speaker.name, speaker.avatar, 24)
        Line(speaker.label, Ledger.label)
    }
}

@Composable
internal fun Details(title: String, body: String, live: Boolean = false, seconds: Double? = null) {
    var open by rememberSaveable(live) { mutableStateOf(live) }
    val angle by animateFloatAsState(if (open) 90f else 0f, tween(160), label = "展开详情")
    val duration = remember(seconds) {
        seconds?.takeIf { it >= 0 && it.isFinite() }?.let { if (it < .1) " · <0.1 秒" else " · %.1f 秒".format(java.util.Locale.ROOT, it) }.orEmpty()
    }
    Column {
        Row(Modifier.clickable { open = !open }.heightIn(min = 42.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.rotate(angle)) { Glyph(R.drawable.ic_chevron_right, size = 16) }
            Line("$title$duration · ${body.length} 字", Ledger.note)
        }
        AnimatedVisibility(open, enter = expandVertically(tween(180), expandFrom = Alignment.Top) + fadeIn(tween(140)),
            exit = shrinkVertically(tween(140), shrinkTowards = Alignment.Top) + fadeOut(tween(90))) {
            BasicText(body, style = Ledger.body.copy(color = Ledger.muted))
        }
    }
}
