package com.simpletavern.core.api

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.simpletavern.core.model.CharacterCard
import com.simpletavern.core.model.ModelPreset
import com.simpletavern.core.model.TaskStatus
import com.simpletavern.testing.fakes.FakeLlmServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * One real generation on a device, through a preset with a base URL, against the fake model: the path the JVM
 * tests cannot fully cover (Android's ICU regex rejected an unescaped `}` that the JVM accepted, problem #14;
 * the real keystore; the real foreground service). It runs in this library's own test package with its own
 * data, never in the app's.
 *
 *   gradlew :core:api:connectedDebugAndroidTest
 */
@RunWith(AndroidJUnit4::class)
class FakeModelDeviceTest {
    private val fake = FakeLlmServer(port = 0, charsPerSecond = 4_000.0).start()

    @After fun close() = fake.stop()

    @Test fun aPresetWithABaseUrlStreamsAndSavesAReply() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val core = SimpleTavernCore.get(context)
        core.onProcessStart()
        val at = "2026-11-02T00:00:00Z"
        val preset = "fake-" + UUID.randomUUID().toString().take(8)
        val config = JSONObject().put("protocol", "openai_compatible_chat").put("baseUrl", fake.baseUrl)
            .put("model", "fake-think").put("models", JSONArray(listOf("fake-think")))
        core.savePreset(ModelPreset(preset, "假模型", config.toString(), at, at))
        core.setProviderCredential(preset, FakeLlmServer.KEY)
        val hero = "hero-" + UUID.randomUUID().toString().take(8)
        core.saveCharacter(CharacterCard(hero, "掌柜", firstMessage = "（开场白）", createdAt = at, updatedAt = at))
        val chat = core.createChat(hero)
        core.saveChat(core.getChat(chat.id).let {
            it.copy(overrides = it.overrides.copy(presetId = preset, paramsJson = JSONObject().put("model", "fake-think").toString()))
        })
        val task = core.startGeneration(chat.id, "这么晚还开着？")
        val done = withTimeout(30_000) {
            var t = core.getTask(task.id)
            while (t.status == TaskStatus.QUEUED || t.status == TaskStatus.RUNNING) { delay(50); t = core.getTask(task.id) }
            t
        }
        assertEquals(done.errorMessage, TaskStatus.SUCCEEDED, done.status)
        val reply = core.pageMessages(chat.id, 10, 0).last().selected!!
        assertTrue(reply.content, reply.content.startsWith("（第 1 次回复）"))
        assertEquals(FakeLlmServer.REASONING, reply.reasoningContent)
        core.deleteChat(chat.id)
    }
}
