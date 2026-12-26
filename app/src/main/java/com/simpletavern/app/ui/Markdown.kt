package com.simpletavern.app.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import com.simpletavern.app.stage.pages.SearchHit
import com.simpletavern.app.stage.pages.SessionSearch
import androidx.compose.runtime.*
import androidx.compose.ui.text.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.*
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.stage.pages.ReaderPrefs
import org.commonmark.ext.gfm.strikethrough.*
import org.commonmark.node.*
import org.commonmark.parser.Parser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private val parser = Parser.builder().extensions(listOf(StrikethroughExtension.create())).build()

// Keep the original Markdown for editing and copying. Render links as text without remote loads.
internal fun formatted(source: String, narration: Color) = buildAnnotatedString {
    val mono = SpanStyle(fontFamily = FontFamily.Monospace, fontSize = .94.em)
    fun childrenOf(node: Node, visit: (Node) -> Unit) {
        var child = node.firstChild
        while (child != null) {
            visit(child)
            child = child.next
        }
    }
    fun render(node: Node) {
        fun children() = childrenOf(node, ::render)
        when (node) {
            is Text -> append(node.literal)
            is SoftLineBreak, is HardLineBreak -> append("\n")
            is Emphasis -> withStyle(SpanStyle(color = narration, fontStyle = FontStyle.Normal)) { children() }
            is StrongEmphasis -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { children() }
            is Strikethrough -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { children() }
            is Heading -> withStyle(SpanStyle(fontWeight = FontWeight.Bold, fontSize = 1.12.em)) { children() }
            is Code -> withStyle(mono) { append(node.literal) }
            is FencedCodeBlock -> withStyle(mono) { append(node.literal.trimEnd()) }
            is IndentedCodeBlock -> withStyle(mono) { append(node.literal.trimEnd()) }
            is Link -> withStyle(SpanStyle(textDecoration = TextDecoration.Underline)) { children() }
            is HtmlBlock -> append(node.literal)
            is HtmlInline -> append(node.literal)
            is BlockQuote -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { children() }
            is OrderedList -> {
                var number = node.markerStartNumber ?: 1
                childrenOf(node) { append("${number++}. "); render(it) }
            }
            is BulletList -> childrenOf(node) { append("• "); render(it) }
            is ThematicBreak -> append("——")
            else -> children()
        }
        if (node is Block && node.next != null) append(if (node is ListItem) "\n" else "\n\n")
    }
    render(parser.parse(source))
}

@Composable
internal fun readingStyle() = Ledger.body.copy(
    fontSize = (16 * ReaderPrefs.textScale).sp,
    lineHeight = (25 * ReaderPrefs.textScale * ReaderPrefs.spacing).sp,
    fontFamily = when (ReaderPrefs.typeface) {
        "serif" -> FontFamily.Serif
        "mono" -> FontFamily.Monospace
        "local" -> localReadingFont() ?: FontFamily.SansSerif
        else -> FontFamily.SansSerif
    },
)

internal class SearchBody(val body: AnnotatedString, val offsets: SessionSearch.Offsets) {
    fun mark(at: Int, length: Int, tint: Color): AnnotatedString {
        val highlight = AnnotatedString.Range(SpanStyle(background = tint), at, at + length)
        return AnnotatedString(body.text, body.spanStyles + highlight, body.paragraphStyles)
    }
}

/** The search index counts source occurrences, including hidden link destinations and syntax. */
internal fun searchBody(
    source: String, body: AnnotatedString, query: String, check: () -> Unit = {},
): SearchBody? {
    val original = SessionSearch.offsets(source, query, check) ?: return null
    if (body.text == source) return SearchBody(body, original)
    val visible = SessionSearch.offsets(body.text, query, check)
    // Avoid silently selecting a different occurrence when Markdown hides part of the source.
    return if (visible != null && visible.size == original.size) SearchBody(body, visible)
    else SearchBody(AnnotatedString(source), original)
}

@Composable
private fun rendered(text: String, narration: Color, streaming: Boolean): AnnotatedString? {
    if (!streaming && text.length <= 2048) return remember(text, narration) { formatted(text, narration) }
    val latest by rememberUpdatedState(text)
    // Conflate deltas during parsing. A committed version always gets its own final pass.
    val fixed = if (streaming) null else text
    var result by remember(fixed, narration) { mutableStateOf<AnnotatedString?>(null) }
    LaunchedEffect(fixed, narration) {
        if (fixed != null) result = withContext(Dispatchers.Default) { formatted(fixed, narration) }
        else snapshotFlow { latest }.collect { source ->
            result = withContext(Dispatchers.Default) { formatted(source, narration) }
            delay(80)
        }
    }
    return result
}

@Composable
internal fun Markdown(text: String, hit: SearchHit? = null, anchor: HitAnchor? = null, streaming: Boolean = false) {
    val narration = Ledger.narration
    val body = rendered(text, narration, streaming)
    val style = readingStyle()
    if (hit == null || body == null) {
        val visible = body ?: remember(if (streaming) null else text) { AnnotatedString(text) }
        BasicText(visible, style = style)
        return
    }
    val query = hit.query
    var indexed by remember(text, body, query) { mutableStateOf<SearchBody?>(null) }
    LaunchedEffect(text, body, query) {
        indexed = withContext(Dispatchers.Default) { searchBody(text, body, query) { ensureActive() } }
    }
    val index = indexed
    if (index == null || hit.occurrence !in 0 until index.offsets.size) {
        BasicText(body, style = style)
        return
    }
    val start = index.offsets[hit.occurrence]
    val tint = Ledger.ink.copy(alpha = if (Ledger.dark) .24f else .16f)
    val marked = remember(index, start, tint) { index.mark(start, query.length, tint) }
    key(anchor) {
        BasicText(marked, Modifier.onGloballyPositioned { anchor?.text = it }, style = style,
            onTextLayout = { layout ->
                val line = layout.getLineForOffset(start)
                val top = layout.getLineTop(line)
                anchor?.line = HitLine(top, layout.getLineBottom(line) - top)
            })
    }
}

@Composable
internal fun ReadingControls() {
    val context = LocalContext.current
    LedgerSection("消息字号")
    LedgerButtons {
        for ((s, label) in ReaderPrefs.SCALES)
            LedgerButton(label, selected = s == ReaderPrefs.textScale) { ReaderPrefs.setScale(context, s) }
    }
    LedgerSection("正文字体")
    LedgerButtons {
        for ((key, label) in listOf("sans" to "系统", "serif" to "衬线", "mono" to "等宽"))
            LedgerButton(label, selected = key == ReaderPrefs.typeface) { ReaderPrefs.setReading(context, face = key) }
    }
    LocalFontPicker()
    LedgerSection("行距")
    LedgerButtons {
        for ((value, label) in listOf(.88f to "紧凑", 1f to "默认", 1.18f to "宽松"))
            LedgerButton(label, selected = value == ReaderPrefs.spacing) { ReaderPrefs.setReading(context, leading = value) }
    }
}

@Composable
internal fun ReadingPage(number: Int, text: String, onClose: () -> Unit) {
    var settings by remember { mutableStateOf(false) }
    LedgerPage("第 $number 条消息", null, onClose) {
        LedgerButtons {
            LedgerButton(if (settings) "收起设置" else "阅读设置", selected = settings) { settings = !settings }
        }
        if (settings) ReadingControls()
        Spacer(Modifier.height(10.dp))
        SelectionContainer { Markdown(text) }
    }
}
