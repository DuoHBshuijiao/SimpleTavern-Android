package com.simpletavern.app.stage.scene

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.style.AlignmentSpan
import android.text.style.CharacterStyle
import android.text.style.LeadingMarginSpan
import android.text.style.LineBackgroundSpan
import android.text.style.LineHeightSpan
import android.text.style.MetricAffectingSpan
import android.text.style.RelativeSizeSpan
import android.text.style.ReplacementSpan
import android.text.style.StrikethroughSpan
import android.text.style.UnderlineSpan
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.CustomNode
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.ListBlock
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.Parser
import com.simpletavern.app.stage.session.CardProcess

/**
 * Message Markdown to spans for printing on a card face, matching the desktop renderer's reading of the text
 * (markdown-it with `breaks: true`, `html: false`): a single newline breaks the line, HTML stays literal text.
 *
 * The same layout is drawn twice, into the art and into the finish map (see [CardPrint]), so spans never
 * hold colours: they name a [Role], and [Ink.current] says what that role prints as in the pass being drawn.
 */
object CardMarkdown {
    enum class Role { BODY, MUTED, CODE, FOIL }

    /** What each role prints as in one pass. */
    class Ink(private val body: Int, private val muted: Int, private val code: Int, private val foil: Int) {
        fun of(role: Role) = when (role) { Role.BODY -> body; Role.MUTED -> muted; Role.CODE -> code; Role.FOIL -> foil }

        companion object {
            private val pass = ThreadLocal<Ink>()
            val current: Ink get() = pass.get() ?: error("no ink pass")

            /** Draws with [ink] as the current pass. */
            inline fun <T> with(ink: Ink, block: () -> T): T = set(ink).let { try { block() } finally { set(null) } }
            fun set(ink: Ink?) { if (ink == null) pass.remove() else pass.set(ink) }
        }
    }

    private val parser = Parser.builder().extensions(listOf(StrikethroughExtension.create())).build()

    /** [gap] is the extra space after a paragraph, in the same units as the text size. */
    fun render(markdown: String, gap: Float): Spanned {
        val out = SpannableStringBuilder()
        parser.parse(normalize(markdown)).accept(Builder(out, gap))
        while (out.isNotEmpty() && out[out.length - 1] == '\n') out.delete(out.length - 1, out.length)
        return out
    }

    /**
     * As the desktop's `normalizeMarkdownInput`: a line starting `[name]:` would parse as a link reference
     * definition and vanish, so its colon becomes full width. Footnote definitions `[^id]:` are left alone.
     */
    private fun normalize(text: String) = REF_LINE.replace(text) { m ->
        if (m.groupValues[2].startsWith("^")) m.value else "${m.groupValues[1]}[${m.groupValues[2]}]：${m.groupValues[3]}"
    }

    private val REF_LINE = Regex("""(^|\n)\[([^\]\n]+)]:(\s*)""")

    private class Builder(private val out: SpannableStringBuilder, gap: Float) : AbstractVisitor() {
        private val gapPx = gap.toInt()
        private val indent = (gap * 2.2f).toInt()

