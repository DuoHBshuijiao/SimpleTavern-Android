package com.simpletavern.core.memory

import com.google.re2j.Pattern
import com.google.re2j.PatternSyntaxException
import com.simpletavern.core.model.*
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Original messages are immutable. Each rule commits its projections and extractions together. */
internal object ContentRegexEngine {
    private const val MAX_OUTPUT = 100_000
    private const val MAX_EXTRACT = 60_000
    private const val MAX_ITEMS = 256
    private const val LIMIT_MS = 150L

    // Android's replacement dialect depends on OS, target SDK and app-compat flags.
    private val greedyKotlinGroups by lazy {
        java.util.regex.Pattern.compile("()()()()()()()()()()").matcher("").replaceAll("\$10").isEmpty()
    }

    /** Keep compiled expressions (and sanitized failures) but never matchers or message text. */
    private class Patterns<T : Any>(private val compile: (String) -> T) {
        private val entries = LinkedHashMap<String, Result<T>>(128, .75f, true)
        private var weight = 0

        private fun cost(key: String, result: Result<T>) =
            key.length + ((result.getOrNull() as? Pattern)?.programSize() ?: 0)

        fun get(raw: String): T {
            if (raw.length > 4_000) throw StError.Validation("正则表达式最多 4000 个字符")
            return synchronized(entries) {
                entries[raw]?.let { return@synchronized it }
                val value = try { Result.success(compile(raw)) }
                catch (error: StError) { Result.failure(error) }
                catch (_: StackOverflowError) { Result.failure(StError.Validation("正则嵌套过深，请简化表达式")) }
                entries[raw] = value
                weight += cost(raw, value)
                // A full 100-rule library should stay warm, except for unusually large programs.
                while (entries.size > 128 || weight > 64_000) {
                    val first = entries.entries.first()
                    weight -= cost(first.key, first.value)
                    entries.remove(first.key)
                }
                value
            }.getOrThrow()
        }
    }

    private val kotlinPatterns = Patterns { raw ->
        try { Regex(raw) }
        catch (_: java.util.regex.PatternSyntaxException) { throw StError.Validation("Kotlin 正则语法无效") }
    }
    private val re2Patterns = Patterns(::compile)

    internal class BudgetExceeded : RuntimeException()
    internal class Budget(private val context: CoroutineContext, private val maxReads: Int = 1_000_000) {
        private val started = System.nanoTime()
        private var accesses = 0
        fun check() {
            if (++accesses % 256 == 0) {
                context.ensureActive()
                if (accesses > maxReads || System.nanoTime() - started > LIMIT_MS * 1_000_000L) throw BudgetExceeded()
            }
        }
    }

    internal class GuardedText(private val text: String, private val budget: Budget) : CharSequence {
        override val length: Int get() { budget.check(); return text.length }
        override fun get(index: Int): Char { budget.check(); return text[index] }
        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = GuardedText(text.substring(startIndex, endIndex), budget)
        override fun toString(): String { budget.check(); return text }
    }

