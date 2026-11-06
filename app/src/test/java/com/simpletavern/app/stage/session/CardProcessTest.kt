package com.simpletavern.app.stage.session

import org.junit.Assert.*
import org.junit.Test

class CardProcessTest {
    private val run = listOf(
        ProcessBlock.Thought("先想想"),
        ProcessBlock.Said("我查一下。"),
        ProcessBlock.ToolUse("read_file", """{"path":"note.txt"}""", """{"ok":true}"""),
        ProcessBlock.ToolUse("shell", "{}", null),
    )

    @Test fun plainTextStaysAsItIs() {
        assertEquals("只有正文", CardProcess.compose(emptyList(), " ", "只有正文", emptySet()))
    }

    @Test fun stepsKeepTheirOrderAndStayShut() {
        val out = CardProcess.compose(run, "再想想", "写好了", emptySet())
        val at = listOf("思考 · 3 字", "我查一下。", "调用 read_file · 已返回", "调用 shell · 等结果", "思考 · 3 字", "写好了")
        var from = 0
        for (s in at) { val i = out.indexOf(s, from); assertTrue(s, i >= from); from = i + s.length }
        assertFalse("a shut box shows only its title", out.contains("先想想"))
        assertFalse(out.contains("note.txt"))
        assertEquals(4, Regex("st-process").findAll(out).count())
    }

    @Test fun anOpenBoxShowsWhatIsInIt() {
        val out = CardProcess.compose(run, "再想想", "写好了", setOf(0, 2, 4))
        assertTrue(out.contains("▾ 思考 · 3 字\n先想想"))
        assertTrue(out.contains("st-process tool 2 open"))
        assertTrue("arguments set out on lines", out.contains("参数\n{\n  \"path\": \"note.txt\"\n}"))
        assertTrue(out.contains("结果\n{\n  \"ok\": true\n}"))
        assertTrue(out.contains("再想想"))
        assertFalse("the other tool stays shut", out.contains("st-process tool 3 open"))
    }

    @Test fun theReasoningBeingWrittenIsOpen() {
        val out = CardProcess.compose(emptyList(), "正在想", "", emptySet(), thinkingNow = true)
        assertTrue(out.contains("▾ 思考中 · 3 字\n正在想"))
    }

    @Test fun backticksInTheTextCannotEndTheBox() {
        val text = "前面\n```\n代码\n```\n后面"
        val out = CardProcess.compose(listOf(ProcessBlock.Thought(text)), "", "", setOf(0))
        assertTrue(out.startsWith("````st-process"))
        assertTrue(out.endsWith("\n````"))
    }

    @Test fun readsToolCalls() {
        val calls = CardProcess.callsOf("""[{"id":"c1","type":"function","function":{"name":"shell","arguments":"{\"command\":\"ls\"}"}}]""")
        assertEquals("c1", calls.single().id)
        assertEquals("shell", calls.single().name)
        assertEquals("""{"command":"ls"}""", calls.single().arguments)
        assertTrue(CardProcess.callsOf(null).isEmpty())
        assertTrue(CardProcess.callsOf("[]").isEmpty())
        assertTrue("not JSON", CardProcess.callsOf("坏了").isEmpty())
    }

    @Test fun aVeryLongResultIsCut() {
        val out = CardProcess.compose(listOf(ProcessBlock.ToolUse("shell", "{}", "字".repeat(20_000))), "", "", setOf(0))
        assertTrue(out.contains("太长"))
        assertTrue(out.length < 9_000)
    }
}
