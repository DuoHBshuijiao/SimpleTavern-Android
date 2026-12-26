package com.simpletavern.app.stage.session

import android.app.Application
import com.simpletavern.app.CoreDatabaseTest
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.AwsBedrockCredentials
import com.simpletavern.core.model.CharacterCard
import com.simpletavern.core.model.LlmProtocol
import com.simpletavern.core.model.StError
import com.simpletavern.testing.fakes.FakeAndroidKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BedrockPresetTest : CoreDatabaseTest() {
    private lateinit var core: SimpleTavernCore
    private val model = "anthropic.claude-sonnet-4-6"

    @Before fun open() {
        FakeAndroidKeyStore.install()
        val app = RuntimeEnvironment.getApplication()
        app.applicationInfo.nativeLibraryDir = app.filesDir.resolve("native").path
        core = SimpleTavernCore.get(app)
        runBlocking(Dispatchers.IO) { core.onProcessStart() }
    }

    private fun draft(settings: BedrockSettings, id: String? = null, key: String = "") = ModelSettings.Draft(
        id, "AWS", if (settings.sigV4) "bedrock_converse" else "anthropic_messages",
        "https://unused.invalid", listOf(model), key, bedrock = settings,
    )

    @Test fun sigV4UsesReferenceRetainsCredentialsOnEditAndResolvesWithoutNetwork() = runBlocking(Dispatchers.IO) {
        val aws = AwsBedrockCredentials("FAKE123456", "dummy-private-material", "dummy-session")
        val id = ModelSettings.save(core, ModelSettings.Draft(null, "", "bedrock_converse", "", emptyList(), "",
            bedrock = BedrockSettings("us-east-1", true, aws)))
        val initial = ModelSettings.presets(core).single { it.id == id }
        assertTrue(initial.models.isEmpty())
        assertEquals("AWS Bedrock", initial.name)
        assertTrue(initial.bedrock && initial.sigV4)
        assertTrue(core.hasProviderCredential(initial.credentialId))
        assertNull(core.getProviderCredential(initial.credentialId))
        assertTrue(aws.credentialMaterials.none { initial.config.toString().contains(it) })
        ModelSettings.save(core, draft(BedrockSettings("cn-north-1", true), id))
        val at = "2026-01-01T00:00:00Z"
        core.saveCharacter(CharacterCard("test", createdAt = at, updatedAt = at))
        val chat = core.createChat("test").id
        ModelSettings.apply(core, chat, ModelChoice(id, model, null))
        val preview = core.previewProvider(chat)
        assertEquals(initial.credentialId, preview.credentialId)
        assertEquals("aws_sigv4", preview.authStyle)
        assertEquals(LlmProtocol.BEDROCK_CONVERSE, preview.protocol)
        assertEquals("https://bedrock-runtime.cn-north-1.amazonaws.com.cn", preview.baseUrl)
        assertTrue(preview.hasCredential)
    }

    @Test fun bearerAndCopyKeepSecretsOutOfConfig() = runBlocking(Dispatchers.IO) {
        val id = ModelSettings.save(core, draft(BedrockSettings("us-west-2", false), key = "fake-bedrock-key"))
        val saved = ModelSettings.presets(core).single { it.id == id }
        assertEquals("bearer", saved.config.getString("authStyle"))
        assertTrue(core.hasProviderCredential(saved.credentialId))
        assertFalse(saved.config.toString().contains("fake-bedrock-key"))
        val copy = ModelSettings.copy(core, saved)
        val second = ModelSettings.presets(core).single { it.id == copy }
        assertNotEquals(second.credentialId, saved.credentialId)
        assertFalse(core.hasProviderCredential(second.credentialId))
    }

    @Test fun invalidRegionAndMissingKeysCannotCreatePreset() = runBlocking(Dispatchers.IO) {
        listOf(BedrockSettings("us-east-1.invalid", false), BedrockSettings("us-east-1", true)).forEach { settings ->
            val error = runCatching { ModelSettings.save(core, draft(settings, key = "fake-key")) }.exceptionOrNull()
            assertTrue(error is StError.Validation)
        }
        assertTrue(ModelSettings.presets(core).isEmpty())
    }
}