    /**
     * RE2/J expands counted repetitions before programSize() can be inspected. Reject explosive
     * repeats such as nested thousand-fold groups before allocating millions of instructions.
     * This generous upper guard only estimates expanded atoms. RE2 still validates the grammar.
     */
    private fun checkExpansion(body: String) {
        if ('{' !in body) return
        val groups = IntArray(body.length)
        var depth = 0
        var atoms = 0
        var last = 0
        var quoted = false
        var inClass = false
        var i = 0
        while (i < body.length) {
            val c = body[i++]
            when {
                quoted && c == '\\' && body.getOrNull(i) == 'E' -> { quoted = false; i++ }
                quoted -> last = atoms++
                c == '\\' && i < body.length -> {
                    val escaped = body[i++]
                    if (!inClass && escaped == 'Q') quoted = true
                    else if (!inClass) {
                        if (escaped in "xpP" && body.getOrNull(i) == '{') {
                            val end = body.indexOf('}', i + 1)
                            if (end > 0) i = end + 1
                        }
                        last = atoms++
                    }
                }
                inClass -> if (c == ']') inClass = false
                c == '[' -> { inClass = true; last = atoms++ }
                c == '(' -> groups[depth++] = atoms
                c == ')' && depth > 0 -> { last = groups[--depth]; atoms++ }
                c == '{' && i < body.length && body[i] in '0'..'9' -> {
                    val first = i
                    while (i < body.length && body[i] in '0'..'9') i++
                    val min = body.substring(first, i).toIntOrNull() ?: 0
                    var repetitions = min
                    if (body.getOrNull(i) == ',') {
                        val second = ++i
                        while (i < body.length && body[i] in '0'..'9') i++
                        val max = body.substring(second, i).toIntOrNull()
                        repetitions = max ?: min
                    }
                    if (body.getOrNull(i) == '}' && repetitions in 1..1000) {
                        i++
                        atoms = last + (atoms - last) * repetitions
                        if (atoms > 40_000) throw StError.Validation("重复次数展开后过大，请简化表达式")
                    }
                }
                else -> last = atoms++
            }
        }
    }

    private fun compile(raw: String): Pattern {
        var body = raw.trim()
        var flags = Pattern.MULTILINE or Pattern.DOTALL
        if (body.startsWith('/')) {
            var escaped = false
            var inClass = false
            for (i in 1 until body.length) {
                val c = body[i]
                if (escaped) { escaped = false; continue }
                when (c) {
                    '\\' -> escaped = true
                    '[' -> inClass = true
                    ']' -> inClass = false
                    '/' -> if (!inClass) {
                        val suffix = body.substring(i + 1).lowercase()
                        // A plain path containing further slashes is not a delimited expression.
                        if ('/' in suffix) break
                        if (suffix.any { it !in "imsu" } || suffix.toSet().size != suffix.length)
                            throw StError.Unsupported("标志仅支持不重复的 i、m、s、u。全局匹配请在匹配方式中选择")
                        body = body.substring(1, i)
                        if ('i' in suffix) flags = flags or Pattern.CASE_INSENSITIVE
                        break
                    }
                }
            }
        }
        if (body.contains("(?P<") || body.contains("(?P=") || body.contains("\\g<"))
            throw StError.Unsupported("请使用数字分组，当前引擎不支持 Python 命名语法")
        checkExpansion(body)
        val pattern = try { Pattern.compile(body, flags) }
        catch (_: PatternSyntaxException) { throw StError.Unsupported("请检查正则语法。RE2 不支持前后查找和模式中的反向引用") }
        if (pattern.programSize() > 10_000) throw StError.Validation("正则过于复杂，请减少分支或重复次数")
        return pattern
    }

    private fun validateFields(rule: ContentRegexRule) {
        if (rule.id.isBlank() || rule.id.length > 200) throw StError.Validation("规则标识不能为空或超过 200 个字符")
        if ((rule.name?.length ?: 0) > 200) throw StError.Validation("名称最多 200 个字符")
        if ((rule.replacement?.length ?: 0) > 12_000) throw StError.Validation("替换内容最多 12000 个字符")
        if (rule.scanDepthOverride?.let { it !in 1..500 } == true) throw StError.Validation("扫描深度应为 1 到 500")
        if (rule.action !in setOf("remove", "replace", "extract", "extract_and_replace") ||
            rule.matchMode !in setOf("first", "global") || rule.extractSource !in setOf("whole_match", "capture_group") ||
            rule.extractGroupIndex?.let { it < 0 } == true || rule.engine !in setOf("re2", "kotlin") ||
            rule.roles.any { it != ChatRole.user && it != ChatRole.assistant })
            throw StError.Validation("规则的操作、范围或分组设置无效")
        if (rule.engine == "kotlin" && (rule.action != "replace" || rule.matchMode != "global"))
            throw StError.Validation("Kotlin 兼容规则仅支持全局替换")
        if (rule.visualOnly && rule.action !in setOf("remove", "replace"))
            throw StError.Validation("仅显示适用于移除或替换。要同时提取，请选择提取并替换")
    }

