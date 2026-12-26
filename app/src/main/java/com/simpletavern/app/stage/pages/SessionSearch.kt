package com.simpletavern.app.stage.pages

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.Ledger
import com.simpletavern.app.stage.ledger.LedgerButton
import com.simpletavern.app.stage.session.StageCard
import com.simpletavern.app.ui.Glyph
import com.simpletavern.app.ui.IconAction
import com.simpletavern.app.ui.Line
import com.simpletavern.core.api.SimpleTavernCore
import kotlinx.coroutines.*

/** [occurrence] is zero-based within one version of one message. */
data class SearchHit(
    val card: Int, val version: Int, val candidateId: String?,
    val query: String, val occurrence: Int,
    /** The global index refers to source text, even when a rule hides the matching range. */
    val original: Boolean = false,
)

object SessionSearch {
    fun locate(cards: List<StageCard>, candidateId: String): Pair<Int, Int>? {
        cards.forEachIndexed { i, c -> c.candidateIds.indexOf(candidateId).takeIf { it >= 0 }?.let { return i to it } }
        return null
    }

    /** A single occurrence needs no array. Repeated hits use primitive offsets for direct navigation. */
    internal class Offsets(private val first: Int) {
        private var rest: IntArray? = null
        var size = 1
            private set
        fun add(offset: Int) {
            val old = rest
            if (old == null) rest = IntArray(4)
            else if (size > old.size) rest = old.copyOf(old.size * 2)
            rest!![size - 1] = offset
            size++
        }
        operator fun get(index: Int): Int {
            require(index in 0 until size)
            return if (index == 0) first else rest!![index - 1]
        }
    }

    internal fun offsets(text: String, query: String, check: () -> Unit = {}): Offsets? {
        if (query.isEmpty()) return null
        var offset = text.indexOf(query, ignoreCase = true)
        if (offset < 0) return null
        val positions = Offsets(offset)
        while (true) {
            offset = text.indexOf(query, offset + query.length, ignoreCase = true)
            if (offset < 0) return positions
            positions.add(offset)
            if (positions.size % 1024 == 0) check()
        }
    }

    internal class Group(val first: SearchHit, val start: Int, val offsets: Offsets)

    class Hits internal constructor(private val groups: List<Group>, override val size: Int) : AbstractList<SearchHit>() {
        private fun groupAt(index: Int): Group {
            if (index !in indices) throw IndexOutOfBoundsException()
            val i = groups.binarySearchBy(index) { it.start }
            return groups[if (i >= 0) i else -i - 2]
        }

        internal fun offsetAt(index: Int): Int = groupAt(index).let { it.offsets[index - it.start] }

        override fun get(index: Int): SearchHit {
            val group = groupAt(index)
            return group.first.copy(occurrence = index - group.start)
        }

        fun find(candidateId: String, occurrence: Int): Int {
            val i = groups.indexOfFirst { it.first.candidateId == candidateId }
            if (i < 0) return -1
            val end = groups.getOrNull(i + 1)?.start ?: size
            return (groups[i].start + occurrence).coerceAtMost(end - 1)
        }

        fun step(at: Int, direction: Int): Int = when {
            isEmpty() -> -1
            at !in indices -> if (direction > 0) 0 else lastIndex
            else -> (at + size + direction) % size
        }
    }

    /** Newest message first, then newest version. Include the saved portion of a live reroll. */
    fun matches(cards: List<StageCard>, query: String): Hits = collect(cards, query) {}

    private fun collect(cards: List<StageCard>, query: String, original: Boolean = false, check: () -> Unit): Hits {
        val q = query.trim()
        if (q.isEmpty()) return Hits(emptyList(), 0)
        val groups = ArrayList<Group>()
        var count = 0
        for (i in cards.indices.reversed()) {
            check()
            val card = cards[i]
            if (card.key == "pending") continue
            for (v in card.texts.indices.reversed()) {
                if (card.live && v == card.version) continue
                val text = if (original) card.rawTexts.getOrNull(v) ?: card.texts[v] else card.texts[v]
                val positions = offsets(text, q, check) ?: continue
                groups += Group(SearchHit(i, v, card.candidateIds.getOrNull(v), q, 0, text != card.texts[v]), count, positions)
                count += positions.size
            }
        }
        return Hits(groups, count)
    }

