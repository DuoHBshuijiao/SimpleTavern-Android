package com.simpletavern.core.memory

import com.simpletavern.core.model.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class ContentRegexEngineTest {
    private val engine = ContentRegexEngine

    private fun replace(id: String, pattern: String, template: String = "") =
        ContentRegexRule(id, pattern = pattern, action = "replace", replacement = template)

    private fun imported(id: String, pattern: String, template: String) =
        replace(id, pattern, template).copy(engine = "kotlin", applyToReasoning = true)

    @Test fun orderAndExtractionFollowTheWorkingContextWhileTheDisplayMayDiverge() = runBlocking {
        val source = "🌿[note]HP=42"
        val rules = listOf(
            replace("z", "42", "43").copy(order = 2),
            replace("a", "HP=([0-9]+)", "隐藏").copy(order = 2, name = "  生命值  ",
                action = "extract_and_replace", extractSource = "capture_group"),
            ContentRegexRule("remove", order = 1, pattern = """\[note]"""),
            replace("view", "隐藏", "…").copy(order = 3, visualOnly = true),
            replace("read", "HP=43").copy(order = 4, action = "extract"),
        )
        val result = engine.previewDraft(source, rules)
        assertTrue(result.errors.toString(), result.errors.isEmpty())
        assertEquals("🌿HP=43", result.persistedText)
        assertEquals("🌿…", result.displayText)
        assertEquals(listOf("42", "HP=43"), result.extractedItems.map { it.value })
        val first = result.extractedItems.first()
        assertEquals("生命值", first.ruleName)
        assertEquals("HP=42", first.matchedText)
        assertEquals(2, first.start)
        assertEquals(7, first.end)
        assertEquals(listOf("remove", "a", "z", "view", "read"), result.matchCounts.keys.toList())
        assertTrue(result.matchCounts.values.all { it == 1 })
        val saved = engine.apply(source, rules)
        assertEquals(saved, result.copy(matchCounts = emptyMap()))
        val json = Json.encodeToString(ContentRegexOutput.serializer(), result)
        assertFalse("matchCounts" in json)
        assertEquals(saved, Json.decodeFromString(ContentRegexOutput.serializer(), json))
    }

    @Test fun desktopLiteralFlagsSubstitutionAndFirstOnlyAreIndependent() = runBlocking {
        val rule = replace("write", """  /^item[//](\d+).end$/IMSU  """,
            """$$ $0 $1 \1 \g<1>\n\t\\\r""").copy(matchMode = "first")
        val result = engine.previewDraft("top\nITEM/42\nend\nITEM/19\nend", listOf(rule))
        assertTrue(result.errors.toString(), result.errors.isEmpty())
        assertEquals("top\n$ ITEM/42\nend 42 42 42\n\t\\\r\nITEM/19\nend", result.persistedText)
        assertEquals(1, result.matchCounts["write"])
        assertEquals("yes", engine.previewDraft("a/b", listOf(replace("path", """/a\/b/""", "yes"))).displayText)
        val escaped = replace("spaces", "/ x /", "!")
        assertEquals("x!x", engine.previewDraft("x x x", listOf(escaped)).displayText)
    }

    @Test fun zeroWidthMatchesIncludeTheEndButNeverSplitSurrogatePairs() = runBlocking {
        for (rule in listOf(replace("empty", "//", "|"), imported("empty", "", "|"))) {
            for ((source, expected) in listOf("a🌸b" to "|a|🌸|b|", "" to "|", "🌸" to "|🌸|")) {
                val result = engine.previewDraft(source, listOf(rule))
                assertTrue(result.errors.toString(), result.errors.isEmpty())
                assertEquals(expected, result.displayText)
                assertEquals(source.codePointCount(0, source.length) + 1, result.matchCounts["empty"])
            }
        }
    }

    @Test fun countsDistinguishNoMatchFromSkippedAndFromIdentityReplacements() = runBlocking {
        val rules = listOf(
            replace("identity", "x", "$0"), replace("miss", "y"),
            replace("disabled", "x").copy(enabled = false),
            replace("user", "x").copy(roles = setOf(ChatRole.user)),
            replace("think", "x", "r").copy(applyToReasoning = true),
        )
        val assistant = engine.previewDraft("xx", rules)
        assertEquals(mapOf("identity" to 2, "miss" to 0, "think" to 2), assistant.matchCounts)
        assertEquals("rr", assistant.displayText)
        assertEquals(mapOf("think" to 2), engine.previewDraft("xx", rules, reasoning = true).matchCounts)
        val user = engine.previewDraft("xx", rules, ChatRole.user, reasoning = true)
        assertEquals(ChatRole.user, user.messageRole)
        assertTrue(user.matchCounts.isEmpty())
        assertEquals("xx", user.persistedText)
    }

    @Test fun optionalAndMissingCaptureGroupsProduceNoEmptyExtraction() = runBlocking {
        val rule = ContentRegexRule("group", pattern = "(X)?Y", action = "extract", extractSource = "capture_group")
        val result = engine.previewDraft("Y XY", listOf(rule))
        assertEquals(2, result.matchCounts["group"])
        assertEquals("X", result.extractedItems.single().value)
        val absent = rule.copy(extractGroupIndex = 2)
        val legacy = engine.apply("Y XY", listOf(absent))
        assertTrue(legacy.extractedItems.isEmpty())
        assertTrue(legacy.errors.isEmpty())
        assertEquals("validation", engine.validateDraft(listOf(absent)).single().code)
        assertEquals(listOf("Y", "XY"), engine.apply("Y XY", listOf(rule.copy(extractGroupIndex = 0)))
            .extractedItems.map { it.value })
    }

    @Test fun explicitDraftChecksCatchBadPatternsAndReplacementsWithoutNeedingAMatch() = runBlocking {
        val invalid = listOf(
            replace("syntax", "[private-source"), replace("backref", """(a)\1"""),
            replace("behind", "(?<=x)y"), replace("named", "(?P<name>x)"),
            replace("duplicate", "/x/ii"), replace("flag", "/x/g"),
            replace("numeric", "(x)", "$2"), replace("python", "x", """\g<negative>"""),
            replace("last", "x", "\\"), replace("kotlin", "x", "$1").copy(engine = "kotlin"),
            replace("empty", "  "), replace("visual", "x").copy(action = "extract", visualOnly = true),
            replace("maxPattern", "x".repeat(4001)), replace("maxReplacement", "x", "y".repeat(12001)),
            replace("scope", "x").copy(roles = setOf(ChatRole.tool)),
        )
        val issues = engine.validateDraft(invalid)
        assertEquals(invalid.map { it.id }, issues.map { it.ruleId })
        assertTrue(issues.none { "private-source" in it.message })
        val disabled = invalid.first().copy(enabled = false)
        engine.validate(disabled)
        assertEquals("syntax", engine.validateDraft(listOf(disabled)).single().ruleId)
        assertTrue(engine.apply("test", listOf(disabled)).errors.isEmpty())
        assertTrue(engine.validateDraft(listOf(replace("x", "(x)", "$1$$"))).isEmpty())
    }

    @Test fun repetitionBudgetIsCheckedBeforeExpandingLargeGroups() = runBlocking {
        val dangerous = replace("large", "((?:ab){900}){40}")
        val error = engine.validateDraft(listOf(dangerous)).single()
        assertEquals("validation", error.code)
        assertTrue("展开" in error.message)
        val ordinary = replace("small", """\p{Han}{2}[()]{2}""", "ok")
        assertEquals("ok", engine.previewDraft("中文()", listOf(ordinary)).displayText)
        val quoted = replace("quoted", """\Q((ab){900}){40}\E""", "ok")
        assertEquals("ok", engine.previewDraft("((ab){900}){40}", listOf(quoted)).displayText)
    }

    @Test fun oversizedOrAmbiguousDraftLeavesTheWholeInputAlone() = runBlocking {
        val rule = replace("id", "x", "ok")
        val source = "x".repeat(50_001)
        val result = engine.previewDraft(source, listOf(rule))
        assertSame(source, result.persistedText)
        assertSame(source, result.displayText)
        assertEquals("budget", result.errors.single().code)
        assertTrue(result.matchCounts.isEmpty())
        for (rules in listOf(listOf(rule, rule), List(101) { rule.copy(id = it.toString()) })) {
            assertEquals("validation", engine.validateDraft(rules).single().code)
            val failed = engine.previewDraft("x", rules)
            assertEquals("x", failed.displayText)
            assertEquals("validation", failed.errors.single().code)
        }
    }

    @Test fun aFailedRuleCannotPartiallyTransformEitherProjectionOrEnqueueExtractions() = runBlocking {
        val rules = listOf(
            replace("a", "start", "ok"),
            replace("b", "x", "!").copy(action = "extract_and_replace"),
            replace("c", "end", "done"),
        )
        val input = "start" + "x".repeat(129) + "end"
        val result = engine.previewDraft(input, rules)
        assertEquals("b", result.errors.single().ruleId)
        assertEquals("budget", result.errors.single().code)
        assertEquals("ok" + "x".repeat(129) + "done", result.persistedText)
        assertEquals(result.persistedText, result.displayText)
        assertTrue(result.extractedItems.isEmpty())
        assertEquals(mapOf("a" to 1, "c" to 1), result.matchCounts)
        val allowed = engine.previewDraft("x".repeat(128), listOf(rules[1]))
        assertEquals(128, allowed.extractedItems.size)
        assertEquals("!".repeat(128), allowed.displayText)
    }

    @Test fun outputAndExtractionLimitsAreCheckedBeforeLargeCopies() = runBlocking {
        val text = "a".repeat(50_000)
        val repeat = replace("r", "^(.+)$", "$1$1")
        assertEquals(100_000, engine.previewDraft(text, listOf(repeat)).displayText.length)
        for (bad in listOf(repeat.copy(replacement = "$1$1!"), repeat.copy(action = "extract_and_replace"),
            imported("native", "^(.+)$", "$1$1!"))) {
            val failed = engine.previewDraft(text, listOf(bad))
            assertEquals("budget", failed.errors.single().code)
            assertEquals(text, failed.displayText)
            assertEquals(text, failed.persistedText)
            assertTrue(failed.extractedItems.isEmpty())
        }
        val three = List(3) { ContentRegexRule("$it", action = "extract", pattern = "x") }
        val capped = engine.previewDraft("x".repeat(128), three)
        assertEquals(256, capped.extractedItems.size)
        assertEquals("2", capped.errors.single().ruleId)
        assertFalse("2" in capped.matchCounts)
    }

    @Test fun rikkaOrdinaryRulesPrecedeVisualOnesAndImportedHistoryIsNotProcessedTwice() = runBlocking {
        val rules = listOf(
            imported("visual", "AB", "screen").copy(visualOnly = true),
            imported("content", "(?<=#)(?<one>a)(b)", "AB").copy(order = 10),
        )
        val result = engine.previewDraft("#ab", rules)
        assertEquals("#AB", result.persistedText)
        assertEquals("#screen", result.displayText)
        assertEquals(listOf("content", "visual"), result.matchCounts.keys.toList())
        val prior = engine.apply("#ab#AB", rules, sourceProcessed = true, reasoning = true)
        assertEquals("#ab#AB", prior.persistedText)
        assertEquals("#ab#screen", prior.displayText)
        val named = imported("native", "(?<one>a)(b)?", "\${one}-\$2-\$0")
        assertEquals("a--a a-b-ab", engine.previewDraft("a ab", listOf(named)).displayText)
        val repeated = engine.previewDraft("x".repeat(1000), listOf(imported("k", "x", "y")))
        assertEquals("y".repeat(1000), repeated.displayText)
    }

    @Test fun slowCompatibilityPatternsCannotBlockLaterRulesOrOtherDrafts() = runBlocking {
        val source = "a".repeat(8000) + "!"
        val slow = imported("a", "(a+)+$", "never")
        val result = withTimeout(3000) { engine.previewDraft(source, listOf(slow, replace("b", "!$", "?"))) }
        assertEquals("budget", result.errors.single().code)
        assertEquals("a".repeat(8000) + "?", result.displayText)
        val next = withTimeout(3000) { engine.previewDraft("abc", listOf(imported("ok", "b", "B"))) }
        assertEquals("aBc", next.displayText)
    }
}
