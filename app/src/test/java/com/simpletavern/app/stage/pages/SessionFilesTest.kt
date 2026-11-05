package com.simpletavern.app.stage.pages

import android.app.Application
import android.os.Looper
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.model.CharacterCard
import com.simpletavern.core.model.ChatRole
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Writing a session out and reading it back as a new one (features I08, I09). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class SessionFilesTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Before fun open() {
        FakeAndroidKeyStore.install()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        listOf(SimpleTavernCore::class.java, AppDatabase::class.java).forEach {
            it.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        }
    }

    private val talk = listOf(
        FileMessage(ChatRole.assistant, "老陈", "（开场白）店里还亮着灯。"),
        FileMessage(ChatRole.user, "阿青", "这么晚还开着？\n\n我路过。"),
        FileMessage(ChatRole.assistant, "老陈", "“趁热吃。”他说：“凉了皮就硬了。”", reasoning = "先写动作，再写一句话。"),
    )

    private fun same(expected: List<FileMessage>, got: List<FileMessage>, reasoning: Boolean = true) {
        assertEquals(expected.map { it.role to it.content }, got.map { it.role to it.content })
        if (reasoning) assertEquals(expected.map { it.reasoning }, got.map { it.reasoning })
    }

    @Test fun everyOwnFormatReadsBackTheSameMessages() {
        same(talk, SessionImport.parse("局.md", SessionExport.markdown("局", talk, withReasoning = true)))
        same(talk, SessionImport.parse("局.md", SessionExport.markdown("局", talk, withReasoning = false)), reasoning = false)
        same(talk, SessionImport.parse("局.txt", SessionExport.txt("局", talk)), reasoning = false)
        same(talk, SessionImport.parse("局.json", SessionExport.json("局", "老陈", talk)))
        same(talk, SessionImport.parse("局.jsonl", SessionExport.jsonl(talk)))
    }

    @Test fun requestsOfEachProtocolAreRead() {
        val openAi = JSONObject().put("model", "m").put("messages", JSONArray()
            .put(JSONObject().put("role", "system").put("content", "设定"))
            .put(JSONObject().put("role", "user").put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "你好"))))
            .put(JSONObject().put("role", "assistant").put("content", "来了").put("reasoning_content", "想想"))
            .put(JSONObject().put("role", "tool").put("tool_call_id", "c").put("content", "结果")))
        assertEquals(listOf(ChatRole.system to "设定", ChatRole.user to "你好", ChatRole.assistant to "来了"),
            SessionImport.parse("请求.json", openAi.toString()).map { it.role to it.content })
        assertEquals("想想", SessionImport.parse("请求.json", openAi.toString()).last().reasoning)

        val anthropic = JSONObject().put("system", JSONArray().put(JSONObject().put("type", "text").put("text", "设定")))
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "你好"))
                .put(JSONObject().put("role", "assistant").put("content", JSONArray()
                    .put(JSONObject().put("type", "thinking").put("thinking", "想想"))
                    .put(JSONObject().put("type", "text").put("text", "来了")))))
        assertEquals(listOf(ChatRole.system to "设定", ChatRole.user to "你好", ChatRole.assistant to "来了"),
            SessionImport.parse("请求.json", anthropic.toString()).map { it.role to it.content })

        val gemini = JSONObject().put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", "设定"))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", "你好"))))
                .put(JSONObject().put("role", "model").put("parts", JSONArray().put(JSONObject().put("text", "来了")))))
        assertEquals(listOf(ChatRole.system to "设定", ChatRole.user to "你好", ChatRole.assistant to "来了"),
            SessionImport.parse("请求.json", gemini.toString()).map { it.role to it.content })
    }

    @Test fun aFileOfNothingSaysSo() {
        assertTrue(runCatching { SessionImport.parse("空.txt", "  ") }.isFailure)
        assertTrue(runCatching { SessionImport.parse("怪.json", "{\"a\":1}") }.isFailure)
    }

    @Test fun anImportedFileBecomesASessionWithoutAnOpeningOfItsOwn() {
        val core = SimpleTavernCore.get(app)
        val job = CoroutineScope(Dispatchers.Default).async {
            withTimeout(20_000) {
                core.onProcessStart()
                core.saveCharacter(CharacterCard("c", "老陈", firstMessage = "（角色卡上的开场）", createdAt = "2026-11-03T00:00:00Z", updatedAt = "2026-11-03T00:00:00Z"))
                val id = SessionImport.create(core, "c", "导入的局", talk)
                val nodes = core.pageMessages(id, 50, 0)
                assertEquals(talk.map { it.content }, nodes.map { it.selected!!.content })
                assertEquals("想想".takeIf { false } ?: talk.last().reasoning, nodes.last().selected!!.reasoningContent)
                assertEquals("导入的局", core.getChat(id).title)
                // And written out again, it reads the same.
                same(talk, SessionImport.parse("x.json", exportText(core, id, SessionFormat.JSON, true)!!))
            }
        }
        while (!job.isCompleted) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(2) }
        runBlocking { job.await() }
    }
}