    internal suspend fun search(cards: List<StageCard>, query: String, original: Boolean = false): Hits =
        withContext(Dispatchers.Default) { collect(cards, query, original) { ensureActive() } }

    /** Inclusive range in the supplied text, which can be Markdown source or rendered text. */
    fun range(text: String, query: String, occurrence: Int): IntRange? {
        if (query.isBlank() || occurrence < 0) return null
        var from = 0
        repeat(occurrence + 1) {
            val start = text.indexOf(query, from, ignoreCase = true)
            if (start < 0) return null
            from = start + query.length
        }
        return from - query.length until from
    }

    fun highlight(text: AnnotatedString, query: String, occurrence: Int, color: Color): AnnotatedString {
        val match = range(text.text, query, occurrence) ?: return text
        return buildAnnotatedString {
            append(text)
            addStyle(SpanStyle(background = color), match.first, match.last + 1)
        }
    }

    private val spaces = Regex("\\s+")

    /** Bound whitespace normalization to the visible excerpt, even for a full chapter. */
    internal fun preview(text: String, query: String, occurrence: Int, color: Color, around: Int = 22, offset: Int? = null): AnnotatedString {
        val match = if (offset != null && text.regionMatches(offset, query, 0, query.length, ignoreCase = true))
            offset until offset + query.length else range(text, query, occurrence)
            ?: return AnnotatedString(text.take(around * 2).replace(spaces, " ").trim())
        var from = (match.first - around).coerceAtLeast(0)
        var to = (match.last + 1 + around).coerceAtMost(text.length)
        if (from > 0 && text[from].isLowSurrogate()) from--
        if (to < text.length && text[to].isLowSurrogate()) to++
        return buildAnnotatedString {
            if (from > 0) append("…")
            append(text.substring(from, match.first).replace(spaces, " ").trimStart())
            withStyle(SpanStyle(background = color)) { append(text.substring(match)) }
            append(text.substring(match.last + 1, to).replace(spaces, " ").trimEnd())
            if (to < text.length) append("…")
        }
    }

    fun snippet(text: String, query: String, around: Int = 40): String =
        preview(text, query, 0, Color.Transparent, around).text
}

@Composable
internal fun QueryField(query: String, hint: String, focus: Boolean, edit: (String) -> Unit, modifier: Modifier) {
    val requester = remember { FocusRequester() }
    val manager = LocalFocusManager.current
    LaunchedEffect(focus) { if (focus) requester.requestFocus() }
    BasicTextField(
        value = query, onValueChange = edit, singleLine = true, textStyle = Ledger.body,
        cursorBrush = SolidColor(Ledger.accent),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { manager.clearFocus() }),
        modifier = modifier.focusRequester(requester).semantics { contentDescription = hint },
        decorationBox = { field ->
            Box(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .background(Ledger.field, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp),
                contentAlignment = Alignment.CenterStart) {
                if (query.isEmpty()) Line(hint, Ledger.body.copy(color = Ledger.muted))
                field()
            }
        },
    )
}

@Composable
private fun StepButton(icon: Int, label: String, enabled: Boolean, action: () -> Unit) {
    Box(Modifier.size(48.dp).clip(RoundedCornerShape(12.dp))
        .clickable(enabled = enabled, role = Role.Button, onClick = action)
        .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        Glyph(icon, if (enabled) Ledger.accent else Ledger.muted.copy(alpha = .35f))
    }
}