    /** Disabled imported expressions remain editable even when their source dialect isn't supported. */
    fun validate(rule: ContentRegexRule) {
        validateFields(rule)
        if (!rule.enabled) return
        if (rule.engine == "kotlin") {
            kotlinReplacement(rule.replacement.orEmpty(), kotlinPatterns.get(rule.pattern))
        } else if (rule.pattern.isNotBlank()) {
            val pattern = re2Patterns.get(rule.pattern)
            replacement(rule, pattern.groupCount())
        }
    }

    private fun listProblem(rules: List<ContentRegexRule>): RegexRuleError? {
        if (rules.size > 100) return RegexRuleError("", "validation", "规则总数最多 100 条")
        val ids = hashSetOf<String>()
        for (rule in rules) {
            if (rule.id.length > 200) return RegexRuleError("", "validation", "规则标识不能超过 200 个字符")
            if (!ids.add(rule.id)) return RegexRuleError(rule.id, "validation", "规则标识重复")
        }
        return null
    }

    /** Explicit checks also diagnose disabled drafts and references that have no capture to read. */
    suspend fun validateDraft(rules: List<ContentRegexRule>): List<RegexRuleError> = withContext(Dispatchers.Default) {
        listProblem(rules)?.let { return@withContext listOf(it) }
        rules.mapNotNull { rule ->
            ensureActive()
            try {
                validateFields(rule)
                if (rule.engine == "kotlin") {
                    val pattern = kotlinPatterns.get(rule.pattern)
                    kotlinReplacement(rule.replacement.orEmpty(), pattern)
                } else {
                    if (rule.pattern.isBlank()) throw StError.Validation("请填写正则表达式")
                    val groups = re2Patterns.get(rule.pattern).groupCount()
                    replacement(rule, groups)
                    if (rule.action.startsWith("extract") && rule.extractSource == "capture_group" &&
                        (rule.extractGroupIndex ?: 1) > groups)
                        throw StError.Validation("提取分组不存在。表达式包含 $groups 个捕获分组")
                }
                null
            } catch (e: Exception) { problem(rule, e) }
        }
    }

    suspend fun previewDraft(text: String, rules: List<ContentRegexRule>, role: ChatRole = ChatRole.assistant,
        reasoning: Boolean = false): ContentRegexOutput = apply(text, rules, role, reasoning = reasoning, preview = true)

    private fun problem(rule: ContentRegexRule, error: Exception): RegexRuleError = when (error) {
        is CancellationException -> throw error
        is BudgetExceeded -> RegexRuleError(rule.id, "budget", "匹配超时或结果过多，请缩小匹配范围")
        is StError -> RegexRuleError(rule.id, error.code, error.message)
        else -> RegexRuleError(rule.id, "regex", "表达式或替换分组无效")
    }

    private data class Run(val text: String, val hits: Int)
    private data class Step(val persisted: String, val display: String, val hits: Int)

