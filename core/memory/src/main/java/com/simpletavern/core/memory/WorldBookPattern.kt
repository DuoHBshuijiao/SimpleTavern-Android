package com.simpletavern.core.memory

import com.google.re2j.Pattern
import com.google.re2j.PatternSyntaxException
import com.simpletavern.core.memory.ContentRegexEngine.Budget
import com.simpletavern.core.memory.ContentRegexEngine.BudgetExceeded
import com.simpletavern.core.memory.ContentRegexEngine.GuardedText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.regex.Pattern as JavaPattern
import kotlin.coroutines.CoroutineContext

enum class WorldBookProblem(val message: String, internal val diagnostic: String) {
    INVALID("正则无效或包含不支持的语法", "invalid_worldbook_regex_skipped"),
    COMPLEX("正则过于复杂", "worldbook_regex_too_complex"),
    TOO_LONG("正则超过 4,000 个字符", "worldbook_regex_too_long"),
    WINDOW("扫描文本超过 50 万个字符，请减小扫描深度", "worldbook_scan_too_long"),
    COMPAT_WINDOW("兼容正则最多扫描 32,768 个字符，请减小扫描深度", "worldbook_compat_scan_too_long"),
    TIMEOUT("正则匹配超时，请简化表达式", "worldbook_regex_timeout"),
    BUSY("兼容正则仍在执行，请稍后重试", "worldbook_regex_busy"),
}

/** A non-null sample, including the empty string, represents the first match. */
data class WorldBookHit(val sample: String? = null, val problem: WorldBookProblem? = null)

internal class WorldBookPattern private constructor(
    private val regular: Pattern? = null,
    private val compat: JavaPattern? = null,
    private val never: Boolean = false,
    val problem: WorldBookProblem? = null,
) {
    fun search(text: String?, context: CoroutineContext): WorldBookHit {
        if (problem != null) return WorldBookHit(problem = problem)
        if (never) return WorldBookHit()
        if (text == null || text.length > MAX_SCAN) return WorldBookHit(problem = WorldBookProblem.WINDOW)
        fun sample(start: Int, end: Int) = WorldBookHit(
            if (end - start <= 160) text.substring(start, end) else {
                val limit = start + 160
                text.substring(start, if (text[limit - 1].isHighSurrogate()) limit - 1 else limit) + "…"
            })
        context.ensureActive()
        return try {
            if (regular != null) {
                val matcher = regular.matcher(GuardedText(text, Budget(context, maxReads = 8_000_000)))
                if (matcher.find()) sample(matcher.start(), matcher.end()) else WorldBookHit()
            } else {
                if (text.length > 32_768) return WorldBookHit(problem = WorldBookProblem.COMPAT_WINDOW)
                // Android's native regex may copy a CharSequence and ignore interruption. Bound both
                // the caller's wait and the process-wide number of outstanding compatibility calls.
                // A single stalled native call must not make every later rule wait another 150 ms.
                compatibilityStarted?.let { started ->
                    if (System.nanoTime() - started >= 150_000_000L) return WorldBookHit(problem = WorldBookProblem.BUSY)
                }
                val task = compatibility.submit<WorldBookHit> {
                    compatibilityStarted = System.nanoTime()
                    try {
                        val matcher = checkNotNull(compat).matcher(GuardedText(text, Budget(context)))
                        if (matcher.find()) sample(matcher.start(), matcher.end()) else WorldBookHit()
                    } finally {
                        compatibilityStarted = null
                    }
                }
                try {
                    task.get(150, TimeUnit.MILLISECONDS)
                } catch (failure: ExecutionException) {
                    throw failure.cause ?: failure
                } finally {
                    if (!task.isDone) {
                        task.cancel(true)
                        compatibility.purge()
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("world book matching interrupted")
        } catch (_: TimeoutException) {
            WorldBookHit(problem = WorldBookProblem.TIMEOUT)
        } catch (_: RejectedExecutionException) {
            WorldBookHit(problem = WorldBookProblem.BUSY)
        } catch (_: BudgetExceeded) {
            WorldBookHit(problem = WorldBookProblem.TIMEOUT)
        } catch (_: StackOverflowError) {
            WorldBookHit(problem = WorldBookProblem.COMPLEX)
        } catch (_: RuntimeException) {
            WorldBookHit(problem = WorldBookProblem.INVALID)
        }
    }

    companion object {
        const val MAX_SCAN = 500_000
        @Volatile private var compatibilityStarted: Long? = null
        private val compatibility = ThreadPoolExecutor(
            1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(1),
            { task -> Thread(task, "WorldBookRegex").apply { isDaemon = true } },
        ).apply { allowCoreThreadTimeOut(true) }

        // Same literal policy as desktop regex_compat.py. An unknown or repeated flag means
        // the whole string is a plain pattern, preserving paths and literal slashes.
        private fun parse(raw: String): Pair<String, String> {
            val text = raw.trim()
            if (text.startsWith('/')) {
                var inClass = false
                var index = 1
                while (index < text.length) {
                    when (text[index]) {
                        '\\' -> index++
                        '[' -> inClass = true
                        ']' -> inClass = false
                        '/' -> if (!inClass) {
                            val flags = text.substring(index + 1).lowercase()
                            if (flags.all { it in "imsu" } && flags.toSet().size == flags.length)
                                return text.substring(1, index) to flags
                            break
                        }
                    }
                    index++
                }
            }
            return text to ""
        }

        fun compile(raw: String, multiline: Boolean): WorldBookPattern {
            if (raw.length > 4_000) return WorldBookPattern(problem = WorldBookProblem.TOO_LONG)
            val (body, flags) = parse(raw)
            // The Rikka importer writes this sentinel for entries with no keywords.
            if (body == "(?!)") return WorldBookPattern(never = true)
            val multi = multiline || 'm' in flags
            return try {
                var options = if (multi) Pattern.MULTILINE else 0
                if ('i' in flags) options = options or Pattern.CASE_INSENSITIVE
                if ('s' in flags) options = options or Pattern.DOTALL
                val compiled = Pattern.compile(body, options)
                if (compiled.programSize() > 10_000) WorldBookPattern(problem = WorldBookProblem.COMPLEX)
                else WorldBookPattern(regular = compiled)
            } catch (_: PatternSyntaxException) {
                // Keep existing Java-only rules, notably selective SillyTavern keys, lookarounds
                // and backreferences. Malformed expressions must fail both compilers.
                try {
                    var options = if (multi) JavaPattern.MULTILINE else 0
                    if ('i' in flags) options = options or JavaPattern.CASE_INSENSITIVE or JavaPattern.UNICODE_CASE
                    if ('s' in flags) options = options or JavaPattern.DOTALL
                    WorldBookPattern(compat = JavaPattern.compile(body, options))
                } catch (_: IllegalArgumentException) {
                    WorldBookPattern(problem = WorldBookProblem.INVALID)
                } catch (_: StackOverflowError) {
                    WorldBookPattern(problem = WorldBookProblem.COMPLEX)
                }
            } catch (_: StackOverflowError) {
                WorldBookPattern(problem = WorldBookProblem.COMPLEX)
            }
        }
    }
}