/** Inline search keeps the conversation visible, including while moving between versions. */
@Composable
fun SessionSearchBar(
    cards: List<StageCard>, onGo: (SearchHit?) -> Unit, onClose: () -> Unit,
    initialQuery: String = "", initialCandidateId: String? = null, pendingHistory: Boolean = false,
    onResults: (() -> Unit)? = null,
    onLocate: (() -> Unit)? = null,
) {
    BackHandler(onBack = onResults ?: onClose)
    val manager = LocalFocusManager.current
    var query by remember(initialQuery, initialCandidateId) { mutableStateOf(initialQuery) }
    val q = query.trim()
    var hits by remember(q, initialCandidateId) { mutableStateOf<SessionSearch.Hits?>(null, referentialEqualityPolicy()) }
    var at by remember(q, initialCandidateId) { mutableIntStateOf(-1) }
    val selected = hits?.getOrNull(at)
    val latestGo by rememberUpdatedState(onGo)
    // Don't restart the scan for every streamed token. A saved version or model response reindexes.
    val last = cards.lastOrNull()
    LaunchedEffect(q, initialCandidateId, pendingHistory, cards.size, last?.key, if (last?.live == true) null else cards) {
        if (pendingHistory || q.isEmpty()) return@LaunchedEffect
        if (hits == null && q != initialQuery.trim()) delay(200)
        val found = SessionSearch.search(cards, q, original = initialCandidateId != null && q == initialQuery.trim())
        val previous = hits?.getOrNull(at)
        val target = previous?.candidateId ?: initialCandidateId?.takeIf { q == initialQuery.trim() }
        at = when {
            found.isEmpty() -> -1
            target != null -> found.find(target, previous?.occurrence ?: 0)
            else -> at.coerceIn(found.indices)
        }
        hits = found
    }
    LaunchedEffect(selected) { latestGo(selected) }
    val count = hits?.size ?: 0
    fun step(direction: Int) {
        manager.clearFocus()
        at = hits?.step(at, direction) ?: -1
    }
    Column(Modifier.fillMaxWidth().background(Ledger.panel, RoundedCornerShape(16.dp)).padding(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            QueryField(query, "搜索当前会话", initialQuery.isBlank(), { query = it }, Modifier.weight(1f))
            val canStep = count > 1 || (count > 0 && at < 0)
            StepButton(R.drawable.ic_chevron_left, "上一处", canStep) { step(-1) }
            StepButton(R.drawable.ic_chevron_right, "下一处", canStep) { step(1) }
            IconAction(R.drawable.ic_x, "关闭搜索", action = onClose)
        }
        if (onResults != null || (!pendingHistory && q.isNotEmpty())) {
            val message = when {
                pendingHistory || q.isEmpty() -> "返回搜索结果"
                hits == null -> "正在搜索…"
                count == 0 -> "没有匹配的消息"
                selected == null -> "原结果已不可用，另有 $count 处匹配"
                else -> (at + 1).toString() + " / $count"
            }
            Row(Modifier.fillMaxWidth().padding(8.dp, 6.dp, 8.dp, 2.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (onResults != null) IconAction(R.drawable.ic_arrow_left, "返回搜索结果", action = onResults)
                BasicText(message, style = Ledger.label, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (selected != null) {
                    val text = cards.getOrNull(selected.card)?.let { card ->
                        (if (selected.original) card.rawTexts else card.texts).getOrNull(selected.version)
                    }.orEmpty()
                    val color = Ledger.ink.copy(alpha = if (Ledger.dark) .24f else .16f)
                    val offset = hits?.offsetAt(at)
                    val preview = remember(text, selected, color, offset) {
                        SessionSearch.preview(text, q, selected.occurrence, color, around = 14, offset = offset)
                    }
                    val locate = if (onLocate == null) Modifier else Modifier.heightIn(min = 48.dp)
                        .clickable(onClickLabel = "定位到当前结果", role = Role.Button) {
                            manager.clearFocus()
                            onLocate()
                        }
                    Box(Modifier.weight(1f).then(locate), contentAlignment = Alignment.CenterStart) {
                        BasicText(preview, style = Ledger.note, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

/** Keep the loaded rows and scroll anchor while looking at one result in its conversation. */
@Composable
fun GlobalSearchPage(
    core: SimpleTavernCore, state: GlobalSearchState = remember { GlobalSearchState() },
    onGo: (chatId: String, candidateId: String, query: String) -> Unit, onClose: () -> Unit,
) {
    fun close() {
        state.edit("") // invalidate any pending lookup before the composable leaves
        onClose()
    }
    BackHandler(onBack = ::close)
    val source = remember(core) { CoreGlobalSearch(core) }
    val scope = rememberCoroutineScope()
    val page = state.results
    val focusSearch = remember(state) { state.query.isBlank() }
    val color = Ledger.ink.copy(alpha = if (Ledger.dark) .24f else .16f)
    LaunchedEffect(page, source) {
        if (page.term.isEmpty()) return@LaunchedEffect
        if (!page.loaded) {
            delay(250)
            state.load(page, source)
        } else {
            page.rows.firstOrNull { it.candidateId == page.selected }?.let { state.resolve(page, it, source) }
        }
        snapshotFlow {
            val last = page.list.layoutInfo.visibleItemsInfo.lastOrNull()?.index
            page.more && !page.loading && page.error == null && last != null && last >= page.rows.size - 5
        }.collect { nearEnd ->
            if (nearEnd) state.load(page, source)
        }
    }

    Box(Modifier.fillMaxSize().background(Ledger.paper)
        .clickable(remember { MutableInteractionSource() }, indication = null) {}, contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 720.dp).fillMaxSize().systemBarsPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().background(Ledger.panel).padding(start = 12.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                QueryField(state.query, "搜索全部会话", focusSearch, state::edit, Modifier.weight(1f))
                IconAction(R.drawable.ic_x, "关闭搜索", action = ::close)
            }
            val status = page.notice ?: when {
                page.term.isEmpty() -> "搜索所有版本的消息原文，包含被正则隐藏的内容"
                page.checking -> "正在定位消息…"
                page.rows.isNotEmpty() -> "已找到 " + page.rows.size + " 条消息"
                page.error != null -> "搜索失败"
                !page.loaded -> "正在搜索…"
                else -> "没有匹配的消息"
            }
            BasicText(status, Modifier.padding(horizontal = 18.dp, vertical = 10.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }, Ledger.note)
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), page.list, contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(page.rows, key = { it.candidateId }) { hit ->
                    val picked = hit.candidateId == page.selected
                    val shape = RoundedCornerShape(12.dp)
                    val selection = if (picked) Modifier.border(1.dp, Ledger.accent, shape)
                        .semantics { selected = true } else Modifier
                    val click = if (hit.canOpen) Modifier.clickable(
                        enabled = !page.checking, role = Role.Button, onClickLabel = "定位消息",
                    ) {
                        scope.launch(Dispatchers.Main.immediate) {
                            val current = state.resolve(page, hit, source) ?: return@launch
                            onGo(current.chatId, current.candidateId, page.term)
                        }
                    } else Modifier
                    val preview = remember(hit, page.term, color) {
                        SessionSearch.highlight(AnnotatedString(hit.snippet), page.term, 0, color)
                    }
                    Column(Modifier.fillMaxWidth().clip(shape).then(selection)
                        .background(if (picked) Ledger.highlight.compositeOver(Ledger.bubble) else Ledger.bubble)
                        .then(click).padding(14.dp)) {
                        Line(hit.title, Ledger.label)
                        BasicText(preview, Modifier.padding(top = 6.dp), Ledger.body,
                            maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
                item {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        val failure = page.error
                        when {
                            failure != null -> {
                                BasicText(failure, style = Ledger.error)
                                LedgerButton("重试") { scope.launch { state.load(page, source) } }
                            }
                            page.loading && page.rows.isNotEmpty() -> BasicText("正在加载…", style = Ledger.note)
                            page.more -> LedgerButton("继续加载") { scope.launch { state.load(page, source) } }
                        }
                    }
                }
            }
        }
    }
}