        /** Lays out one block on lines of its own and spans it with [spans]. */
        private fun block(vararg spans: Any, children: () -> Unit) {
            if (out.isNotEmpty() && out[out.length - 1] != '\n') out.append('\n')
            val start = out.length
            children()
            if (out.length == start) return
            if (out[out.length - 1] != '\n') out.append('\n')
            for (s in spans) out.setSpan(s, start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        private fun inline(vararg spans: Any, children: () -> Unit) {
            val start = out.length
            children()
            for (s in spans) out.setSpan(s, start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }

        private fun gapAfter(node: Node): Any? {
            val list = node.parent?.parent as? ListBlock
            return if (list != null && list.isTight) null else GapAfter(gapPx)
        }

        override fun visit(node: Paragraph) = block(*listOfNotNull(gapAfter(node)).toTypedArray()) { visitChildren(node) }

        override fun visit(node: Heading) {
            val size = when (node.level) { 1 -> 1.3f; 2 -> 1.15f; else -> 1f }
            block(RelativeSizeSpan(size), Face(CardType.bold), GapAfter(gapPx)) { visitChildren(node) }
        }

        override fun visit(node: BlockQuote) = block(Rule(indent, Role.FOIL, 2.2f), Tint(Role.MUTED)) { visitChildren(node) }

        override fun visit(node: BulletList) = list(node)
        override fun visit(node: OrderedList) = list(node)

        // A loose list's paragraphs space themselves; a tight one gets its gap once, after the last item.
        private fun list(node: ListBlock) {
            block(*listOfNotNull(if (node.isTight) GapAfter(gapPx) else null).toTypedArray()) {
                var n = (node as? OrderedList)?.markerStartNumber ?: 1
                var item = node.firstChild
                while (item != null) {
                    val marker = if (node is OrderedList) "${n++}." else "•"
                    block(Marker(marker, indent)) { visitChildren(item) }
                    item = item.next
                }
            }
        }

        override fun visit(node: FencedCodeBlock) {
            val info = node.info.orEmpty().split(' ')
            if (info.size == 4 && info[0] == CardProcess.FENCE_INFO) process(info[1], info[2].toIntOrNull() ?: 0, info[3] == "open", node.literal.trimEnd('\n'))
            else code(node.literal)
        }

        /** A reply's reasoning or tool call (see [CardProcess]): its title line, and what is in it once open. */
        private fun process(kind: String, id: Int, open: Boolean, literal: String) {
            val tool = kind == CardProcess.TOOL
            val title = literal.substringBefore('\n')
            val body = literal.substringAfter('\n', "")
            block(ProcessBox(id, tool, indent / 2, gapPx), RelativeSizeSpan(0.86f), Tint(if (tool) Role.CODE else Role.MUTED)) {
                inline(Face(CardType.bold)) { out.append(title) }
                if (open && body.isNotEmpty()) {
                    out.append('\n')
                    if (tool) inline(Face(Typeface.MONOSPACE), RelativeSizeSpan(0.9f)) { out.append(body) }
                    else parser.parse(normalize(body)).accept(this)
                }
            }
        }

        override fun visit(node: IndentedCodeBlock) = code(node.literal)

        private fun code(literal: String) = block(Rule(indent, Role.CODE, 1.2f), Face(Typeface.MONOSPACE), RelativeSizeSpan(0.82f), Tint(Role.CODE), GapAfter(gapPx)) {
            out.append(literal.trimEnd('\n'))
        }

        override fun visit(node: HtmlBlock) = block(GapAfter(gapPx)) { out.append(node.literal.trimEnd('\n')) }

        override fun visit(node: ThematicBreak) = block(AlignmentSpan.Standard(Layout.Alignment.ALIGN_CENTER), GapAfter(gapPx)) {
            inline(Ornament()) { out.append('◆') }
        }

        override fun visit(node: Text) { out.append(node.literal) }
        override fun visit(node: SoftLineBreak) { out.append('\n') }
        override fun visit(node: HardLineBreak) { out.append('\n') }
        override fun visit(node: HtmlInline) { out.append(node.literal) }
        override fun visit(node: Code) = inline(Face(Typeface.MONOSPACE), RelativeSizeSpan(0.9f), Tint(Role.CODE)) { out.append(node.literal) }

        // Emphasis is how roleplay text marks actions: slanted (the CJK serif has no italic) and softer ink.
        override fun visit(node: Emphasis) = inline(Slant(), Tint(Role.MUTED)) { visitChildren(node) }
        override fun visit(node: StrongEmphasis) = inline(Face(CardType.bold)) { visitChildren(node) }
        override fun visit(node: Link) = inline(UnderlineSpan()) { visitChildren(node) }

        override fun visit(node: Image) {
            val alt = StringBuilder().also { sb -> var c = node.firstChild; while (c != null) { (c as? Text)?.let { sb.append(it.literal) }; c = c.next } }
            inline(Tint(Role.MUTED)) { out.append("〔图").append(if (alt.isNotEmpty()) "：$alt" else "").append("〕") }
        }

        override fun visit(node: CustomNode) {
            if (node is Strikethrough) inline(StrikethroughSpan()) { visitChildren(node) } else visitChildren(node)
        }
    }

    /** Ink by role, resolved per pass. */
    private class Tint(private val role: Role) : CharacterStyle() {
        override fun updateDrawState(tp: TextPaint) { tp.color = Ink.current.of(role) }
    }

    private class Face(private val typeface: Typeface) : MetricAffectingSpan() {
        override fun updateMeasureState(tp: TextPaint) { tp.typeface = typeface }
        override fun updateDrawState(tp: TextPaint) { tp.typeface = typeface }
    }

    private class Slant : MetricAffectingSpan() {
        override fun updateMeasureState(tp: TextPaint) { tp.textSkewX = -0.2f }
        override fun updateDrawState(tp: TextPaint) { tp.textSkewX = -0.2f }
    }

    /** Extra space under the last line of the spanned block. */
    private class GapAfter(private val px: Int) : LineHeightSpan {
        override fun chooseHeight(text: CharSequence, start: Int, end: Int, spanstartv: Int, lineHeight: Int, fm: Paint.FontMetricsInt) {
            if (end == (text as Spanned).getSpanEnd(this)) { fm.descent += px; fm.bottom += px }
        }
    }

    /**
     * The box round a reply's reasoning or tool call: a tinted ground and a bar down its left, gold and framed for a
     * tool call, plain ink for reasoning. Text never holds a colour here either: the tint comes from the ink pass.
     */
    class ProcessBox(val id: Int, private val tool: Boolean, private val inset: Int, private val gap: Int) : LeadingMarginSpan, LineBackgroundSpan, LineHeightSpan {
        private val pad = (gap * 0.45f).toInt()

        override fun getLeadingMargin(first: Boolean) = inset * 2
        override fun drawLeadingMargin(c: Canvas, p: Paint, x: Int, dir: Int, top: Int, baseline: Int, bottom: Int, text: CharSequence, start: Int, end: Int, first: Boolean, layout: Layout?) {}

        override fun chooseHeight(text: CharSequence, start: Int, end: Int, spanstartv: Int, lineHeight: Int, fm: Paint.FontMetricsInt) {
            val s = text as Spanned
            if (start == s.getSpanStart(this)) { fm.ascent -= pad; fm.top -= pad }
            if (end == s.getSpanEnd(this)) { fm.descent += pad + gap; fm.bottom += pad + gap }
        }

        override fun drawBackground(c: Canvas, p: Paint, left: Int, right: Int, top: Int, baseline: Int, bottom: Int, text: CharSequence, start: Int, end: Int, lineNumber: Int) {
            val s = text as Spanned
            val last = end == s.getSpanEnd(this)
            val first = start == s.getSpanStart(this)
            val l = left.toFloat(); val r = right.toFloat(); val t = top.toFloat(); val b = (if (last) bottom - gap else bottom).toFloat()
            val ink = Ink.current.of(if (tool) Role.FOIL else Role.MUTED)
            val before = p.color; val style = p.style
            p.style = Paint.Style.FILL
            p.color = (ink and 0xFFFFFF) or ((if (tool) 0x2E else 0x1C) shl 24)
            c.drawRect(l, t, r, b, p)
            p.color = ink
            c.drawRect(l, t, l + 3f, b, p)
            if (tool) {
                c.drawRect(r - 1.2f, t, r, b, p)
                if (first) c.drawRect(l, t, r, t + 1.2f, p)
                if (last) c.drawRect(l, b - 1.2f, r, b, p)
            }
            p.color = before; p.style = style
        }
    }

    /** The box at [offset] of laid out text, if there is one. */
    fun processAt(text: CharSequence, offset: Int): ProcessBox? =
        (text as? Spanned)?.getSpans(offset, offset, ProcessBox::class.java)?.firstOrNull()

    /** A list item's marker, hung in the margin of its first line. */
    private class Marker(private val marker: String, private val width: Int) : LeadingMarginSpan {
        override fun getLeadingMargin(first: Boolean) = width
        override fun drawLeadingMargin(c: Canvas, p: Paint, x: Int, dir: Int, top: Int, baseline: Int, bottom: Int, text: CharSequence, start: Int, end: Int, first: Boolean, layout: Layout) {
            if ((text as Spanned).getSpanStart(this) != start) return
            val align = p.textAlign
            p.textAlign = Paint.Align.RIGHT
            c.drawText(marker, x + width * 0.62f, baseline.toFloat(), p)
            p.textAlign = align
        }
    }

    /** A vertical rule down the margin of a quote or code block. */
    private class Rule(private val width: Int, private val role: Role, private val stroke: Float) : LeadingMarginSpan {
        override fun getLeadingMargin(first: Boolean) = width
        override fun drawLeadingMargin(c: Canvas, p: Paint, x: Int, dir: Int, top: Int, baseline: Int, bottom: Int, text: CharSequence, start: Int, end: Int, first: Boolean, layout: Layout) {
            val style = p.style; val color = p.color; val sw = p.strokeWidth
            p.style = Paint.Style.FILL; p.color = Ink.current.of(role)
            val lx = x + width * 0.3f
            c.drawRect(lx, top.toFloat(), lx + stroke, bottom.toFloat(), p)
            p.style = style; p.color = color; p.strokeWidth = sw
        }
    }

    /** A thematic break: a short foil rule with a diamond at its middle. */
    private class Ornament : ReplacementSpan() {
        override fun getSize(p: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
            fm?.let { p.getFontMetricsInt(it) }
            return (p.textSize * 7).toInt()
        }

        override fun draw(c: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, p: Paint) {
            val w = p.textSize * 7; val cy = y - p.textSize * 0.35f; val r = p.textSize * 0.16f
            val color = p.color
            p.color = Ink.current.of(Role.FOIL)
            c.drawRect(x, cy - 0.7f, x + w / 2 - r * 2.2f, cy + 0.7f, p)
            c.drawRect(x + w / 2 + r * 2.2f, cy - 0.7f, x + w, cy + 0.7f, p)
            c.drawPath(android.graphics.Path().apply {
                moveTo(x + w / 2, cy - r * 1.4f); lineTo(x + w / 2 + r * 1.4f, cy); lineTo(x + w / 2, cy + r * 1.4f); lineTo(x + w / 2 - r * 1.4f, cy); close()
            }, p)
            p.color = color
        }
    }
}