    suspend fun apply(text: String, rules: List<ContentRegexRule>, role: ChatRole = ChatRole.assistant,
        sourceProcessed: Boolean = false, reasoning: Boolean = false, preview: Boolean = false): ContentRegexOutput =
        withContext(Dispatchers.Default) {
            val rejected = if (text.length > 50_000) RegexRuleError("", "budget", "正文超过 50000 个字符，已保留原文")
                else listProblem(rules)
            if (rejected != null) return@withContext ContentRegexOutput(text, text, errors = listOf(rejected),
                sourceProcessed = sourceProcessed, messageRole = role)
            var persisted = text
            var display = text
            val extracts = mutableListOf<RegexExtraction>()
            var extractedChars = 0
            val errors = mutableListOf<RegexRuleError>()
            val counts = if (preview) linkedMapOf<String, Int>() else null
            // RikkaHub applies its visual transforms only after the ordinary assistant/user pipeline.
            val pipeline = rules.sortedWith(compareBy({ it.engine == "kotlin" && it.visualOnly }, { it.order }, { it.id }))
            for (rule in pipeline) {
                ensureActive()
                if (!rule.enabled || role !in rule.roles || reasoning && (role != ChatRole.assistant || !rule.applyToReasoning) ||
                    rule.pattern.isBlank() && rule.engine != "kotlin" || rule.engine == "kotlin" && sourceProcessed && !rule.visualOnly)
                    continue
                try {
                    validateFields(rule)
                    val fresh = mutableListOf<RegexExtraction>()
                    val step = if (rule.engine == "kotlin") {
                        kotlinStep(rule, persisted, display)
                    } else {
                        re2Step(rule, persisted, display, fresh, MAX_ITEMS - extracts.size, MAX_EXTRACT - extractedChars)
                    }
                    ensureActive()
                    persisted = step.persisted
                    display = step.display
                    extracts += fresh
                    extractedChars += fresh.sumOf { it.value.length + it.matchedText.length }
                    counts?.put(rule.id, step.hits)
                } catch (_: StackOverflowError) {
                    errors += RegexRuleError(rule.id, "budget", "正则嵌套过深，请简化表达式")
                } catch (e: Exception) { errors += problem(rule, e) }
            }
            ContentRegexOutput(persisted, display, extracts, errors, sourceProcessed, role, counts.orEmpty())
        }

    private suspend fun re2Step(rule: ContentRegexRule, persisted: String, display: String,
        extracts: MutableList<RegexExtraction>, remainingItems: Int, remainingChars: Int): Step {
        val context = currentCoroutineContext()
        val pattern = re2Patterns.get(rule.pattern)
        val pieces = replacement(rule, pattern.groupCount())
        val budget = Budget(context)
        var room = remainingChars
        val name = rule.name?.trim()?.takeIf(String::isNotEmpty) ?: rule.pattern.trim().let {
            it.take(if (it.splitsPair(50)) 49 else 50)
        }

        fun transform(input: String, collect: Boolean, replace: Boolean): Run {
            val matcher = pattern.matcher(GuardedText(input, budget))
            val output = if (replace) StringBuilder() else null
            var end = 0
            var count = 0
            while (matcher.find()) {
                context.ensureActive()
                val from = matcher.start()
                val to = matcher.end()
                // Some matchers advance just one UTF-16 unit after a zero-width match.
                if (input.splitsPair(from) || input.splitsPair(to)) continue
                if (++count > 128) throw BudgetExceeded()
                if (collect) {
                    val index = if (rule.extractSource == "capture_group") rule.extractGroupIndex ?: 1 else 0
                    val first = if (index <= matcher.groupCount()) matcher.start(index) else -1
                    if (first >= 0) {
                        val last = matcher.end(index)
                        if (last > first) {
                            room -= (last - first) + (to - from)
                            if (extracts.size >= remainingItems || room < 0) throw BudgetExceeded()
                            val matched = input.substring(from, to)
                            val value = if (first == from && last == to) matched else input.substring(first, last)
                            extracts += RegexExtraction(rule.id, name, rule.action, value, matched, from, to)
                        }
                    }
                }
                if (output != null) {
                    output.copyRange(input, end, from)
                    for (piece in pieces) {
                        budget.check()
                        when (piece) {
                            is Text -> output.copyRange(piece.value)
                            is Group -> output.copyRange(input, matcher.start(piece.index), matcher.end(piece.index))
                            is Named -> error("RE2 requires numeric references")
                        }
                    }
                    end = to
                }
                if (rule.matchMode == "first") break
            }
            if (output == null || count == 0) return Run(input, count)
            output.copyRange(input, end, input.length)
            return Run(output.toString(), count)
        }

        val extract = rule.action.startsWith("extract")
        if (rule.visualOnly) {
            val shown = transform(display, false, true)
            return Step(persisted, shown.text, shown.hits)
        }
        if (persisted == display) {
            val run = transform(persisted, extract, rule.action != "extract")
            return Step(if (extract) persisted else run.text, run.text, run.hits)
        }
        val contextRun = transform(persisted, extract, !extract)
        if (rule.action == "extract") return Step(persisted, display, contextRun.hits)
        val shown = transform(display, false, true)
        return Step(contextRun.text, shown.text, if (extract) contextRun.hits else maxOf(contextRun.hits, shown.hits))
    }

    private fun String.splitsPair(index: Int): Boolean =
        index in 1 until length && this[index - 1].isHighSurrogate() && this[index].isLowSurrogate()

    private fun StringBuilder.copyRange(source: String, start: Int = 0, end: Int = source.length) {
        if (start < 0) return // An optional group did not participate.
        if (end - start > MAX_OUTPUT - length) throw BudgetExceeded()
        append(source, start, end)
    }

    private sealed interface Piece
    private class Text(val value: String) : Piece
    private class Group(val index: Int) : Piece
    private class Named(val name: String) : Piece

    private fun replacement(rule: ContentRegexRule, groups: Int): List<Piece> =
        if (rule.action == "replace" || rule.action == "extract_and_replace")
            parseReplacement(rule.replacement.orEmpty(), groups)
        else emptyList()

    private fun kotlinReplacement(template: String, pattern: Regex): List<Piece> =
        parseReplacement(template, pattern.toPattern().matcher("").groupCount(), pattern.pattern)

    /** Parse once per rule. RE2 uses desktop numeric groups, Kotlin follows the device's Matcher. */
    private fun parseReplacement(template: String, groups: Int, kotlinPattern: String? = null): List<Piece> {
        if (template.isEmpty()) return emptyList()
        val kotlin = kotlinPattern != null
        val pieces = mutableListOf<Piece>()
        val literal = StringBuilder()
        fun flush() {
            if (literal.isNotEmpty()) {
                pieces += Text(literal.toString())
                literal.setLength(0)
            }
        }
        fun addGroup(index: Int?) {
            if (index == null || index !in 0..groups)
                throw StError.Validation("替换分组不存在。表达式包含 $groups 个捕获分组")
            flush()
            pieces += Group(index)
        }
        var i = 0
        fun numeric() {
            val first = i++
            if (kotlin) {
                var number = template[first] - '0'
                while (greedyKotlinGroups && i < template.length && template[i] in '0'..'9') {
                    val next = number * 10 + (template[i] - '0')
                    if (next > groups) break
                    number = next
                    i++
                }
                addGroup(number)
            } else {
                while (i < template.length && template[i] in '0'..'9') i++
                addGroup(template.substring(first, i).toIntOrNull())
            }
        }
        while (i < template.length) {
            val c = template[i++]
            val next = template.getOrNull(i)
            when {
                c == '$' && next != null && next in '0'..'9' -> numeric()
                c == '$' && !kotlin && next == '$' -> { literal.append('$'); i++ }
                c == '$' && kotlin && next == '{' -> {
                    val end = template.indexOf('}', i + 1)
                    if (end < 0) throw StError.Validation("命名替换分组缺少右花括号")
                    val name = template.substring(i + 1, end)
                    if (name.isEmpty() || "(?<$name>" !in kotlinPattern!!) throw StError.Validation("命名替换分组不存在")
                    flush()
                    pieces += Named(name)
                    i = end + 1
                }
                c == '$' && kotlin -> {
                    if (next == null || greedyKotlinGroups || next == '$') throw StError.Validation("Kotlin 替换分组无效")
                    // Legacy Android treats a dollar followed by a nonnumeric character as that character.
                    literal.append(next)
                    i++
                }
                c == '\\' -> {
                    if (next == null) throw StError.Validation("替换内容末尾的转义符不完整")
                    if (!kotlin && next in '0'..'9') {
                        numeric()
                        continue
                    }
                    i++
                    when {
                        kotlin || next == '\\' -> literal.append(next)
                        next == 'n' -> literal.append('\n')
                        next == 'r' -> literal.append('\r')
                        next == 't' -> literal.append('\t')
                        next == 'g' && template.getOrNull(i) == '<' -> {
                            val end = template.indexOf('>', ++i)
                            if (end < 0) throw StError.Validation("替换分组缺少右尖括号")
                            val index = template.substring(i, end)
                            if (index.any { it !in '0'..'9' }) throw StError.Unsupported("请使用数字替换分组")
                            addGroup(index.toIntOrNull())
                            i = end + 1
                        }
                        else -> throw StError.Unsupported("替换内容包含不支持的转义符")
                    }
                }
                else -> literal.append(c)
            }
        }
        flush()
        return pieces
    }

    // Android's native matcher may copy the input, bypassing CharSequence access checks.
    // Bound callers' wait and keep at most one native job active, even if ICU ignores interrupts.
    private val nativeGate = Mutex()
    @Volatile private var nativeSince: Long? = null
    private val nativeWorker = ThreadPoolExecutor(
        1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(1),
        { task -> Thread(task, "ContentRegex").apply { isDaemon = true } },
    ).apply { allowCoreThreadTimeOut(true) }

    private suspend fun kotlinStep(rule: ContentRegexRule, persisted: String, display: String): Step = nativeGate.withLock {
        nativeSince?.let { if (System.nanoTime() - it > LIMIT_MS * 1_000_000L) throw BudgetExceeded() }
        withTimeoutOrNull(LIMIT_MS) {
            suspendCancellableCoroutine<Step> { waiting ->
                val task = try {
                    nativeWorker.submit {
                        nativeSince = System.nanoTime()
                        val result = try {
                            runCatching { kotlinStepBlocking(rule, persisted, display, waiting.context) }
                        } finally {
                            nativeSince = null
                        }
                        waiting.resumeWith(result)
                    }
                } catch (_: RejectedExecutionException) {
                    throw BudgetExceeded()
                }
                waiting.invokeOnCancellation { task.cancel(true); nativeWorker.purge() }
            }
        } ?: throw BudgetExceeded()
    }

    private fun kotlinStepBlocking(rule: ContentRegexRule, persisted: String, display: String, context: CoroutineContext): Step {
        context.ensureActive()
        val pattern = kotlinPatterns.get(rule.pattern)
        val pieces = kotlinReplacement(rule.replacement.orEmpty(), pattern)
        val budget = Budget(context)
        fun transform(input: String): Run {
            val matcher = pattern.toPattern().matcher(GuardedText(input, budget))
            val output = StringBuilder()
            var end = 0
            var count = 0
            while (matcher.find()) {
                context.ensureActive()
                if (input.splitsPair(matcher.start()) || input.splitsPair(matcher.end())) continue
                count++
                output.copyRange(input, end, matcher.start())
                for (piece in pieces) {
                    budget.check()
                    when (piece) {
                        is Text -> output.copyRange(piece.value)
                        is Group -> output.copyRange(input, matcher.start(piece.index), matcher.end(piece.index))
                        is Named -> output.copyRange(input, matcher.start(piece.name), matcher.end(piece.name))
                    }
                }
                end = matcher.end()
            }
            if (count == 0) return Run(input, 0)
            output.copyRange(input, end, input.length)
            return Run(output.toString(), count)
        }
        val shown = transform(display)
        if (rule.visualOnly) return Step(persisted, shown.text, shown.hits)
        val sent = if (persisted == display) shown else transform(persisted)
        return Step(sent.text, shown.text, maxOf(sent.hits, shown.hits))
    }
}
