package com.simpletavern.core.api

import kotlinx.serialization.json.*

import android.content.Context
import android.net.Uri
import com.simpletavern.core.conversation.ConversationService
import com.simpletavern.core.conversation.GroupSetup
import com.simpletavern.core.data.*
import com.simpletavern.core.data.Jsonx
import com.simpletavern.core.data.db.AppDatabase
import com.simpletavern.core.importer.ImportService
import com.simpletavern.core.importer.PreflightResult
import com.simpletavern.core.llm.LlmClient
import com.simpletavern.core.llm.ProviderModelClient
import com.simpletavern.core.llm.ProviderConfig
import com.simpletavern.core.memory.ContextBuilder
import com.simpletavern.core.memory.MemoryService
import com.simpletavern.core.model.*
import com.simpletavern.core.tools.ToolRuntime
import com.simpletavern.core.tools.SandboxTaskService
import com.simpletavern.core.tools.WebSearchService
import com.simpletavern.core.tools.SpeechService
import com.simpletavern.runtime.sandbox.SandboxManager
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable

data class ScenarioState(
    val chat: ChatSession, val scenario: Scenario?, val scenarios: List<Scenario>,
    val sharing: Int, val memory: LongTermMemory?, val job: MemorySummaryJob?,
)

/**
 * Public business facade for future Compose UI (Codex).
 * UI must call this API only — never Room tables or sandbox paths directly.
 *
 * Threading: suspend functions are main-safe; heavy IO uses Dispatchers.IO internally.
 * Streaming does not depend on UI subscribers. Each chat replays its latest 256 events;
 * older text is read from persisted messages. Start of a new generation clears the replay.
 */
class SimpleTavernCore private constructor(
    private val db: AppDatabase,
    val paths: StoragePaths,
    val chats: ChatRepository,
    val content: ContentRepository,
    val memoryStore: MemoryStore,
    val memory: MemoryService,
    val contextBuilder: ContextBuilder,
    val conversation: ConversationService,
    val importer: ImportService,
    val sandbox: SandboxManager,
    val tools: ToolRuntime,
    val tasks: TaskStore,
    val approvals: ApprovalStore,
    val fileChanges: FileChangeStore,
    val scope: CoroutineScope,
    val taskHost: ForegroundTaskHost,
    private val sandboxTasks: SandboxTaskService,
    private val credentials: CredentialStore,
    private val providers: ProviderResolver,
    private val dataGate: DataOperationGate,
    private val nativeBackup: NativeBackupService,
    private val backupTasks: BackupTaskService,
    private val restoreTasks: RestoreTaskService,
    private val importTasks: ImportTaskService,
    private val copyTasks: FileCopyTaskService,
    private val exportTasks: SandboxExportTaskService,
    private val usageLedger: UsageStore,
    private val searchResolver: WebSearchResolver,
    private val searchUsage: SearchUsageStore,
    private val speechUsage: SpeechUsageStore,
    private val speech: SpeechResolver,
    private val speechTasks: SpeechTaskService,
    private val speechCache: SpeechCacheService,
    private val geminiCacheTasks: GeminiCacheTaskService,
    private val geminiCachePrices: GeminiCachePriceStore,
    private val chatAttachments: ChatAttachmentService,
    private val assistants: AssistantService,
    private val providerOAuth: ProviderOAuthService,
    private val workspace: AssistantWorkspaceService,
    private val mcp: AssistantMcpService,
    private val skills: AssistantSkillService,
    private val deviceTools: AssistantDeviceTools,
    private val speechPlayback: SpeechPlaybackService,
    private val mcpPromptApplications: McpPromptApplicationService,
    private val skillExporter: AssistantSkillExporter,
    private val voiceDesignTasks: SpeechVoiceDesignTaskService,
    internal val sourceTools: suspend (ChatSession, String?, Boolean) -> com.simpletavern.core.tools.AssistantToolSession?,
) {
    private lateinit var initialization: Deferred<Unit>
    private val contentLibrary = ContentLibraryService(content, chats)
    private val appSettings = AppSettingsService(content)
    private val worldBookLibrary = WorldBookLibraryService(content, chats)
    private val connectionTester = ConnectionTestService(providers::resolveTestConnection, ledger = usageLedger)
    private val assistantConversations = AssistantConversationService(content, chats)
    private val providerModels = ProviderModelClient()
    private val modelCatalogRefresh = ModelCatalogRefreshClient()

    suspend fun getDeviceToolPermissions(): DeviceToolPermissions {
        onProcessStart()
        return deviceTools.permissions()
    }

    suspend fun listAssistantSkills(assistantId: String): List<AssistantSkillInfo> = skills.list(assistantId)
    suspend fun exportAssistantSkill(assistantId: String, directory: String, destination: Uri): Uri {
        onProcessStart()
        return skillExporter.export(assistantId, directory, destination)
    }
    /** Installs documents/assets without executing scripts or changing the enabled-name selection. */
    suspend fun installAssistantSkill(assistantId: String, archive: File, options: SkillInstallOptions = SkillInstallOptions()): SkillInstallResult {
        onProcessStart(); return skills.install(assistantId, archive, options)
    }
    suspend fun installAssistantSkill(assistantId: String, archive: Uri, options: SkillInstallOptions = SkillInstallOptions()): SkillInstallResult {
        onProcessStart(); return skills.install(assistantId, archive, options)
    }
    /** Explicit public GitHub archive download; no account credentials or repository code execution. */
    suspend fun installAssistantSkillFromGitHub(assistantId: String, source: GitHubSkillSource, options: SkillInstallOptions = SkillInstallOptions()): SkillInstallResult {
        onProcessStart(); return skills.install(assistantId, source, options)
    }
    suspend fun listAssistantSkillFiles(assistantId: String, directory: String): List<WorkspaceFileInfo> = skills.files(assistantId, directory)
    suspend fun readAssistantSkillFile(assistantId: String, directory: String, path: String = "SKILL.md"): SkillFile = skills.read(assistantId, directory, path)
    suspend fun writeAssistantSkillFile(assistantId: String, directory: String, path: String, text: String, expectedFile: SkillFile? = null): SkillFile =
        writeData { skills.write(assistantId, directory, path, text, expectedFile) }
    suspend fun linkAssistantSkillAsset(assistantId: String, directory: String, path: String, attachmentId: String, expectedFile: SkillFile? = null): SkillFile =
        writeData { skills.link(assistantId, directory, path, attachmentId, expectedFile) }
    suspend fun deleteAssistantSkillFile(assistantId: String, directory: String, expectedFile: SkillFile) = writeData { skills.deleteFile(assistantId, directory, expectedFile) }
    suspend fun deleteAssistantSkill(assistantId: String, directory: String, expectedSkill: SkillDefinition) = writeData { skills.delete(assistantId, directory, expectedSkill) }
    suspend fun setAssistantEnabledSkills(assistantId: String, names: Set<String>, expectedUpdatedAt: String): AssistantConfig =
        writeData { skills.enable(assistantId, names, expectedUpdatedAt) }

    suspend fun getAssistantMcpServers(assistantId: String): List<McpServerConfiguration> = mcp.servers(assistantId)
    suspend fun getAssistantMcpConfiguration(assistantId: String): McpConfiguration = mcp.view(assistantId)
    suspend fun configureAssistantMcpServers(assistantId: String, servers: List<McpServerConfiguration>, selectedIds: Set<String>, expectedUpdatedAt: String): AssistantConfig =
        writeData { mcp.configure(assistantId, servers, selectedIds, expectedUpdatedAt) }
    /** Explicit network discovery; does not call an MCP tool or run a model. */
    suspend fun listAssistantMcpTools(assistantId: String): List<McpToolDescriptor> = mcp.listTools(assistantId)
    suspend fun getAssistantMcpCapabilities(assistantId: String, serverId: String): McpServerCapabilities {
        onProcessStart(); return mcp.capabilities(assistantId, serverId)
    }
    fun observeAssistantMcpNotifications(assistantId: String, serverId: String,
        resourceUris: List<String> = emptyList()): Flow<McpNotificationEvent> = flow {
        onProcessStart()
        emitAll(mcp.observeNotifications(assistantId, serverId, resourceUris))
    }
    suspend fun listAssistantMcpResources(assistantId: String, serverId: String): List<McpResourceDescriptor> {
        onProcessStart(); return mcp.listResources(assistantId, serverId)
    }
    suspend fun listAssistantMcpResourceTemplates(assistantId: String, serverId: String): List<McpResourceTemplateDescriptor> {
        onProcessStart(); return mcp.listResourceTemplates(assistantId, serverId)
    }
    suspend fun readAssistantMcpResource(assistantId: String, serverId: String, uri: String): McpResourceResult {
        onProcessStart(); return mcp.readResource(assistantId, serverId, uri)
    }
    /** Pure expansion; URI schemes do not imply Android filesystem or network access. */
    suspend fun expandMcpResourceTemplate(uriTemplate: String, variables: kotlinx.serialization.json.JsonObject): String =
        withContext(Dispatchers.Default) { com.simpletavern.core.tools.McpUriTemplate.expand(uriTemplate, variables) }
    suspend fun readAssistantMcpResourceTemplate(assistantId: String, serverId: String, uriTemplate: String,
        variables: kotlinx.serialization.json.JsonObject): McpResourceResult =
        readAssistantMcpResource(assistantId, serverId, expandMcpResourceTemplate(uriTemplate, variables))
    suspend fun listAssistantMcpPrompts(assistantId: String, serverId: String): List<McpPromptDescriptor> {
        onProcessStart(); return mcp.listPrompts(assistantId, serverId)
    }
    /** Retrieve a selected template as a draft; does not start generation or modify chat history. */
    suspend fun getAssistantMcpPrompt(assistantId: String, serverId: String, name: String,
        arguments: Map<String, String> = emptyMap()): McpPromptResult {
        onProcessStart(); return mcp.getPrompt(assistantId, serverId, name, arguments)
    }
    /** Append the explicitly selected draft as ordinary history; never starts generation. */
    suspend fun applyAssistantMcpPrompt(chatId: String, draft: McpPromptResult, expectedUpdatedAt: String,
                                       characterId: String? = null): McpPromptApplication {
        onProcessStart()
        return mcpPromptApplications.apply(chatId, draft, expectedUpdatedAt, characterId)
    }
    suspend fun completeAssistantMcpArgument(assistantId: String, serverId: String, reference: McpCompletionReference,
        argument: String, value: String, context: Map<String, String> = emptyMap()): McpCompletion {
        onProcessStart(); return mcp.complete(assistantId, serverId, reference, argument, value, context)
    }
    suspend fun setAssistantMcpHeaderCredential(assistantId: String, serverId: String, name: String, value: String?) =
        writeData { mcp.setHeader(assistantId, serverId, name, value) }
    suspend fun setAssistantMcpEnvironmentCredential(assistantId: String, serverId: String, name: String, value: String?) =
        writeData { mcp.setEnvironment(assistantId, serverId, name, value) }

    /** Explicit metadata discovery, with no token disclosure or MCP tool invocation. */
    suspend fun discoverAssistantMcpOAuth(assistantId: String, serverId: String): McpOAuthDiscovery {
        onProcessStart(); return mcp.discoverOAuth(assistantId, serverId)
    }
    /** Returns the URL for the host to open. Complete with the full browser callback URL. */
    suspend fun startAssistantMcpOAuth(assistantId: String, serverId: String, scopes: List<String>? = null): McpBrowserLogin {
        onProcessStart(); return mcp.startOAuth(assistantId, serverId, scopes)
    }
    suspend fun completeAssistantMcpOAuth(loginId: String, callbackUrl: String): McpOAuthStatus {
        onProcessStart(); return mcp.completeOAuth(loginId, callbackUrl)
    }
    suspend fun cancelAssistantMcpOAuth(loginId: String) { onProcessStart(); mcp.cancelOAuth(loginId) }
    suspend fun getAssistantMcpOAuthStatus(assistantId: String, serverId: String): McpOAuthStatus {
        onProcessStart(); return mcp.oauthStatus(assistantId, serverId)
    }
    suspend fun refreshAssistantMcpOAuth(assistantId: String, serverId: String): McpOAuthStatus {
        onProcessStart(); return mcp.refreshOAuth(assistantId, serverId)
    }
    suspend fun logoutAssistantMcpOAuth(assistantId: String, serverId: String) {
        onProcessStart(); mcp.logoutOAuth(assistantId, serverId)
    }

    // ---- config & content ----
    fun observeCharacters(): Flow<List<CharacterCard>> = flow { onProcessStart(); emitAll(content.observeCharacters()) }
    fun observePersonas(): Flow<List<UserPersona>> = flow { onProcessStart(); emitAll(content.observePersonas()) }
    fun observePresets(): Flow<List<ModelPreset>> = flow { onProcessStart(); emitAll(content.observePresets()) }
    fun observeWorldBooks(): Flow<List<WorldBook>> = flow { onProcessStart(); emitAll(content.observeWorldBooks()) }
    fun observeChats(): Flow<List<ChatSession>> = flow { onProcessStart(); emitAll(chats.observeSessions()) }
    /**
     * Newest first, including all candidates and current selection. Note: [pageMessages] pages the other way,
     * oldest first.
     */
    fun observeMessages(chatId: String, limit: Int = 100, offset: Int = 0): Flow<List<MessageNode>> = flow {
        onProcessStart(); emitAll(chats.observeMessages(chatId, limit, offset))
    }

    suspend fun listCharacters() = content.listCharacters()
    suspend fun getCharacter(id: String) = content.getCharacter(id) ?: throw StError.NotFound(id)
    suspend fun saveCharacter(c: CharacterCard) = writeData {
        content.transaction {
            MvuValidation.character(content.getCharacter(c.id), c)
            content.saveCharacter(c)
        }
    }
    suspend fun deleteCharacter(id: String, expectedUpdatedAt: String, deleteRelatedChats: Boolean = true): List<String> =
        writeData { content.deleteCharacter(id, expectedUpdatedAt, deleteRelatedChats) }
    suspend fun listPersonas() = content.listPersonas()
    suspend fun getPersona(id: String) = content.getPersona(id) ?: throw StError.NotFound(id)
    suspend fun savePersona(p: UserPersona) = writeData { content.savePersona(p) }
    suspend fun deletePersona(id: String, expectedUpdatedAt: String) = writeData { content.deletePersona(id, expectedUpdatedAt) }

    /** Read once; preview writes no card, book or attachment. The caller owns the draft. */
    suspend fun previewCharacterCardImport(source: Uri): CharacterCardImportDraft {
        onProcessStart()
        val bytes = chatAttachments.readCharacterCardUri(source)
        return withContext(Dispatchers.Default) {
            val decoded = com.simpletavern.core.importer.SillyTavernCardDecoder.decode(bytes)
            val preview = com.simpletavern.core.importer.SillyTavernCardMapper.map(decoded)
            CharacterCardImportDraft(preview, bytes.takeIf { decoded.sourceFormat == "png" })
        }
    }
    /** Image-only preview never reopens the picker URI or publishes an attachment. */
    suspend fun previewCharacterAvatar(draft: CharacterCardImportDraft): CharacterAvatarPreview =
        CharacterAvatarPreview.prepare(draft)

    /** Only change the selected character's local avatar. Keep any shared or historical old image. */
    suspend fun commitCharacterAvatar(image: CharacterAvatarPreview, expected: CharacterCard): AttachmentRef = writeData {
        val bytes = image.encode()
        chatAttachments.importCharacterCardAvatar(bytes, "avatar.png") { ref ->
            // This callback runs in the same Room transaction as attachment publication.
            val current = db.characters().get(expected.id) ?: throw StError.NotFound("角色已不存在。")
            if (Mappers.toDomain(current) != expected) throw StError.Conflict("角色已更改，请重新选择。")
            db.characters().upsert(current.copy(avatarRelativePath = ref.relativePath, updatedAt = Instant.now().toString()))
        }
    }

    /** Each explicit commit adds an independent local card, never overwriting Desktop/Rikka records. */
    suspend fun commitCharacterCardImport(draft: CharacterCardImportDraft,
        character: CharacterCard = draft.preview.character, worldBook: WorldBook? = draft.preview.worldBook,
        avatarFilename: String = "character.png"): CharacterCardImportResult = writeData {
        val at = Instant.now().toString()
        val book = worldBook?.copy(id = UUID.randomUUID().toString(),
            entries = worldBook.entries.map { it.copy(id = UUID.randomUUID().toString()) },
            globalActive = false, sessionChatIds = emptyList(), createdAt = at, updatedAt = at, sourceNamespace = null, sourceId = null)
        val card = character.copy(id = UUID.randomUUID().toString(), avatarRelativePath = null,
            attachedWorldBookIds = listOfNotNull(book?.id), createdAt = at, updatedAt = at, sourceNamespace = null, sourceId = null)
        val png = draft.pngBytes
        if (png != null) {
            val avatar = chatAttachments.importCharacterCardAvatar(png, avatarFilename) { ref ->
                book?.let { content.saveWorldBook(it) }
                content.saveCharacter(card.copy(avatarRelativePath = ref.relativePath))
            }
            CharacterCardImportResult(card.copy(avatarRelativePath = avatar.relativePath), book, avatar, draft.preview.warnings)
        } else content.transaction {
            book?.let { content.saveWorldBook(it) }
            content.saveCharacter(card)
            CharacterCardImportResult(card, book, warnings = draft.preview.warnings)
        }
    }
    suspend fun importCharacterCard(source: Uri, avatarFilename: String = "character.png"): CharacterCardImportResult =
        commitCharacterCardImport(previewCharacterCardImport(source), avatarFilename = avatarFilename)
    suspend fun characterOpeningMessages(characterId: String): List<String> = withContext(Dispatchers.Default) {
        content.characterOpeningMessages(getCharacter(characterId))
    }

    /** Copy a user-selected image and publish its binding in the attachment transaction. */
    suspend fun setCharacterAvatar(characterId: String, source: Uri, filename: String, mimeType: String): AttachmentRef = writeData {
        val previous = getCharacter(characterId).avatarRelativePath
        chatAttachments.importAvatarUri(source, filename, mimeType) { ref ->
            val current = getCharacter(characterId)
            if (current.avatarRelativePath != previous) throw StError.Conflict("character avatar changed while copying")
            content.saveCharacter(current.copy(avatarRelativePath = ref.relativePath, updatedAt = Instant.now().toString()))
        }
    }
    suspend fun setPersonaAvatar(personaId: String, source: Uri, filename: String, mimeType: String): AttachmentRef = writeData {
        val previous = getPersona(personaId).avatarRelativePath
        chatAttachments.importAvatarUri(source, filename, mimeType) { ref ->
            val current = getPersona(personaId)
            if (current.avatarRelativePath != previous) throw StError.Conflict("persona avatar changed while copying")
            content.savePersona(current.copy(avatarRelativePath = ref.relativePath, updatedAt = Instant.now().toString()))
        }
    }
    /** Unbind only: other cards and historical messages can still reference the same image. */
    suspend fun clearCharacterAvatar(characterId: String): CharacterCard = writeData {
        content.transaction {
            val current = getCharacter(characterId)
            val next = current.copy(avatarRelativePath = null, updatedAt = Instant.now().toString())
            content.saveCharacter(next)
            next
        }
    }
    suspend fun clearPersonaAvatar(personaId: String): UserPersona = writeData {
        content.transaction {
            val current = getPersona(personaId)
            val next = current.copy(avatarRelativePath = null, updatedAt = Instant.now().toString())
            content.savePersona(next)
            next
        }
    }
    suspend fun getAvatarAttachment(relativePath: String): AttachmentRef = writeData { chatAttachments.avatarReference(relativePath) }
    /** App-local image-loader input, not an external mount or a lifetime-pinned file handle. */
    suspend fun getAvatarFile(relativePath: String): File = writeData { chatAttachments.avatarFile(relativePath) }
    suspend fun listWorldBooks() = content.listWorldBooks()
    suspend fun getWorldBook(id: String) = content.getWorldBook(id) ?: throw StError.NotFound(id)
    suspend fun saveWorldBook(b: WorldBook) = writeData { content.saveWorldBook(b) }

    suspend fun commitWorldBook(original: WorldBook?, draft: WorldBook) =
        writeData { worldBookLibrary.commit(original, draft) }
    suspend fun previewWorldBookDeletion(original: WorldBook) = worldBookLibrary.deletionPreview(original)
    suspend fun deleteWorldBook(preview: WorldBookDeletion) = writeData { worldBookLibrary.delete(preview) }
    suspend fun worldBookScanDepth(namespace: String? = null): Int = worldBookLibrary.scanDepth(namespace)
    suspend fun saveWorldBookScanDepth(expected: Int, value: Int) =
        writeData { worldBookLibrary.saveDepth(expected, value) }
    /** Creates a new local book; does not automatically activate or attach it. */
    suspend fun importWorldBook(source: Uri, filename: String = "世界书.json"): WorldBookImportResult {
        onProcessStart()
        val text = chatAttachments.readWorldBookUri(source)
        return writeData { worldBookLibrary.importJson(text, filename) }
    }
    suspend fun importWorldBook(source: File): WorldBookImportResult {
        onProcessStart()
        return writeData { worldBookLibrary.importFile(source) }
    }
    suspend fun attachWorldBookToCharacter(characterId: String, worldBookId: String, expectedUpdatedAt: String): CharacterCard =
        writeData { worldBookLibrary.attach(characterId, worldBookId, expectedUpdatedAt) }
    suspend fun detachWorldBookFromCharacter(characterId: String, worldBookId: String, expectedUpdatedAt: String): CharacterCard =
        writeData { worldBookLibrary.detach(characterId, worldBookId, expectedUpdatedAt) }
    suspend fun listAssistantWorkspaceFiles(assistantId: String, afterPath: String = "", limit: Int = 100) = workspace.list(assistantId, afterPath, limit)
    suspend fun listAssistantWorkspaceAssets(assistantId: String, afterPath: String = "", limit: Int = 100) = workspace.listAssets(assistantId, afterPath, limit)
    suspend fun getAssistantWorkspaceAsset(assistantId: String, path: String) = workspace.asset(assistantId, path)
    suspend fun linkAssistantWorkspaceAsset(assistantId: String, path: String, attachmentId: String, expectedAttachmentId: String? = null) =
        writeData { workspace.linkAsset(assistantId, path, attachmentId, expectedAttachmentId) }
    suspend fun deleteAssistantWorkspaceAsset(assistantId: String, path: String, expectedAttachmentId: String) =
        writeData { workspace.deleteAsset(assistantId, path, expectedAttachmentId) }
    suspend fun readAssistantWorkspaceFile(assistantId: String, path: String) = workspace.read(assistantId, path)
    suspend fun writeAssistantWorkspaceFile(assistantId: String, path: String, text: String, expectedContent: String?) =
        writeData { workspace.write(assistantId, path, text, expectedContent) }
    suspend fun deleteAssistantWorkspaceFile(assistantId: String, path: String, expectedContent: String) =
        writeData { workspace.delete(assistantId, path, expectedContent) }
    suspend fun beginWorkspaceCharacterCard(assistantId: String, characterId: String? = null, expectedContent: String? = null) =
        writeData { workspace.beginCard(assistantId, characterId, expectedContent) }
    suspend fun patchWorkspaceCharacterCard(assistantId: String, patch: kotlinx.serialization.json.JsonObject, expectedContent: String) =
        writeData { workspace.patchCard(assistantId, patch, expectedContent) }
    suspend fun replaceWorkspaceCharacterCard(assistantId: String, card: kotlinx.serialization.json.JsonObject, expectedContent: String?) =
        writeData { workspace.replaceCard(assistantId, card, expectedContent) }
    suspend fun publishWorkspaceCharacterCard(assistantId: String, expectedContent: String, targetCharacterId: String? = null, expectedUpdatedAt: String? = null) =
        writeData { workspace.publishCard(assistantId, expectedContent, targetCharacterId, expectedUpdatedAt) }
    suspend fun deleteWorldBook(id: String, expectedUpdatedAt: String) = writeData { content.deleteWorldBook(id, expectedUpdatedAt) }
    suspend fun activeWorldBooks(chatId: String): List<WorldBook> {
        val chat = chats.getSession(chatId) ?: throw StError.NotFound(chatId)
        return content.activeWorldBooks(chat, content.getCharacter(chat.characterId))
    }
    suspend fun setWorldBookGlobalExclusion(chatId: String, worldBookId: String, excluded: Boolean, expectedUpdatedAt: String) =
        writeData { contentLibrary.setGlobalExclusion(chatId, worldBookId, excluded, expectedUpdatedAt) }
    suspend fun setWorldBookSelectionMode(chatId: String, mode: String, expectedUpdatedAt: String) =
        writeData { contentLibrary.setSelectionMode(chatId, mode, expectedUpdatedAt) }
    suspend fun attachWorldBook(chatId: String, attachment: WorldBookAttachment, expectedUpdatedAt: String) =
        writeData { contentLibrary.attach(chatId, attachment, expectedUpdatedAt) }
    suspend fun updateWorldBookAttachment(chatId: String, attachment: WorldBookAttachment, expectedUpdatedAt: String) =
        writeData { contentLibrary.updateAttachment(chatId, attachment, expectedUpdatedAt) }
    suspend fun detachWorldBook(chatId: String, worldBookId: String, expectedUpdatedAt: String) =
        writeData { contentLibrary.detach(chatId, worldBookId, expectedUpdatedAt) }
    suspend fun reorderWorldBookAttachments(chatId: String, orderedIds: List<String>, expectedUpdatedAt: String) =
        writeData { contentLibrary.reorder(chatId, orderedIds, expectedUpdatedAt) }
    suspend fun listBookBindings(): List<BookListing> = content.bookIndex()
    suspend fun readSessionBooks(chatId: String): SessionBookSnapshot =
        SessionBookService(content, chats).read(chatId)
    suspend fun saveSessionBooks(snapshot: SessionBookSnapshot, draft: SessionBookDraft): SessionBookSnapshot =
        writeData { SessionBookService(content, chats).save(snapshot, draft) }
    suspend fun saveCharacterForm(card: CharacterCard, expected: CharacterCard?,
                                  settings: CharacterSettings, previous: CharacterSettings): Pair<CharacterCard, CharacterSettings> =
        writeData { SessionBookService(content, chats).saveCard(card, expected, settings, previous) }
    suspend fun getSettingsJson() = content.getSettingsJson()
    suspend fun getSettings(): AppSettings { onProcessStart(); return appSettings.get() }
    suspend fun saveSettings(settings: AppSettings): AppSettings = writeData { appSettings.save(settings) }
    fun observeSettings(): Flow<AppSettings> = flow { onProcessStart(); emitAll(appSettings.observe()) }
    suspend fun saveSettingsJson(json: String) = writeData { content.saveSettingsJson(json, Instant.now().toString()) }

    private suspend fun nativeStreamSettings(): JsonObject = when (val settings = content.getSettingsJson()?.let(NativeJsonInput::parse)) {
        null, JsonNull -> JsonObject(emptyMap())
        is JsonObject -> settings
        else -> throw StError.Validation("全局设置格式无效")
    }

    suspend fun globalStreaming(): Boolean = withContext(Dispatchers.IO) {
        onProcessStart()
        GenerationParameters.streaming(globalStreamLayer(nativeStreamSettings()))
    }

    /** Canonicalize the native global switch only. Connection, preset, imported source and chat
     * overrides have their own scopes. Do not replace unrelated settings from a stale UI snapshot. */
    suspend fun saveGlobalStreaming(enabled: Boolean, expected: Boolean): Boolean = writeData {
        content.transaction {
            val latest = nativeStreamSettings()
            if (GenerationParameters.streaming(globalStreamLayer(latest)) != expected)
                throw StError.Conflict("流式设置已变化，请核对后重试")
            fun withoutAliases(layer: JsonObject): JsonObject {
                val kept = layer.filterKeys { it !in streamAliases }.toMutableMap()
                val nested = layer["generationConfig"] as? JsonObject
                if (nested != null && nested.keys.any { it in streamAliases }) {
                    val remaining = nested.filterKeys { it !in streamAliases }
                    if (remaining.isEmpty()) kept.remove("generationConfig")
                    else kept["generationConfig"] = JsonObject(remaining)
                }
                return JsonObject(kept)
            }
            val updated = withoutAliases(latest).toMutableMap()
            (latest["generationDefaults"] as? JsonObject)?.let { updated["generationDefaults"] = withoutAliases(it) }
            updated["streamEnabled"] = JsonPrimitive(enabled)
            content.saveSettingsJson(JsonObject(updated).toString(), Instant.now().toString())
            enabled
        }
    }
    suspend fun getPricingRules(): PricingSnapshot { onProcessStart(); return usageLedger.pricingRules() }
    suspend fun replacePricingRules(rules: List<PricingRule>, expected: PricingVersion) = writeData {
        usageLedger.replacePricingRules(rules, expected)
    }
    suspend fun installPricingCatalog(rules: List<PricingRule>, expected: PricingVersion) = writeData {
        usageLedger.replacePricingRules(rules, expected, catalog = true)
    }
    suspend fun estimateUsageCost(tokens: UsageTokens, provider: String?, model: String?, at: String = Instant.now().toString()): CostSnapshot {
        onProcessStart(); return usageLedger.estimate(tokens, provider, model, at)
    }
    suspend fun usageEventsPage(filter: UsageFilter = UsageFilter(), cursor: UsageCursor? = null, limit: Int = 100,
                               throughSequence: Long? = null): UsagePage {
        onProcessStart(); return usageLedger.page(filter, cursor, limit, throughSequence)
    }
    suspend fun usageSummary(filter: UsageFilter = UsageFilter()): UsageSummary {
        onProcessStart(); return usageLedger.summary(filter)
    }
    suspend fun getSearchPricingRules(): SearchPricingSnapshot { onProcessStart(); return dataGate.write { searchUsage.pricing() } }
    suspend fun replaceSearchPricingRules(rules: List<SearchPricingRule>, expected: PricingVersion) = writeData { searchUsage.replacePricing(rules, expected) }
    suspend fun installSearchPricingCatalog(rules: List<SearchPricingRule>, expected: PricingVersion) = writeData { searchUsage.replacePricing(rules, expected, catalog = true) }
    private val searchSettings by lazy { WebSearchSettings(db, searchResolver, credentials, WebSearchService(searchUsage)) }
    suspend fun loadSearchSettings(assistantId: String? = null) = writeData { searchSettings.load(assistantId) }
    suspend fun saveSearchSettings(expected: SearchSettingsSnapshot, edit: SearchSettingsEdit, assistantId: String? = null) =
        writeData { searchSettings.save(assistantId, expected, edit) }
    suspend fun querySearchAccount(expected: SearchSettingsSnapshot, assistantId: String? = null): WebSearchAccountStatus {
        val session = writeData { searchSettings.account(assistantId, expected) }
        val status = session.fetch()
        writeData { searchSettings.verifyAccount(assistantId, expected) }
        return status
    }

    suspend fun getWebSearchConfiguration(assistantId: String? = null): WebSearchConfigurationSnapshot {
        onProcessStart(); return dataGate.write { searchResolver.get(assistantId) }
    }
    suspend fun saveWebSearchConfiguration(configuration: WebSearchConfiguration, expected: WebSearchVersion, assistantId: String? = null) = writeData {
        searchResolver.save(configuration, expected, assistantId)
    }
    /** Offline by default. Explicit refresh queries configured accounts outside Room/data locks. */
    suspend fun getWebSearchStatus(assistantId: String? = null, fetchAccounts: Boolean = false): WebSearchStatus {
        onProcessStart()
        val prepared = dataGate.write { searchResolver.prepareStatus(assistantId, fetchAccounts) }
        return prepared.resolve()
    }
    /** Local configuration only. This never starts generation, OAuth refresh, a search or an account lookup. */
    suspend fun previewWebSearch(chatId: String, characterId: String? = null,
                                 options: WebSearchOptions = WebSearchOptions(enabled = true)): WebSearchPreview = writeData {
        searchResolver.preview(getChat(chatId), characterId, options, providers)
    }

    /** Call before non-reversible edits such as trimming a branch. Generation also checks each actual speaker. */
    suspend fun validateWebSearch(chatId: String, options: WebSearchOptions) {
        writeData {
            val chat = getChat(chatId)
            val speakers = options.confirmedRoutes?.takeIf { options.enabled }?.keys?.map { it.ifEmpty { null } }
                ?: if (chat.isGroup) chat.memberIds else listOf(null)
            searchResolver.validateRoutes(chat, null, speakers, options, providers)
        }
    }

    /** Caller-owned explicit search; generation searches instead run under their existing task host. */
    suspend fun webSearch(query: String, assistantId: String? = null): WebSearchResult {
        onProcessStart()
        val prepared = dataGate.write { searchResolver.prepare(assistantId) }
        return prepared.search(query)
    }
    suspend fun getAssistant() = content.getAssistant()
    suspend fun previewSpeech(request: SpeechRequest): SpeechSelection {
        onProcessStart(); return dataGate.write { speech.preview(request) }
    }
    /** Offline by default; explicit catalog reads do not synthesize, select or persist anything. */
    suspend fun getSpeechDirectory(request: SpeechDirectoryRequest): SpeechDirectory {
        onProcessStart()
        val prepared = dataGate.write { speech.prepareDirectory(request) }
        return prepared.resolve()
    }
    /** Explicit reachability check; never starts a local model or synthesizes audio. */
    suspend fun getSpeechGatewayHealth(request: SpeechGatewayHealthRequest): SpeechGatewayHealth {
        onProcessStart()
        val prepared = dataGate.write { speech.prepareGatewayHealth(request) }
        return prepared.resolve()
    }
    /** Explicit remote voice creation with a retained MP3 preview; no automatic preset changes or playback. */
    suspend fun startSpeechVoiceDesign(request: SpeechVoiceDesignRequest): TaskSnapshot {
        onProcessStart(); return voiceDesignTasks.start(request)
    }
    suspend fun getSpeechVoiceDesignProgress(taskId: String): SpeechVoiceDesignProgress {
        onProcessStart(); return voiceDesignTasks.progress(taskId)
    }
    suspend fun awaitSpeechVoiceDesign(taskId: String): SpeechVoiceDesignResult {
        onProcessStart(); return voiceDesignTasks.await(taskId)
    }
    fun observeSpeechVoiceDesign(): StateFlow<SpeechVoiceDesignProgress?> = voiceDesignTasks.observe()
    suspend fun startSpeechVoiceClone(request: SpeechVoiceCloneRequest): TaskSnapshot {
        onProcessStart(); return voiceDesignTasks.startClone(request)
    }
    suspend fun getSpeechVoiceCloneProgress(taskId: String): SpeechVoiceCloneProgress {
        onProcessStart(); return voiceDesignTasks.progress(taskId, TaskKind.SPEECH_VOICE_CLONE)
    }
    suspend fun awaitSpeechVoiceClone(taskId: String): SpeechVoiceCloneResult {
        onProcessStart(); return voiceDesignTasks.await(taskId, TaskKind.SPEECH_VOICE_CLONE)
    }
    fun observeSpeechVoiceClone(): StateFlow<SpeechVoiceCloneProgress?> = voiceDesignTasks.observeClone()
    suspend fun previewSpeechPreprocessing(request: SpeechPreprocessRequest): SpeechPreprocessSelection {
        onProcessStart(); return dataGate.write { speech.preparePreprocessing(request).selection }
    }
    /** One explicit LLM call; returns a script, never synthesizes or changes the source message. */
    suspend fun preprocessSpeech(request: SpeechPreprocessRequest): SpeechPreprocessResult {
        onProcessStart()
        val prepared = dataGate.write { speech.preparePreprocessing(request) }
        return prepared.process()
    }
    suspend fun getSpeechPricingRules(): SpeechPricingSnapshot { onProcessStart(); return dataGate.write { speechUsage.pricing() } }
    suspend fun replaceSpeechPricingRules(rules: List<SpeechPricingRule>, expected: PricingVersion) = writeData { speechUsage.replacePricing(rules, expected) }
    suspend fun installSpeechPricingCatalog(rules: List<SpeechPricingRule>, expected: PricingVersion) = writeData { speechUsage.replacePricing(rules, expected, catalog = true) }
    /** Caller-owned non-streaming synthesis. No automatic generation, cache write, or old request replay. */
    suspend fun synthesizeSpeech(request: SpeechRequest): SpeechAudio {
        onProcessStart()
        val prepared = dataGate.write { speech.prepare(request) }
        return dataGate.write { prepared.synthesize() }
    }
    suspend fun startSpeechTask(request: SpeechRequest, messageCandidateId: String? = null): TaskSnapshot {
        onProcessStart(); return speechTasks.start(request, messageCandidateId)
    }
    suspend fun startSystemSpeech(request: SystemSpeechRequest, playbackSpeed: Double = 1.0): TaskSnapshot {
        onProcessStart(); return speechPlayback.startSystem(request, playbackSpeed)
    }
    suspend fun startSpeechPlayback(assetId: String, pcmFormat: PcmPlaybackFormat? = null, playbackSpeed: Double = 1.0): TaskSnapshot {
        onProcessStart(); return speechPlayback.startAsset(assetId, pcmFormat, playbackSpeed)
    }
    /** Play explicitly selected generated/imported audio through the same foreground playback task. */
    suspend fun startChatAttachmentPlayback(attachmentId: String, pcmFormat: PcmPlaybackFormat? = null,
        playbackSpeed: Double = 1.0): TaskSnapshot {
        onProcessStart()
        return speechPlayback.startAttachment(attachmentId, pcmFormat, playbackSpeed)
    }
    /** Play a completed design/clone preview from its existing local attachment or bounded download through existing playback; does not reissue synthesis or cloning. */
    suspend fun startSpeechVoicePreviewPlayback(voiceTaskId: String, playbackSpeed: Double = 1.0): TaskSnapshot {
        onProcessStart()
        return speechPlayback.startVoicePreview(voiceTaskId, playbackSpeed)
    }
    suspend fun startCloudSpeechPlayback(request: SpeechRequest, pcmFormat: PcmPlaybackFormat? = null, playbackSpeed: Double = 1.0): TaskSnapshot {
        onProcessStart(); return speechPlayback.startCloud(request, pcmFormat, playbackSpeed)
    }
    /** Play existing cached/attachment audio in order, without synthesis or billing requests. */
    suspend fun startSpeechPlaylist(items: List<SpeechPlaylistItem>, playbackSpeed: Double = 1.0): TaskSnapshot {
        onProcessStart(); return speechPlayback.startPlaylist(items, playbackSpeed)
    }
    suspend fun skipSpeechPlaybackTo(taskId: String, itemIndex: Int, positionMs: Long = 0): SpeechPlaybackProgress {
        onProcessStart(); return speechPlayback.skipTo(taskId, itemIndex, positionMs)
    }
    suspend fun nextSpeechPlaybackItem(taskId: String): SpeechPlaybackProgress { onProcessStart(); return speechPlayback.next(taskId) }
    suspend fun previousSpeechPlaybackItem(taskId: String): SpeechPlaybackProgress { onProcessStart(); return speechPlayback.previous(taskId) }
    suspend fun getSpeechPlaybackProgress(taskId: String): SpeechPlaybackProgress { onProcessStart(); return speechPlayback.progress(taskId) }
    suspend fun awaitSpeechPlayback(taskId: String): SpeechPlaybackProgress { onProcessStart(); return speechPlayback.await(taskId) }
    suspend fun pauseSpeechPlayback(taskId: String): SpeechPlaybackProgress { onProcessStart(); return speechPlayback.pause(taskId, true) }
    suspend fun resumeSpeechPlayback(taskId: String): SpeechPlaybackProgress { onProcessStart(); return speechPlayback.pause(taskId, false) }
    suspend fun seekSpeechPlayback(taskId: String, positionMs: Long): SpeechPlaybackProgress { onProcessStart(); return speechPlayback.seek(taskId, positionMs) }
    fun observeSpeechPlayback(): StateFlow<SpeechPlaybackProgress?> = speechPlayback.observe()
    suspend fun getSpeechTaskProgress(taskId: String): SpeechTaskProgress { onProcessStart(); return speechTasks.progress(taskId) }
    suspend fun awaitSpeechTask(taskId: String): SpeechAsset { onProcessStart(); return speechTasks.await(taskId) }
    fun observeSpeechTasks(): StateFlow<SpeechTaskProgress?> = speechTasks.observe()
    suspend fun getSpeechAsset(assetId: String): SpeechAsset { onProcessStart(); return dataGate.write { speechCache.asset(assetId) } }
    suspend fun readSpeechAudio(assetId: String): SpeechAudio { onProcessStart(); return dataGate.write { speechCache.read(assetId) } }
    suspend fun getMessageSpeech(chatId: String, messageCandidateId: String): SpeechAsset? {
        onProcessStart(); return dataGate.write { speechCache.forMessage(chatId, messageCandidateId) }
    }
    suspend fun getSpeechMessageBinding(chatId: String, messageCandidateId: String): SpeechMessageBinding? {
        onProcessStart(); return dataGate.write { speechCache.messageBinding(chatId, messageCandidateId) }
    }
    suspend fun bindSpeechAsset(request: SpeechBindRequest): SpeechMessageBinding = writeData { speechCache.bind(request) }
    suspend fun unbindSpeechAsset(chatId: String, messageCandidateId: String, expectedAssetId: String): Boolean = writeData {
        speechCache.unbind(chatId, messageCandidateId, expectedAssetId)
    }
    suspend fun getSpeechCacheStats(assistantId: String? = null): SpeechCacheStats {
        onProcessStart(); return dataGate.write { speechCache.stats(assistantId) }
    }
    suspend fun clearSpeechCache(assistantId: String? = null): SpeechCacheClearResult {
        onProcessStart(); return dataGate.write { speechCache.clear(assistantId) }
    }
    suspend fun saveAssistant(cfg: AssistantConfig) = writeData { content.saveAssistant(cfg) }
    suspend fun listPresets() = content.listPresets()
    private val localConnection = DefaultConnectionService(content, credentials, usageLedger)

    suspend fun defaultConnection(): DefaultConnection {
        onProcessStart()
        return localConnection.read()
    }
    suspend fun saveDefaultConnection(expected: DefaultConnection, edit: DefaultConnectionEdit): DefaultConnection =
        writeData { localConnection.save(expected, edit) }
    suspend fun removeDefaultConnection(expected: DefaultConnection): DefaultConnection =
        writeData { localConnection.save(expected, null) }
    suspend fun testDefaultConnection(expected: DefaultConnection, edit: DefaultConnectionEdit): ConnectionTestResult =
        writeData { localConnection.test(expected, edit) }

    suspend fun savePreset(p: ModelPreset, expectedUpdatedAt: String? = null) =
        persistPreset(p, expectedUpdatedAt, null)

    /** Rotate into a new slot. A concurrently changed or imported preset keeps its own credential. */
    suspend fun savePresetWithCredential(p: ModelPreset, expectedUpdatedAt: String?, secret: String) =
        persistPreset(p, expectedUpdatedAt, secret.trim())

    private suspend fun persistPreset(p: ModelPreset, expectedUpdatedAt: String?, key: String?) = writeData {
        val raw = NativeJsonInput.parse(p.configJson) as? JsonObject ?: throw StError.Validation("模型预设格式无效")
        val provider = (raw["providerId"] as? JsonPrimitive)?.contentOrNull
        if (!key.isNullOrBlank()) {
            com.simpletavern.core.llm.ProviderHttpOptions.validateSecret(key)
            if (p.name.contains(key) || p.id.contains(key) || raw.toString().contains(key))
                throw StError.Validation("请勿将密钥放入名称、地址或请求头")
        }
        withContext(NonCancellable + Dispatchers.IO) {
            var staged: String? = null
            val providerChanged = try {
                content.transaction {
                    val previous = content.getPreset(p.id)
                    if ((expectedUpdatedAt != null || key != null) && previous?.updatedAt != expectedUpdatedAt)
                        throw StError.Conflict("预设已变化，请重新打开后再保存")
                    val old = previous?.configJson?.let { NativeJsonInput.parse(it) as? JsonObject }
                    val config = if (key == null) raw else {
                        val slot = if (previous == null && p.id != "default" && p.id.length in 1..1024 &&
                            !p.id.startsWith(CredentialStore.OAUTH_PREFIX) && !p.id.startsWith(CredentialStore.AWS_PREFIX) &&
                            !credentials.hasSecret(p.id)) p.id else "local-preset:" + UUID.randomUUID()
                        if (key.isNotBlank()) {
                            staged = slot
                            credentials.putSecret(slot, key)
                        }
                        JsonObject(raw + ("credentialId" to JsonPrimitive(slot)))
                    }
                    val selected = if (previous == null && "webSearchSource" !in config &&
                        provider in setOf("deepseek", "anthropic", "openai", "openai-chatgpt", "xai-oauth"))
                        JsonObject(config + ("webSearchSource" to JsonPrimitive("native"))) else config
                    content.savePreset(if (selected === raw) p else p.copy(configJson = selected.toString()))
                    // Older imports can identify Codex or Copilot solely by their official endpoint.
                    // Changing away from one of those must detach its login even if both IDs are absent.
                    previous != null && (old?.get("providerId") != config["providerId"] || old != null && (
                        ProviderConnectionSettings.isCopilot(old) != ProviderConnectionSettings.isCopilot(config) ||
                        ProviderConnectionSettings.isCodex(old) != ProviderConnectionSettings.isCodex(config)
                    ))
                }
            } catch (error: Throwable) {
                staged?.let { credentials.remove(it) }
                throw error
            }
            // OAuth refresh can read Room while holding its own lock. Log out only after commit.
            if (providerChanged) providerOAuth.logout(p.id)
        }
    }

    /** Only update the chosen model and effort. Leave newer context, member and memory edits intact. */
    suspend fun selectSessionModel(chatId: String, presetId: String?, model: String?, effort: String?) = writeData {
        chats.transaction {
            val chat = getChat(chatId)
            if (presetId != null && content.getPreset(presetId) == null) throw StError.NotFound("预设已移除")
            if (presetId == null && chat.sourceNamespace != null) throw StError.Validation("导入会话需要明确选择预设")
            fun read(raw: String?) = if (raw.isNullOrBlank()) JsonObject(emptyMap()) else
                NativeJsonInput.parse(raw) as? JsonObject ?: throw StError.Validation("会话参数无效，已保留原设置")
            val before = chat.overrides.paramsJson
            val changed = chat.overrides.presetId != presetId ||
                (read(before)["model"] as? JsonPrimitive)?.contentOrNull != model?.takeIf(String::isNotBlank)
            val params = read(if (changed) withoutSessionFast(before) else before).toMutableMap()
            if (model.isNullOrBlank()) params.remove("model") else params["model"] = JsonPrimitive(model)
            params.remove("reasoningEffort")
            if (effort == null) params.remove("reasoning_effort") else params["reasoning_effort"] = JsonPrimitive(effort)
            chats.saveSession(chat.copy(overrides = chat.overrides.copy(presetId = presetId,
                paramsJson = if (params.isEmpty()) null else JsonObject(params).toString())))
        }
    }

    suspend fun getPreset(id: String) = content.getPreset(id) ?: throw StError.NotFound(id)
    /** Explicitly sends one small model request and records its usage; cancellable, no automatic retry. */
    suspend fun testConnection(presetId: String): ConnectionTestResult = writeData { connectionTester.test(presetId) }
    suspend fun deletePreset(id: String, expectedUpdatedAt: String) = writeData {
        content.deletePreset(id, expectedUpdatedAt)
        providerOAuth.logout(id)
        credentials.remove(SubscriptionAuthService.key("openai-chatgpt", id) + ":registration")
    }
    suspend fun listAssistantConfigs() = content.listAssistantConfigurations()
    suspend fun getAssistantConfig(id: String) = content.getAssistant(id) ?: throw StError.NotFound(id)
    suspend fun saveAssistantConfig(config: AssistantConfig) = writeData { content.saveAssistant(config) }
    suspend fun deleteAssistantConfig(id: String, expectedUpdatedAt: String, deleteRelatedChats: Boolean = true): List<String> =
        writeData { content.deleteAssistant(id, expectedUpdatedAt, deleteRelatedChats) }
    suspend fun getAssistantMemoryPool(assistantId: String) = content.getAssistantMemoryPool(assistantId)
    suspend fun listRecentAssistantConversations(assistantId: String, limit: Int = 10) = assistantConversations.recent(assistantId, limit)
    suspend fun searchAssistantConversations(assistantId: String, query: String, limit: Int = 15, offset: Int = 0) =
        assistantConversations.search(assistantId, query, limit, offset)
    suspend fun readAssistantConversation(assistantId: String, chatId: String, afterOrder: Long = -1, limit: Int = 100) =
        assistantConversations.read(assistantId, chatId, afterOrder, limit)
    suspend fun listAssistantMemories(assistantId: String, afterId: String = "", limit: Int = 100) = content.listAssistantMemories(assistantId, afterId, limit)
    suspend fun getAssistantMemory(assistantId: String, memoryId: String) = content.getAssistantMemory(assistantId, memoryId)
    suspend fun createAssistantMemory(pool: AssistantMemoryPool, text: String) = writeData { content.createAssistantMemory(pool, text) }
    suspend fun updateAssistantMemory(pool: AssistantMemoryPool, memoryId: String, text: String, expectedContent: String) =
        writeData { content.updateAssistantMemory(pool, memoryId, text, expectedContent) }
    suspend fun deleteAssistantMemory(pool: AssistantMemoryPool, memoryId: String, expectedContent: String) =
        writeData { content.deleteAssistantMemory(pool, memoryId, expectedContent) }

    suspend fun createAssistantChat(binding: AssistantChatBinding = AssistantChatBinding("default"),
        title: String = "聊天助手", sandboxId: String? = null): ChatSession = writeData {
        sandboxId?.let { sandbox.requireSandbox(it) }
        assistants.create(binding, title, sandboxId)
    }
    suspend fun listAssistantChats(assistantId: String? = null): List<ChatSession> = chats.listSessions().filter {
        it.overrides.assistant?.let { binding -> assistantId == null || binding.assistantId == assistantId } == true
    }
    /** Same task/events/approval/stop API as ordinary generation; no replay or separate hidden worker. */
    suspend fun startAssistantGeneration(chatId: String, userText: String?, provider: ProviderConfig? = null,
        webSearch: WebSearchOptions = WebSearchOptions(), attachmentIds: List<String> = emptyList()): TaskSnapshot {
        onProcessStart()
        return dataGate.write {
            if (getChat(chatId).overrides.assistant == null) throw StError.Validation("not an assistant conversation")
            conversation.startGeneration(chatId, userText, provider, webSearch = webSearch, attachments = chatAttachments.references(attachmentIds))
        }
    }

    suspend fun listChats() = chats.listSessions()
    suspend fun getChat(id: String) = chats.getSession(id) ?: throw StError.NotFound(id)

    /** No expected chat creates a group. A single chat is copied. A group is edited in place. */
    suspend fun saveGroup(setup: GroupSetup, expected: ChatSession? = null): ChatSession =
        writeData { conversation.saveGroup(setup, expected) }

    suspend fun effectivePureAiMode(session: ChatSession): Boolean = contextBuilder.pureAiFor(session)

    /** Change only the boundary. The earlier-message preference survives a temporary reset. */
    suspend fun setContextBoundary(chatId: String, node: String?): ChatSession = writeData {
        chats.transaction {
            val current = getChat(chatId)
            if (tasks.activeGeneration(chatId).isNotEmpty()) throw StError.Conflict("请在本轮回复结束后再改上下文起点")
            if (node != null && chats.contextAnchorOrder(chatId, node) == null)
                throw StError.Conflict("目标消息已经变化，请重新选择")
            current.copy(overrides = current.overrides.copy(contextStartMessageId = node),
                updatedAt = Instant.now().toString()).also { chats.saveSession(it) }
        }
    }

    suspend fun sessionParameterPreview(chat: ChatSession): SessionParameterPreview =
        withContext(Dispatchers.IO) { previewSessionParameters(chat, content, providers) }

    suspend fun fastModeState(chatId: String): SessionFastMode = sessionFastMode(getChat(chatId), providers)
    suspend fun setSessionFastMode(expected: SessionFastMode, choice: FastChoice): SessionFastMode =
        writeData { saveSessionFastMode(expected, choice, providers, chats) }

    /** Commit just the context editor's fields. Only a new cutoff needs a live, selected memory marker.
     * Existing manual cutoffs follow their node even after a change of candidate. */
    suspend fun saveSessionContext(
        expected: ChatSession, prompt: String?, enabled: Boolean, mode: String, contextSize: Int?,
        contextStartMessageId: String?, keepBefore: Int?,
        generation: SessionGenerationSettings? = null,
    ): ChatSession = writeData {
        chats.transaction {
            val chat = getChat(expected.id)
            val current = chat.overrides
            val before = expected.overrides
            fun params(raw: String?) = if (raw.isNullOrBlank()) JsonObject(emptyMap()) else
                Jsonx.decodeOrNull<JsonObject>(raw) ?: throw StError.Validation("会话模型参数格式无效，请先检查参数。")
            fun size(p: JsonObject) = p["context_size"] ?: p["contextSize"]
            val latest = params(current.paramsJson)
            if (current.prompt != before.prompt || current.sessionSystemPromptEnabled != before.sessionSystemPromptEnabled ||
                current.sessionSystemPromptMode != before.sessionSystemPromptMode ||
                current.contextStartMessageId != before.contextStartMessageId ||
                current.contextStartKeepBeforeMessages != before.contextStartKeepBeforeMessages ||
                size(latest) != size(params(before.paramsJson)))
                throw StError.Conflict("系统提示或上下文设置已变化，请重新载入后核对。")
            if (mode !in setOf("append", "override_global", "override") || (contextSize ?: 0) < 0 || (keepBefore ?: 0) < 0)
                throw StError.Validation("请检查提示模式、上下文总长和向前保留条数。")
            if (contextStartMessageId != null && contextStartMessageId != before.contextStartMessageId) {
                val marker = memoryStore.getMemory(chat.id)?.anchorMessageId ?: current.lastAutoMemorySummaryAfterMessageId
                if (marker != contextStartMessageId || current.scenarioId != before.scenarioId)
                    throw StError.Conflict("情景或记忆位置已变化，请重新载入后核对。")
                try {
                    chats.selectedMessageOrder(chat.id, marker)
                } catch (_: StError.Conflict) {
                    throw StError.Conflict("记忆对应的消息已删除或切换了版本，请重新核对记忆。")
                }
            }
            val (updated, messageLimit) = if (generation == null) latest to current.contextMessageLimit
            else mergeSessionParameters(params(before.paramsJson), latest, before.contextMessageLimit,
                current.contextMessageLimit, generation)
            val oldSize = size(latest)
            val result = if (oldSize == contextSize?.let { JsonPrimitive(it) } || oldSize == JsonNull && contextSize == 0)
                updated else {
                val merged = updated.toMutableMap()
                merged.remove("contextSize")
                if (contextSize == null) merged.remove("context_size") else merged["context_size"] = JsonPrimitive(contextSize)
                JsonObject(merged)
            }
            val paramsJson = if (result == latest) current.paramsJson else result.takeIf { it.isNotEmpty() }?.toString()
            chat.copy(overrides = current.copy(
                prompt = prompt, sessionSystemPromptEnabled = enabled, sessionSystemPromptMode = mode,
                paramsJson = paramsJson, contextMessageLimit = messageLimit,
                contextStartMessageId = contextStartMessageId, contextStartKeepBeforeMessages = keepBefore,
            )).also { chats.saveSession(it) }
        }
    }

    suspend fun saveChat(session: ChatSession) = writeData {
        chats.transaction {
            val existing = chats.getSession(session.id)
            if (existing?.overrides?.scenarioId != session.overrides.scenarioId ||
                (session.overrides.scenarioId != null && existing?.characterId != session.characterId))
                throw StError.Conflict("会话情景已变化，请重新打开后再保存。")
            chats.saveSession(session)
        }
    }
    suspend fun renameChat(id: String, expectedTitle: String, title: String): ChatSession = writeData {
        chats.transaction {
            val current = getChat(id)
            if (current.title != expectedTitle) throw StError.Conflict("会话名称已变化，请重新打开设置")
            if (title.isBlank()) throw StError.Conflict("请填写会话名称")
            current.copy(title = title.trim(), updatedAt = Instant.now().toString()).also { chats.saveSession(it) }
        }
    }
    suspend fun deleteChat(id: String) = writeData { chats.deleteSession(id) }
    /**
     * A new session takes on the character's last played session: its scenario (feature Me07), and its model and
     * parameters (feature M12), if that preset is still there.
     */
    suspend fun createChat(characterId: String, title: String = "新对话", isGroup: Boolean = false, memberIds: List<String> = emptyList(),
        sandboxId: String? = null, openingMessageIndex: Int = 0, userPersonaId: String? = null, useDefaultPersona: Boolean = true,
        firstMessageCharacterId: String? = null, useOpeningMessage: Boolean = !isGroup || firstMessageCharacterId != null,
        pureAiMode: Boolean? = null, groupMvuPreset: String = "off", groupMvuPresetCharacterId: String? = null): ChatSession =
        writeData {
            // Sharing a lead character is not consent to share another group's story or model.
            val last = if (isGroup) null else chats.listSessions().filter { it.characterId == characterId && !it.isGroup }.maxByOrNull { it.updatedAt }
            val scenario = last?.overrides?.scenarioId?.takeIf { memoryStore.getScenario(it)?.characterId == characterId }
            val preset = last?.overrides?.presetId?.takeIf { content.getPreset(it) != null }
            val params = if (preset == null) null else try { withoutSessionFast(last.overrides.paramsJson) }
                catch (_: StError.Validation) { null } // Keep an unreadable legacy override on its original session.
            val created = conversation.createChat(characterId, title, isGroup, memberIds, sandboxId, openingMessageIndex, userPersonaId,
                useDefaultPersona, firstMessageCharacterId, useOpeningMessage, pureAiMode, groupMvuPreset, groupMvuPresetCharacterId)
            if (scenario == null && preset == null) created else chats.transaction {
                val current = chats.getSession(created.id) ?: throw StError.NotFound(created.id)
                current.copy(overrides = if (preset == null) current.overrides.copy(scenarioId = scenario) else current.overrides.copy(
                    scenarioId = scenario, presetId = preset, paramsJson = params)).also { chats.saveSession(it) }
            }
        }

    // ---- scenarios (feature Me07) ----
    suspend fun listScenarios(characterId: String): List<Scenario> = memoryStore.listScenarios(characterId)
    suspend fun getScenario(id: String): Scenario = memoryStore.getScenario(id) ?: throw StError.NotFound("scenario $id")
    suspend fun createScenario(characterId: String, name: String, content: String = ""): Scenario = writeData {
        getCharacter(characterId)
        val at = Instant.now().toString()
        Scenario(UUID.randomUUID().toString(), characterId, name.trim().ifBlank { "新情景" }, content, if (content.isEmpty()) 0 else 1, at, at)
            .also { memoryStore.putScenario(it) }
    }
    /** Renames a scenario or rewrites its memory; [expectedVersion] guards against a summary landing meanwhile. */
    suspend fun saveScenario(id: String, name: String, content: String, expectedVersion: Long): Scenario = writeData {
        chats.transaction {
            val current = getScenario(id)
            if (current.version != expectedVersion) throw StError.Conflict("scenario memory changed", mapOf("actual" to current.version.toString()))
            val next = current.copy(name = name.trim().ifBlank { current.name }, content = content,
                version = if (content == current.content) current.version else current.version + 1, updatedAt = Instant.now().toString())
            memoryStore.putScenario(next)
            next
        }
    }
    suspend fun deleteScenario(id: String) = writeData { memoryStore.deleteScenario(id) }
    /** Mounts [scenarioId] on a session, or none; the session then reads and adds to that scenario's memory. */
    suspend fun mountScenario(chatId: String, scenarioId: String?): ChatSession =
        writeData { memoryStore.mountScenario(chatId, scenarioId) }

    suspend fun createAndMountScenario(chatId: String, name: String): ChatSession = writeData {
        chats.transaction {
            val chat = getChat(chatId)
            val at = Instant.now().toString()
            val story = Scenario(UUID.randomUUID().toString(), chat.characterId,
                name.trim().ifEmpty { chat.title.ifBlank { "新情景" } }, "", 0, at, at)
            memoryStore.putScenario(story)
            memoryStore.mountScenario(chatId, story.id)
        }
    }

    /** A disabled policy never remembers consent to silent network requests. */
    suspend fun setAutoMemorySummary(chatId: String, everyN: Int?, silent: Boolean): ChatSession = writeData {
        if (everyN != null && everyN <= 0) throw StError.Validation("总结间隔必须为正整数。")
        chats.transaction {
            val chat = getChat(chatId)
            val current = chat.overrides
            val automatic = everyN != null && silent
            if (current.autoMemorySummaryEveryN == everyN && current.autoMemorySummarySilent == automatic)
                return@transaction chat
            if (db.tasks().activeSummariesForChat(chatId).isNotEmpty())
                throw StError.Conflict("请先处理或停止当前会话的记忆总结。")
            chat.copy(overrides = current.copy(autoMemorySummaryEveryN = everyN,
                autoMemorySummarySilent = automatic, autoMemorySummaryNextAskTier = 1),
                updatedAt = Instant.now().toString()).also { chats.saveSession(it) }
        }
    }

    suspend fun readScenarioState(chatId: String): ScenarioState = chats.transaction {
        val chat = getChat(chatId)
        val stories = listScenarios(chat.characterId)
        val story = stories.firstOrNull { it.id == chat.overrides.scenarioId }
        val sharing = if (story == null) 0 else chats.listSessions().count { it.overrides.scenarioId == story.id }
        val job = db.tasks().activeSummariesForChat(chatId).firstOrNull()?.let { memoryStore.getSummaryJob(it.id) }
        ScenarioState(chat, story, stories, sharing, memoryStore.getMemory(chatId), job)
    }

    suspend fun editScenarioMemory(chatId: String, content: String, expectedVersion: Long, expectedScenarioId: String?) =
        writeData {
            chats.transaction {
                if (getChat(chatId).overrides.scenarioId != expectedScenarioId)
                    throw StError.Conflict("会话已切换情景，请核对记忆后再保存。")
                memory.edit(chatId, content, expectedVersion)
            }
        }

    // ---- prompt injections (X15) and character settings (X11, X14) ----
    suspend fun saveQuickMessage(q: QuickMessage, expected: QuickMessage?) =
        writeData { content.saveQuickMessage(q, expected) }
    suspend fun deleteQuickMessage(id: String, expected: QuickMessage) =
        writeData { content.deleteQuickMessage(id, expected) }
    suspend fun savePromptInjection(p: PromptInjection, expected: PromptInjection?) =
        writeData { content.savePromptInjection(p, expected) }
    suspend fun deletePromptInjection(id: String, expected: PromptInjection) =
        writeData { content.deletePromptInjection(id, expected) }

    suspend fun listQuickMessages(): List<QuickMessage> = content.listQuickMessages()
    suspend fun saveQuickMessage(q: QuickMessage) = writeData { content.saveQuickMessage(q) }
    suspend fun deleteQuickMessage(id: String) = writeData { content.deleteQuickMessage(id) }
    suspend fun listPromptInjections(): List<PromptInjection> = content.listPromptInjections()
    suspend fun savePromptInjection(injection: PromptInjection) = writeData { content.savePromptInjection(injection) }
    suspend fun deletePromptInjection(id: String) = writeData { content.deletePromptInjection(id) }
    suspend fun getCharacterSettings(characterId: String): CharacterSettings = content.characterSettings(characterId)
    suspend fun saveCharacterSettings(characterId: String, settings: CharacterSettings) =
        writeData { content.saveCharacterSettings(characterId, settings) }
    /** Whether the character's tools come from an imported RikkaHub configuration rather than its own switches. */
    suspend fun characterHasImportedTools(characterId: String): Boolean =
        getCharacter(characterId).let { it.sourceNamespace?.substringBefore(':') == "rikka_hub" }

    /**
     * Mounts workspace [sandboxId] on a session (feature X11), or none. Mounting one says the character is to use
     * it, so its switch goes on; a group's members and an assistant keep their own settings. Unmounting leaves it.
     */
    suspend fun setChatWorkspace(chatId: String, sandboxId: String?): ChatSession = writeData {
        sandboxId?.let { sandbox.requireSandbox(it) }
        chats.transaction {
            val session = getChat(chatId)
            if (tasks.activeGeneration(chatId).isNotEmpty()) throw StError.Conflict("wait for the session's work to finish before changing its workspace")
            if (sandboxId != null && !session.isGroup && session.overrides.assistant == null) {
                val settings = content.characterSettings(session.characterId)
                if (!settings.workspaceTools) content.saveCharacterSettings(session.characterId, settings.copy(workspaceTools = true))
            }
            session.copy(sandboxId = sandboxId, updatedAt = Instant.now().toString()).also { chats.saveSession(it) }
        }
    }

    // ---- messages ----
    /** Oldest first: [offset] counts from the first message (observeMessages runs newest first). */
    suspend fun pageMessages(chatId: String, limit: Int, offset: Int) = chats.pageMessages(chatId, limit, offset)
    suspend fun foldedMessageOrdersBefore(chatId: String, before: Long, hasCalls: (String?) -> Boolean) =
        chats.foldedMessageOrdersBefore(chatId, before, hasCalls)
    suspend fun getMessageNode(nodeId: String): MessageNode = chats.getMessageNode(nodeId) ?: throw StError.NotFound("node $nodeId")
    suspend fun getMessageNodeForCandidate(candidateId: String): MessageNode = chats.transaction {
        val nodeId = chats.nodeIdForCandidate(candidateId) ?: throw StError.NotFound("candidate $candidateId")
        chats.getMessageNode(nodeId) ?: throw StError.NotFound("node $nodeId")
    }
    suspend fun messageCount(chatId: String) = chats.messageCount(chatId)
    /** Append a manual message without starting a model or tool task. */
    suspend fun setPureAiMode(expected: ChatSession, enabled: Boolean): ChatSession = writeData {
        chats.transaction {
            val current = getChat(expected.id)
            if (current.isGroup || current.overrides.assistant != null ||
                current.overrides.pureAiMode != expected.overrides.pureAiMode)
                throw StError.Conflict("会话模式已变化，请重新打开设置")
            if (tasks.activeGeneration(current.id).isNotEmpty()) throw StError.Conflict("请在回复结束后切换模式")
            current.copy(overrides = current.overrides.copy(pureAiMode = enabled)).also { chats.saveSession(it) }
        }
    }

    /** Manual input never requests a reply. Resolve and freeze the speaker inside the write. */
    suspend fun appendManualMessage(chatId: String, role: ChatRole, text: String, memberId: String?): MessageNode = writeData {
        chats.transaction {
            val chat = getChat(chatId)
            if (tasks.activeGeneration(chatId).isNotEmpty()) throw StError.Conflict("正在生成回复，请稍后再追加")
            if (text.isBlank() || role !in setOf(ChatRole.user, ChatRole.assistant, ChatRole.system))
                throw StError.Validation("请选择发言方并填写内容")
            val speaker = if (role != ChatRole.assistant) null else {
                val id = if (!chat.isGroup) chat.characterId else memberId?.takeIf { it in chat.memberIds }
                    ?: throw StError.Conflict("请选择仍在群聊中的成员")
                getCharacter(id)
            }
            val persona = if (role == ChatRole.user) contextBuilder.userPersonaFor(chat) else null
            chats.appendNode(chatId, MessageCandidate(UUID.randomUUID().toString(), role, text,
                characterId = speaker?.id, senderPersonaId = persona?.id,
                senderName = speaker?.name ?: persona?.name ?: "用户".takeIf { role == ChatRole.user },
                senderAvatar = speaker?.avatarRelativePath ?: persona?.avatarRelativePath, createdAt = Instant.now().toString()))
        }
    }

    suspend fun appendMessage(chatId: String, candidate: MessageCandidate, parentNodeId: String? = null): MessageNode = writeData {
        val session = chats.getSession(chatId) ?: throw StError.NotFound("chat $chatId")
        val message = if (candidate.role == ChatRole.user && candidate.senderPersonaId == null &&
            candidate.senderName == null && candidate.senderAvatar == null) {
            val persona = contextBuilder.userPersonaFor(session)
            candidate.copy(senderPersonaId = persona?.id, senderName = persona?.name?.takeIf { it.isNotBlank() } ?: "用户",
                senderAvatar = persona?.avatarRelativePath)
        } else candidate
        chats.appendNode(chatId, managedMessageMedia(message), parentNodeId)
    }
    suspend fun selectCandidate(nodeId: String, index: Int) = writeData { chats.selectCandidate(nodeId, index) }
    suspend fun addCandidate(nodeId: String, candidate: MessageCandidate, select: Boolean = true) = writeData { chats.addCandidate(nodeId, candidate, select) }
    suspend fun editSelected(nodeId: String, content: String) = writeData { chats.editSelected(nodeId, content) }
    /** Replace editable fields of the selected candidate; request and source metadata remain unchanged. */
    suspend fun editSelected(nodeId: String, edited: MessageCandidate): MessageNode = writeData {
        val selected = chats.getMessageNode(nodeId)?.selected ?: throw StError.NotFound("selected candidate")
        chats.editSelected(nodeId, managedMessageMedia(edited, selected))
    }

    data class MessageSpeaker(val id: String?, val name: String, val avatar: String?)
    data class MessageDetails(
        val selected: MessageCandidate, val index: Int, val count: Int, val roleLock: String?,
        val character: MessageSpeaker?, val user: MessageSpeaker,
    )

    /** Read just this version and its immediate context. Tool requests and their answers form one turn. */
    suspend fun messageDetails(chatId: String, nodeId: String, candidateId: String): MessageDetails = chats.transaction {
        val node = getMessageNode(nodeId)
        val selected = node.selected?.takeIf { node.chatId == chatId && it.id == candidateId }
            ?: throw StError.Conflict("当前版本已变化，请重新打开消息")
        if (selected.role == ChatRole.tool || selected.role == ChatRole.reasoning)
            throw StError.Validation("这条记录属于工具或思考过程，无法单独编辑")
        val chat = getChat(chatId)
        val previous = chats.selectedWindow(chatId, node.orderIndex - 1, 1).firstOrNull()?.candidate
        fun MessageCandidate.hasCalls() = toolCallsJson?.trim()?.let { it != "" && it != "[]" && it != "null" } == true
        val roleLock = when {
            selected.hasCalls() || !selected.toolCallId.isNullOrBlank() || !selected.toolRecordJson.isNullOrBlank() ||
                previous?.role == ChatRole.tool || previous?.hasCalls() == true -> "工具轮次需保留原发言方，可以修改思考内容。"
            chat.isGroup -> "群聊保留原发言成员，可以修改思考内容。"
            else -> null
        }
        val persona = contextBuilder.userPersonaFor(chat)
        val characterId = if (selected.role == ChatRole.assistant) selected.characterId ?: chat.characterId else chat.characterId
        val character = content.getCharacter(characterId)
        MessageDetails(
            selected, node.selectedIndex, node.candidates.size, roleLock,
            character?.let { MessageSpeaker(it.id, it.name, it.avatarRelativePath) },
            MessageSpeaker(persona?.id, persona?.name?.takeIf { it.isNotBlank() } ?: "用户", persona?.avatarRelativePath),
        )
    }

    /** Patch only the selected version. Recheck the snapshot, generation and authorship in one transaction. */
    suspend fun editMessageDetails(
        chatId: String, nodeId: String, expected: MessageDetails, role: ChatRole, reasoning: String,
    ): MessageNode = writeData {
        chats.transaction {
            if (tasks.activeGeneration(chatId).isNotEmpty()) throw StError.Conflict("请在本轮回复结束后再保存")
            val details = messageDetails(chatId, nodeId, expected.selected.id)
            val selected = details.selected
            if (selected != expected.selected) throw StError.Conflict("消息已变化，请重新打开后再编辑")
            val author = if (role == selected.role) selected else {
                details.roleLock?.let { throw StError.Conflict(it) }
                val changed = "发言方资料已变化，请重新打开消息"
                when (role) {
                    ChatRole.user -> {
                        val user = details.user
                        if (user != expected.user) throw StError.Conflict(changed)
                        selected.copy(role = role, characterId = null, senderPersonaId = user.id,
                            senderName = user.name, senderAvatar = user.avatar)
                    }
                    ChatRole.assistant -> {
                        val character = details.character ?: throw StError.Conflict("当前角色已不可用")
                        if (character != expected.character) throw StError.Conflict(changed)
                        selected.copy(role = role, characterId = character.id, senderPersonaId = null,
                            senderName = character.name, senderAvatar = character.avatar)
                    }
                    ChatRole.system -> selected.copy(role = role, characterId = null, senderPersonaId = null,
                        senderName = null, senderAvatar = null)
                    else -> throw StError.Validation("请选择系统、角色或用户")
                }
            }
            val thought = if (reasoning == selected.reasoningContent.orEmpty()) selected.reasoningContent
                else reasoning.takeUnless { it.isEmpty() }
            chats.editSelected(nodeId, author.copy(reasoningContent = thought))
        }
    }
    suspend fun truncateMessagesAfter(nodeId: String): Long = writeData { chats.truncateMessagesAfter(nodeId) }
    suspend fun editSelectedAndTruncate(nodeId: String, content: String): MessageNode = writeData { chats.editSelectedAndTruncate(nodeId, content) }
    suspend fun editSelectedAndTruncate(nodeId: String, edited: MessageCandidate): MessageNode = writeData {
        val selected = chats.getMessageNode(nodeId)?.selected ?: throw StError.NotFound("selected candidate")
        chats.editSelectedAndTruncate(nodeId, managedMessageMedia(edited, selected))
    }
    suspend fun deleteMessageNode(nodeId: String) = writeData { chats.deleteMessageNode(nodeId) }
    /** Clears reasoning and/or tool exchanges from every message of a session (feature X17). */
    suspend fun cleanChat(chatId: String, reasoning: Boolean, tools: Boolean): CleanReport = writeData { chats.clean(chatId, reasoning, tools) }
    suspend fun deleteCandidate(nodeId: String, candidateId: String): MessageNode? = writeData { chats.deleteCandidate(nodeId, candidateId) }
    suspend fun searchMessages(chatId: String, query: String) = chats.search(chatId, query)
    /** The latest model requests and what came back (feature G10), newest first, credentials masked; this run only. */
    fun httpLog(): List<com.simpletavern.core.llm.HttpLog.Entry> = com.simpletavern.core.llm.HttpLog.entries()
    fun clearHttpLog() = com.simpletavern.core.llm.HttpLog.clear()
    /** Every session's messages (feature F02), newest first. */
    suspend fun searchAllMessages(query: String, limit: Int = 100, offset: Int = 0): List<MessageHit> = chats.searchAll(query, limit, offset)
    suspend fun searchMessages(chatId: String, query: String, limit: Int, offset: Int = 0) =
        chats.search(chatId, query, limit, offset)

    private suspend fun managedMessageMedia(candidate: MessageCandidate, current: MessageCandidate? = null): MessageCandidate {
        val retained = current?.let { (it.images + it.attachments).associateBy(AttachmentRef::id) }.orEmpty()
        val newIds = (candidate.images + candidate.attachments).map(AttachmentRef::id).distinct().filterNot(retained::containsKey)
        val references = retained + chatAttachments.references(newIds).associateBy(AttachmentRef::id)
        fun resolve(refs: List<AttachmentRef>) = refs.map { references.getValue(it.id).copy(modelVisible = it.modelVisible) }
        return candidate.copy(images = resolve(candidate.images), attachments = resolve(candidate.attachments))
    }

    suspend fun forkChat(sourceChatId: String, forkAtMessageId: String, newTitle: String? = null): ChatSession {
        onProcessStart()
        return dataGate.write { conversation.fork(sourceChatId, forkAtMessageId, newTitle) }
    }
    suspend fun previewHistoryCompression(chatId: String, keepRecent: Int): HistoryCompressionPlan =
        writeData { memory.previewCompression(chatId, keepRecent) }

    suspend fun startHistoryCompression(plan: HistoryCompressionPlan): MemorySummaryJob =
        writeData { memory.startCompression(plan) }

    suspend fun latestHistoryCompression(chatId: String): HistoryCompressionDraft? =
        writeData { memory.latestCompression(chatId) }

    suspend fun applyHistoryCompression(draft: HistoryCompressionDraft, text: String, createBranch: Boolean = true,
                                        title: String? = null): ChatSession =
        writeData { conversation.applyCompression(draft, text, createBranch, title) }

    suspend fun branchChat(sourceChatId: String, newTitle: String? = null): ChatSession {
        onProcessStart()
        return dataGate.write { conversation.branch(sourceChatId, newTitle) }
    }
    suspend fun promoteChatToGroup(sourceChatId: String, memberIds: List<String>, newTitle: String? = null,
        memberSettings: Map<String, GroupMemberSettings> = emptyMap(), pureAiMode: Boolean? = null,
        userPersonaId: String? = null, useDefaultPersona: Boolean = true,
        groupSystemInjectDepth: Int = 5, groupSystemAlwaysAtBottom: Boolean = true): ChatSession {
        onProcessStart()
        return dataGate.write { conversation.promoteToGroup(sourceChatId, memberIds, newTitle, memberSettings, pureAiMode,
            userPersonaId, useDefaultPersona, groupSystemInjectDepth, groupSystemAlwaysAtBottom) }
    }
    suspend fun forkLineage(chatId: String) = conversation.forkLineage(chatId)

    fun observeGeneration(chatId: String): Flow<StreamEvent> = conversation.observe(chatId)

    /** Read a managed attachment through the existing bounded reader; no path or remote handle. */
    suspend fun getChatAttachmentContent(attachmentId: String): ContextMedia = writeData { chatAttachments.read(attachmentId) }

    /** Resolve one managed image by id for sampled decoding without materialising a Base64 copy. */
    suspend fun chatAttachmentPreviewFile(id: String): File = writeData {
        val ref = chatAttachments.references(listOf(id)).single()
        if (AttachmentMimeTypes.normalize(ref.mimeType) !in AttachmentMimeTypes.images)
            throw StError.Unsupported("此附件不支持图片预览。")
        withContext(Dispatchers.IO) {
            val file = chatAttachments.copySource(id)
            val info = file.fileAttributesNoFollow()
            if (!info.isRegularFile || info.size() !in 1..MessageAttachmentReader.MAX_UPLOAD_FILE_BYTES)
                throw StError.Validation("图片文件为空、不可用或过大。")
            file
        }
    }

    /** Copy a user-selected file into managed storage; never mount or retain its source handle. */
    suspend fun importChatAttachment(chatId: String, source: File, filename: String = source.name,
        mimeType: String = "application/octet-stream"): AttachmentRef = writeData {
        chatAttachments.import(chatId, filename, mimeType) { source.inputStream() }
    }
    suspend fun importChatAttachment(chatId: String, source: Uri, filename: String, mimeType: String): AttachmentRef = writeData {
        chatAttachments.importUri(chatId, source, filename, mimeType)
    }
    /** Files sent in sessions before, newest first, to send again (feature F06). */
    /** What [cleanUnusedAttachments] would remove (feature I13). */
    suspend fun findUnusedAttachments(everything: Boolean): AttachmentCleanReport = writeData { AttachmentCleaner(db, paths).find(everything) }
    suspend fun cleanUnusedAttachments(everything: Boolean): AttachmentCleanReport = writeData { AttachmentCleaner(db, paths).clean(everything) }
    suspend fun listRecentChatAttachments(limit: Int = 60, offset: Int = 0): List<AttachmentRef> = chatAttachments.recent(limit, offset)
    /** A copy of an earlier attachment for session [chatId], to send with its next message. */
    suspend fun reuseChatAttachment(chatId: String, attachmentId: String): AttachmentRef = writeData { chatAttachments.reuse(chatId, attachmentId) }
    /** Explicitly select fetched bytes (for example MCP media) as a new chat input. */
    suspend fun importChatAttachment(chatId: String, bytes: ByteArray, filename: String, mimeType: String): AttachmentRef = writeData {
        chatAttachments.import(chatId, filename, mimeType) { bytes.inputStream() }
    }

    suspend fun startGeneration(chatId: String, userText: String?, provider: ProviderConfig, interjectCharacterId: String? = null,
                                webSearch: WebSearchOptions = WebSearchOptions(), attachmentIds: List<String> = emptyList()): TaskSnapshot {
        onProcessStart()
        return dataGate.write { conversation.startGeneration(chatId, userText, provider, interjectCharacterId, webSearch = webSearch,
            attachments = chatAttachments.references(attachmentIds)) }
    }

    /** A pending send belongs to the worker until it appends the user message or terminates. */
    suspend fun openChatDraft(chatId: String): DraftSession {
        val store = ChatDraftStore(db)
        while (true) {
            writeData { store.open(chatId) }?.let { return it }
            kotlinx.coroutines.delay(80)
        }
    }

    fun observeDraftChatIds(): Flow<List<String>> = flow {
        onProcessStart()
        emitAll(db.imports().activeDraftIds(ChatDraftStore.NAMESPACE))
    }

    // Keep the library's Room query alive across brief pane changes and join it on core shutdown.
    // Direct callers of observeDraftChatIds().first() still read the latest transaction.
    val draftIndicators: StateFlow<Set<String>> by lazy {
        observeDraftChatIds().map { it.toSet() }.catch { emit(emptySet()) }
            .stateIn(scope, SharingStarted.WhileSubscribed(stopTimeoutMillis = 2_000, replayExpirationMillis = 0), emptySet())
    }

    suspend fun chatDraftDelivered(session: DraftSession, token: String): Boolean? =
        writeData { ChatDraftStore(db).delivered(session, token) }

    suspend fun saveChatDraft(session: DraftSession, revision: Long, value: ChatDraft) =
        writeData { ChatDraftStore(db).save(session, revision, value) }

    suspend fun startGeneration(chatId: String, userText: String?, interjectCharacterId: String? = null,
                                webSearch: WebSearchOptions = WebSearchOptions(), attachmentIds: List<String> = emptyList(),
                                draftToken: String? = null): TaskSnapshot {
        onProcessStart()
        return dataGate.write { conversation.startGeneration(chatId, userText, interjectCharacterId = interjectCharacterId, webSearch = webSearch,
            attachments = chatAttachments.references(attachmentIds), draftToken = draftToken) }
    }

    suspend fun startGroupGeneration(chatId: String, userText: String?, options: GroupGenerationOptions = GroupGenerationOptions(),
                                     webSearch: WebSearchOptions = WebSearchOptions(), attachmentIds: List<String> = emptyList(),
                                draftToken: String? = null): TaskSnapshot {
        onProcessStart()
        return dataGate.write { conversation.startGeneration(chatId, userText, groupOptions = options, webSearch = webSearch,
            attachments = chatAttachments.references(attachmentIds), draftToken = draftToken) }
    }

    suspend fun startRegeneration(chatId: String, nodeId: String, webSearch: WebSearchOptions = WebSearchOptions()): TaskSnapshot =
        writeData { conversation.startGeneration(chatId, null, persistUser = false, webSearch = webSearch, regenerateNodeId = nodeId) }

    suspend fun startRegeneration(chatId: String, nodeId: String, provider: ProviderConfig,
                                  webSearch: WebSearchOptions = WebSearchOptions()): TaskSnapshot =
        writeData { conversation.startGeneration(chatId, null, provider, persistUser = false, webSearch = webSearch, regenerateNodeId = nodeId) }

    suspend fun startGroupGeneration(chatId: String, userText: String?, provider: ProviderConfig,
                                     options: GroupGenerationOptions = GroupGenerationOptions(), webSearch: WebSearchOptions = WebSearchOptions(),
                                     attachmentIds: List<String> = emptyList()): TaskSnapshot {
        onProcessStart()
        return dataGate.write { conversation.startGeneration(chatId, userText, provider, groupOptions = options, webSearch = webSearch,
            attachments = chatAttachments.references(attachmentIds)) }
    }

    suspend fun getGroupGenerationProgress(taskId: String): GroupGenerationProgress {
        onProcessStart()
        return conversation.groupProgress(taskId)
    }

    suspend fun pauseGroupGeneration(taskId: String): GroupGenerationProgress =
        writeData { conversation.setGroupPaused(taskId, true) }

    /** Continue the original schedule without appending another user message or sampling again. */
    suspend fun resumeGroupGeneration(taskId: String): GroupGenerationProgress =
        writeData { conversation.setGroupPaused(taskId, false) }

    suspend fun previewProvider(chatId: String, characterId: String? = null): ProviderSelection {
        val session = getChat(chatId)
        return if (session.overrides.assistant != null) assistants.preview(session) else providers.preview(session, characterId)
    }
    /** Offline frozen catalog with adapter statuses; never chooses a model or initiates login. */
    suspend fun getProviderCatalog(): ProviderCatalogSnapshot = withContext(Dispatchers.IO) { ProviderCatalog.snapshot() }
    suspend fun getModelCatalog(providerId: String? = null, query: String? = null, offset: Int = 0, limit: Int = 100): ModelCatalogPage =
        withContext(Dispatchers.IO) { onProcessStart(); ModelCatalog.page(providerId, query, offset, limit) }
    suspend fun getModelCapabilities(model: String, providerId: String? = null): ModelCapabilitySelection =
        withContext(Dispatchers.IO) { onProcessStart(); ModelCatalog.capabilities(model, providerId) }
    suspend fun refreshModelCatalog(): ModelCatalogPage = withContext(Dispatchers.IO) {
        onProcessStart()
        val lease = dataGate.sharedLease()
        try { modelCatalogRefresh.update() } finally { lease.close() }
    }
    suspend fun previewModelPricingCatalog(selections: List<ModelCatalogPriceSelection>): List<PricingRule> =
        withContext(Dispatchers.IO) { onProcessStart(); ModelCatalog.pricingRules(selections) }
    suspend fun installModelPricingCatalog(selections: List<ModelCatalogPriceSelection>, expected: PricingVersion): PricingSnapshot = writeData {
        usageLedger.replacePricingRules(ModelCatalog.pricingRules(selections), expected, catalog = true)
    }
    suspend fun listProviderModels(presetId: String, pageToken: String? = null, pageSize: Int = 100,
        kind: ProviderModelDirectoryKind = ProviderModelDirectoryKind.MODELS): ProviderModelPage =
        withContext(Dispatchers.IO) {
            onProcessStart()
            val lease = dataGate.sharedLease()
            try {
                val provider = providers.resolveModelListing(presetId)
                providerModels.list(provider, pageToken, pageSize, kind)
            } finally {
                lease.close()
            }
        }
    suspend fun setProviderCredential(credentialId: String, apiKey: String) = writeData {
        if (credentialId.startsWith(CredentialStore.OAUTH_PREFIX)) throw StError.Validation("use the provider OAuth login API")
        if (credentialId.startsWith(CredentialStore.AWS_PREFIX)) throw StError.Validation("use the Bedrock AWS credentials API")
        credentials.putSecret(credentialId, apiKey)
    }
    suspend fun setBedrockAwsCredentials(credentialId: String, accessKeyId: String, secretAccessKey: String, sessionToken: String? = null): String {
        val actualId = if (credentialId.startsWith(CredentialStore.AWS_PREFIX)) credentialId else CredentialStore.AWS_PREFIX + credentialId
        if (actualId == CredentialStore.AWS_PREFIX || actualId.length > 1024 || actualId.any(Char::isISOControl))
            throw StError.Validation("invalid AWS credential reference")
        val credential = AwsBedrockCredentials(accessKeyId, secretAccessKey, sessionToken)
        credential.validate()
        writeData { credentials.putSecret(actualId, Jsonx.encode(credential)) }
        return actualId
    }
    /** The stored key, for the settings field to show (masked until asked, as the desktop does); none for OAuth/AWS records. */
    suspend fun getProviderCredential(credentialId: String): String? =
        if (credentialId.startsWith(CredentialStore.OAUTH_PREFIX) || credentialId.startsWith(CredentialStore.AWS_PREFIX)) null
        else credentials.getSecret(credentialId)
    suspend fun hasProviderCredential(credentialId: String) =
        if (credentialId.startsWith(CredentialStore.AWS_PREFIX)) !credentials.getSecrets(setOf(credentialId), allowAws = true)[credentialId].isNullOrBlank()
        else credentials.hasSecret(credentialId)
    suspend fun removeProviderCredential(credentialId: String) = writeData {
        if (credentialId.startsWith(CredentialStore.OAUTH_PREFIX)) throw StError.Validation("use the provider OAuth logout API")
        credentials.remove(credentialId, allowAws = credentialId.startsWith(CredentialStore.AWS_PREFIX))
    }
    suspend fun startProviderDeviceLogin(presetId: String): ProviderDeviceLogin {
        onProcessStart(); return providerOAuth.start(presetId)
    }
    suspend fun pollProviderDeviceLogin(loginId: String): ProviderDeviceLogin {
        onProcessStart(); return providerOAuth.poll(loginId)
    }
    suspend fun startProviderBrowserLogin(presetId: String): ProviderBrowserLogin {
        onProcessStart(); return providerOAuth.startBrowser(presetId)
    }
    suspend fun completeProviderBrowserLogin(loginId: String, callbackUrl: String): ProviderDeviceLogin {
        onProcessStart(); return providerOAuth.completeBrowser(loginId, callbackUrl)
    }
    suspend fun cancelProviderDeviceLogin(loginId: String): ProviderDeviceLogin {
        onProcessStart(); return providerOAuth.cancel(loginId)
    }
    suspend fun getProviderSubscriptionUsage(presetId: String): ProviderSubscriptionUsage {
        onProcessStart(); return providerOAuth.usage(presetId)
    }
    fun getChatGPTSubscriptionNotice(): String = SubscriptionAuthService.NOTICE
    /** Host opens authorizeUrl with ACTION_VIEW; pollProviderDeviceLogin observes the native loopback listener. */
    suspend fun getProviderOAuthStatus(presetId: String): ProviderOAuthStatus {
        onProcessStart(); return providerOAuth.status(presetId)
    }
    suspend fun refreshProviderOAuth(presetId: String): ProviderOAuthStatus {
        onProcessStart(); providerOAuth.connection(presetId, forceRefresh = true)
        return providerOAuth.status(presetId)
    }
    suspend fun logoutProviderOAuth(presetId: String) {
        onProcessStart(); providerOAuth.logout(presetId)
    }
    suspend fun configureGoogleVertexPreset(presetId: String, options: GoogleVertexOptions, expectedUpdatedAt: String): ModelPreset {
        onProcessStart(); return providerOAuth.configureVertex(presetId, options, expectedUpdatedAt)
    }
    suspend fun setGoogleVertexServiceAccount(presetId: String, serviceAccountJson: String): ProviderOAuthStatus {
        onProcessStart(); return providerOAuth.setVertexServiceAccount(presetId, serviceAccountJson)
    }

    suspend fun inspectGeminiCaches(chatId: String, characterId: String? = null): GeminiCacheInspection {
        onProcessStart()
        return geminiCacheTasks.sessionView(chatId, characterId)
    }

    /** Same context and local schemas as a generation. No MCP discovery, uploads or credential refresh. */
    internal suspend fun cachePrefixInputs(session: ChatSession, member: String?, provider: ProviderConfig): Pair<List<ContextMessage>, JsonArray> {
        val assistant = assistants.prepare(session, provider, offline = true)
        val tools = if (assistant == null) sourceTools(session, member, true) else assistant.tools
        try {
            val definitions = tools?.definitions ?: JsonArray(emptyList())
            val messages = assistant?.messages ?: contextBuilder.build(session, member,
                outputTokens = com.simpletavern.core.memory.ContextTokens.output(provider),
                toolsJson = definitions.takeIf { it.isNotEmpty() }?.toString()).messages
            return messages to definitions
        } finally {
            withContext(NonCancellable) { tools?.close() }
        }
    }

    /** Local preview only. It does not request a token or issue a provider call. */
    suspend fun previewGeminiCacheCreate(chatId: String, characterId: String? = null,
        historyTail: Boolean = false, ttlSeconds: Long = 3600): GeminiCachePrefixPreview =
        geminiCacheTasks.preview(this, chatId, characterId, historyTail, ttlSeconds)

    suspend fun startGeminiCacheCreate(preview: GeminiCachePrefixPreview): TaskSnapshot {
        onProcessStart(); return geminiCacheTasks.create(this, preview)
    }

    /** Explicit manual operation. Source-configured generation uses its own recorded child operation; startup/import never execute it. */
    suspend fun startGeminiCacheCreate(request: GeminiCacheCreateRequest): TaskSnapshot {
        onProcessStart(); return geminiCacheTasks.create(request)
    }
    /** Select/clear a current-process cache binding. No network or cache creation. */
    suspend fun setGeminiCacheForGeneration(chatId: String, selection: GeminiCacheGenerationSelection?, characterId: String? = null): GeminiCacheGenerationSelection? {
        onProcessStart(); return geminiCacheTasks.select(chatId, selection, characterId)
    }
    suspend fun getGeminiCacheForGeneration(chatId: String, characterId: String? = null): GeminiCacheGenerationSelection? {
        onProcessStart(); return geminiCacheTasks.selection(chatId, characterId)
    }
    /** Explicit account observation only. Each page is a new task; tokens never leave the runtime service. */
    suspend fun startGeminiCacheList(chatId: String, characterId: String? = null, pageSize: Int = 100,
        previousListTaskId: String? = null): TaskSnapshot {
        onProcessStart(); return geminiCacheTasks.list(chatId, characterId, pageSize, previousListTaskId)
    }
    suspend fun startGeminiCacheOperation(chatId: String, referenceTaskId: String, action: GeminiCacheAction,
        ttlSeconds: Long? = null, expireTime: String? = null): TaskSnapshot {
        onProcessStart(); return geminiCacheTasks.manage(chatId, referenceTaskId, action, ttlSeconds, expireTime)
    }
    suspend fun getGeminiCacheOperation(taskId: String): GeminiCacheTaskProgress {
        onProcessStart(); return geminiCacheTasks.progress(taskId)
    }
    suspend fun geminiCacheOperationsPage(afterTaskId: String = "", limit: Int = 100): List<GeminiCacheTaskProgress> {
        onProcessStart(); return geminiCacheTasks.page(afterTaskId, limit)
    }
    fun observeGeminiCacheOperation(): StateFlow<GeminiCacheTaskProgress?> = geminiCacheTasks.observe()

    /** Local durable causal view, not a remote list or replay index. */
    suspend fun getGeminiCacheResource(referenceTaskId: String, at: String = Instant.now().toString()): GeminiCacheResourceState {
        onProcessStart(); return geminiCacheTasks.resource(referenceTaskId, at)
    }
    /** Read-only conditional storage estimates from durable evidence, never provider settlement. */
    suspend fun getGeminiCacheStorage(referenceTaskId: String, at: String = Instant.now().toString()): GeminiCacheStorageView {
        onProcessStart(); return geminiCacheTasks.storage(referenceTaskId, at)
    }
    suspend fun geminiCacheResourcesPage(chatId: String, afterKey: String = "", limit: Int = 100,
        at: String = Instant.now().toString()): GeminiCacheResourcePage {
        onProcessStart(); return geminiCacheTasks.resources(chatId, afterKey, limit, at)
    }
    /** Explicit conditional DELETE; stale inspection, use lease, changed credentials or uncertain state refuses it. */
    suspend fun startGeminiCacheCleanup(chatId: String, referenceTaskId: String, expectedFrontierTaskIds: List<String>): TaskSnapshot {
        if (expectedFrontierTaskIds.size !in 1..64) throw StError.Validation("invalid cache cleanup frontier")
        val expected = expectedFrontierTaskIds.toList()
        onProcessStart(); return geminiCacheTasks.manage(chatId, referenceTaskId, GeminiCacheAction.DELETE, expectedFrontier = expected)
    }

    suspend fun getGeminiCachePricingRules(): GeminiCachePricingSnapshot {
        onProcessStart(); return dataGate.write { geminiCachePrices.pricing() }
    }
    suspend fun replaceGeminiCachePricingRules(rules: List<GeminiCachePricingRule>, expected: PricingVersion) =
        writeData { geminiCachePrices.replace(rules, expected) }
    suspend fun installGeminiCachePricingCatalog(rules: List<GeminiCachePricingRule>, expected: PricingVersion) =
        writeData { geminiCachePrices.replace(rules, expected, catalog = true) }
    /** Read-only estimate from supplied public owner/quantity; no account lookup or remote request. */
    suspend fun estimateGeminiCacheCost(owner: GeminiCacheOwner, tokenCount: Long?, storageSeconds: Long = 3600,
        at: String = Instant.now().toString()): GeminiCacheCostQuote {
        onProcessStart(); return dataGate.write { geminiCachePrices.quote(owner, tokenCount, storageSeconds, at) }
    }

    suspend fun stopTask(taskId: String, reason: TaskTerminalReason = TaskTerminalReason.USER_STOP): TaskSnapshot {
        onProcessStart()
        val task = tasks.get(taskId) ?: throw StError.NotFound(taskId)
        return when (task.kind) {
            TaskKind.MEMORY_SUMMARY -> memory.stopSummary(taskId, reason)
            TaskKind.MVU_UPDATE, TaskKind.KG_UPDATE -> memory.stopStateMaintenance(taskId, reason)
            TaskKind.SANDBOX_SHELL, TaskKind.SANDBOX_FILE -> sandboxTasks.stop(taskId, reason)
            TaskKind.BACKUP -> backupTasks.stop(taskId, reason)
            TaskKind.RESTORE -> restoreTasks.stop(taskId, reason)
            TaskKind.IMPORT -> importTasks.stop(taskId, reason)
            TaskKind.FILE_COPY -> copyTasks.stop(taskId, reason)
            TaskKind.FILE_EXPORT -> exportTasks.stop(taskId, reason)
            TaskKind.SPEECH_SYNTHESIS -> speechTasks.stop(taskId, reason)
            TaskKind.SPEECH_VOICE_DESIGN, TaskKind.SPEECH_VOICE_CLONE -> voiceDesignTasks.stop(taskId, reason)
            TaskKind.SPEECH_PLAYBACK -> speechPlayback.stop(taskId, reason)
            TaskKind.GEMINI_CACHE_OPERATION, TaskKind.GEMINI_CACHE_LIST -> geminiCacheTasks.stop(taskId, reason)
            else -> conversation.stop(taskId, reason)
        }
    }

    // ---- memory ----
    suspend fun getMemory(chatId: String) = memory.get(chatId)
    suspend fun editMemory(chatId: String, content: String, expectedVersion: Long?) = writeData { memory.edit(chatId, content, expectedVersion) }
    suspend fun summarizeMemory(chatId: String, provider: ProviderConfig): MemorySummaryJob {
        onProcessStart()
        return dataGate.write { memory.summarize(chatId, provider) }
    }
    suspend fun summarizeMemory(chatId: String): MemorySummaryJob {
        onProcessStart()
        return dataGate.write { memory.summarize(chatId, providers.resolve(getChat(chatId))) }
    }
    suspend fun startMemorySummary(chatId: String, rebuild: Boolean = false): MemorySummaryJob {
        onProcessStart()
        return dataGate.write { memory.startSummary(chatId, rebuild = rebuild) }
    }
    suspend fun startMemorySummary(chatId: String, provider: ProviderConfig, rebuild: Boolean = false): MemorySummaryJob {
        onProcessStart()
        return dataGate.write { memory.startSummary(chatId, provider, rebuild) }
    }
    suspend fun getMemorySummaryJob(id: String): MemorySummaryJob {
        onProcessStart()
        return memory.getSummaryJob(id)
    }
    suspend fun getMemorySummaryProgress(id: String): MemorySummaryProgress {
        onProcessStart()
        return memory.getSummaryProgress(id)
    }
    suspend fun listMemorySummaryJobs(chatId: String): List<MemorySummaryJob> {
        onProcessStart()
        return memory.listSummaryJobs(chatId)
    }
    suspend fun pendingMemorySummary(chatId: String): MemorySummaryJob? {
        onProcessStart()
        return memory.pendingSummary(chatId)
    }
    suspend fun confirmMemorySummary(id: String): MemorySummaryJob {
        onProcessStart()
        return dataGate.write { memory.confirmSummary(id) }
    }
    suspend fun dismissMemorySummary(id: String): MemorySummaryJob {
        onProcessStart()
        return dataGate.write { memory.dismissSummary(id) }
    }
    suspend fun buildContext(chatId: String, characterIdOverride: String? = null): ContextBuildResult = withContext(Dispatchers.Default) {
        val session = getChat(chatId)
        if (session.overrides.assistant != null) assistants.context(session) else contextBuilder.build(session, characterIdOverride)
    }
    private val mvuPanel = MvuPanelService(db, chats, content, memoryStore, memory, providers)
    fun observeMvuStrip(chatId: String): Flow<MvuStripSnapshot?> = mvuPanel.observeStrip(chatId)
    fun observeMvuPanel(chatId: String): Flow<MvuPanelSnapshot?> = mvuPanel.observe(chatId)
    fun observeMvuLogs(chatId: String, limit: Int = 100): Flow<List<MvuWorkLog>> = mvuPanel.logs(chatId, limit)
    suspend fun loadMvuPanel(chatId: String): MvuPanelSnapshot = mvuPanel.load(chatId)
    suspend fun saveMvuOverrides(expected: MvuPanelSnapshot, mode: String?, directive: String?): MvuPanelSnapshot =
        writeData { mvuPanel.saveOverrides(expected, mode, directive) }
    suspend fun saveMvuTables(expected: MvuPanelSnapshot, tables: List<StatusTableDef>): MvuPanelSnapshot =
        writeData { mvuPanel.saveTables(expected, tables) }
    suspend fun saveMvuProvider(expected: MvuPanelSnapshot, model: String?): MvuPanelSnapshot =
        writeData { mvuPanel.saveProvider(expected, model) }
    suspend fun startMvuOnly(expected: MvuPanelSnapshot): TaskSnapshot = writeData { mvuPanel.start(expected) }
    suspend fun scanContentRegex(expected: MvuPanelSnapshot, rules: ContentRegexSnapshot): ContentRegexScan =
        writeData { mvuPanel.scan(expected, rules) }
    suspend fun getMvu(chatId: String) = memory.getMvu(chatId)
    suspend fun saveMvu(state: MvuState, expectedVersion: Int?) = writeData { memory.saveMvu(state, expectedVersion) }
    fun observeGraph(chatId: String): Flow<GraphSnapshot?> = mvuPanel.observeGraph(chatId)
    fun observeGraphSummary(chatId: String): Flow<GraphSummary?> = mvuPanel.observeGraphSummary(chatId)
    suspend fun loadGraph(chatId: String): GraphSnapshot = mvuPanel.loadGraph(chatId)
    suspend fun saveGraphSettings(expected: GraphSnapshot, settings: GraphSettings): GraphSnapshot =
        writeData { mvuPanel.saveGraphSettings(expected, settings) }
    suspend fun saveGraph(expected: GraphSnapshot, graph: KnowledgeGraph): GraphSnapshot =
        writeData { mvuPanel.saveGraph(expected, graph) }
    suspend fun startGraphUpdate(expected: GraphSnapshot): TaskSnapshot = writeData { mvuPanel.startGraph(expected) }
    suspend fun previewGraph(expected: GraphSnapshot, settings: GraphSettings): GraphPreview =
        withContext(Dispatchers.Default) { mvuPanel.previewGraph(expected, settings, contextBuilder) }
    suspend fun getKg(chatId: String) = memory.getKg(chatId)
    suspend fun saveKg(kg: KnowledgeGraph, expectedVersion: Int?) = writeData { memory.saveKg(kg, expectedVersion) }
    suspend fun upsertKgEntity(chatId: String, entity: KgEntity, expectedVersion: Int?) = writeData { memory.upsertKgEntity(chatId, entity, expectedVersion) }
    suspend fun upsertKgRelation(chatId: String, relation: KgRelation, expectedVersion: Int?) = writeData { memory.upsertKgRelation(chatId, relation, expectedVersion) }

    suspend fun previewStateMaintenanceProvider(chatId: String) = providers.previewMaintenance(getChat(chatId))
    suspend fun startMvuUpdate(chatId: String, includeKg: Boolean = true): TaskSnapshot {
        onProcessStart()
        return dataGate.write { memory.startMvuUpdate(chatId, includeKg) }
    }
    suspend fun startMvuUpdate(chatId: String, provider: ProviderConfig, includeKg: Boolean = true): TaskSnapshot {
        onProcessStart()
        return dataGate.write { memory.startMvuUpdate(chatId, includeKg, provider) }
    }
    suspend fun startKgUpdate(chatId: String): TaskSnapshot {
        onProcessStart()
        return dataGate.write { memory.startKgUpdate(chatId) }
    }
    suspend fun startKgUpdate(chatId: String, provider: ProviderConfig): TaskSnapshot {
        onProcessStart()
        return dataGate.write { memory.startKgUpdate(chatId, provider) }
    }
    /** Explicit replacement from initial tables/empty graph after every fixed history segment succeeds. */
    suspend fun startStateHistoryRebuild(chatId: String, maintainMvu: Boolean = true, includeKg: Boolean = true): TaskSnapshot {
        onProcessStart()
        return dataGate.write { memory.startStateHistoryRebuild(chatId, maintainMvu, includeKg) }
    }
    suspend fun startStateHistoryRebuild(chatId: String, provider: ProviderConfig,
                                         maintainMvu: Boolean = true, includeKg: Boolean = true): TaskSnapshot {
        onProcessStart()
        return dataGate.write { memory.startStateHistoryRebuild(chatId, maintainMvu, includeKg, provider) }
    }
    suspend fun getStateMaintenance(taskId: String): StateMaintenanceResult {
        onProcessStart()
        return memory.getStateMaintenance(taskId)
    }
    suspend fun listStateMaintenance(chatId: String, limit: Int = 100): List<StateMaintenanceResult> {
        onProcessStart()
        return memory.listStateMaintenance(chatId, limit)
    }
    suspend fun listMvuLogs(chatId: String, limit: Int = 100): List<MvuWorkLog> {
        onProcessStart()
        return memory.listMvuLogs(chatId, limit)
    }

    // ---- body rules & extraction queue (raw messages remain unchanged) ----
    suspend fun loadContentRegex(scope: ContentRegexScope, id: String? = null): ContentRegexSnapshot =
        memory.loadContentRegex(scope, id)
    suspend fun saveContentRegex(expected: ContentRegexSnapshot, edit: ContentRegexEdit): ContentRegexSnapshot =
        writeData { memory.saveContentRegex(expected, edit) }
    suspend fun contentRegexProjector(chatId: String): ContentRegexProjector = memory.contentRegexProjector(chatId)
    suspend fun validateContentRegexRule(rule: ContentRegexRule) = memory.validateContentRegexRule(rule)
    suspend fun previewContentRegexEdit(expected: ContentRegexSnapshot, edit: ContentRegexEdit, text: String,
        role: ChatRole = ChatRole.assistant, reasoning: Boolean = false, opening: Boolean = false): ContentRegexOutput =
        memory.previewContentRegexEdit(expected, edit, text, role, reasoning, opening)
    suspend fun previewContentRegexRule(rule: ContentRegexRule, text: String, role: ChatRole = ChatRole.assistant,
        reasoning: Boolean = false, opening: Boolean = false): ContentRegexOutput =
        memory.previewContentRegexRule(rule, text, role, reasoning, opening)
    suspend fun effectiveContentRegexRules(chatId: String) = memory.effectiveContentRegexRules(chatId)
    suspend fun sessionContentRegexRules(chatId: String) = memory.sessionContentRegexRules(chatId)
    suspend fun characterContentRegexRules(characterId: String) = memory.characterContentRegexRules(characterId)
    suspend fun saveSessionContentRegexRules(chatId: String, rules: List<ContentRegexRule>, expectedRules: List<ContentRegexRule>) =
        writeData { memory.saveSessionContentRegexRules(chatId, rules, expectedRules) }
    suspend fun saveCharacterContentRegexRules(characterId: String, rules: List<ContentRegexRule>, expectedRules: List<ContentRegexRule>) =
        writeData { memory.saveCharacterContentRegexRules(characterId, rules, expectedRules) }
    suspend fun upsertSessionContentRegexRule(chatId: String, rule: ContentRegexRule, expectedRules: List<ContentRegexRule>) =
        writeData { memory.upsertSessionContentRegexRule(chatId, rule, expectedRules) }
    suspend fun deleteSessionContentRegexRule(chatId: String, ruleId: String, expectedRules: List<ContentRegexRule>) =
        writeData { memory.deleteSessionContentRegexRule(chatId, ruleId, expectedRules) }
    suspend fun previewContentRegex(chatId: String, text: String, role: ChatRole = ChatRole.assistant) = memory.previewContentRegex(chatId, text, role)
    suspend fun previewMessageContentRegex(chatId: String, messageId: String) = memory.previewMessageContentRegex(chatId, messageId)
    suspend fun scanContentRegex(chatId: String, throughMessageId: String? = null): List<ContentRegexRecord> {
        onProcessStart()
        return dataGate.write { memory.scanContentRegex(chatId, throughMessageId) }
    }
    suspend fun getContentRegexRecord(chatId: String, messageId: String) = memory.getContentRegexRecord(chatId, messageId)
    suspend fun listContentRegexRecords(chatId: String, limit: Int = 100) = memory.listContentRegexRecords(chatId, limit)
    suspend fun pendingContentRegex(chatId: String, limit: Int = 100) = memory.pendingContentRegex(chatId, limit)

    // ---- import / export ----
    suspend fun preflightImport(zip: File) = importer.preflight(zip)
    suspend fun preflightImport(archive: Uri): PreflightResult {
        onProcessStart()
        return importTasks.preflight(archive)
    }
    suspend fun runImport(zip: File, sourceHint: String? = null, sourceLibraryId: String? = null): ImportReport {
        return importTasks.await(startImport(zip, sourceHint, sourceLibraryId).id)
    }
    suspend fun startImport(zip: File, sourceHint: String? = null, sourceLibraryId: String? = null): TaskSnapshot {
        onProcessStart()
        return importTasks.start(zip, sourceHint, sourceLibraryId)
    }
    suspend fun startImport(uri: Uri, sourceHint: String? = null, sourceLibraryId: String? = null): TaskSnapshot {
        onProcessStart()
        return importTasks.start(uri, sourceHint, sourceLibraryId)
    }
    suspend fun runImport(uri: Uri, sourceHint: String? = null, sourceLibraryId: String? = null): ImportReport =
        importTasks.await(startImport(uri, sourceHint, sourceLibraryId).id)
    suspend fun getImportTaskProgress(taskId: String): ImportTaskProgress { onProcessStart(); return importTasks.progress(taskId) }
    fun observeImportTaskProgress() = importTasks.observe()
    suspend fun getImportReport(batchId: String) = importer.getReport(batchId)
    suspend fun importedSourceRevisions(namespace: String) = importer.sourceRevisions(namespace)
    suspend fun listImportedSources() = importer.sourceNamespaces()
    fun cancelImport() { importTasks.cancelActive(); importer.requestCancel() }
    fun observeImportProgress() = importer.observeProgress()

    suspend fun startBackup(destination: File, options: BackupOptions = BackupOptions(),
                            password: CharArray? = null, overwrite: Boolean = false): TaskSnapshot {
        onProcessStart()
        return backupTasks.start(destination, options, password, overwrite)
    }
    /** URI writes use wt to replace the user-authorized target; failures may leave partial bytes and are not atomic or replayed. */
    suspend fun startBackup(destination: Uri, options: BackupOptions = BackupOptions(),
                            password: CharArray? = null): TaskSnapshot {
        onProcessStart()
        return backupTasks.start(destination, options, password)
    }
    suspend fun preflightNativeBackup(archive: File): NativeBackupPreflight {
        onProcessStart()
        return NativeBackupPreflightService(db).inspect(archive)
    }
    suspend fun preflightNativeBackup(archive: Uri): NativeBackupPreflight {
        onProcessStart()
        return restoreTasks.preflight(archive)
    }
    suspend fun inspectNativeRestore(archive: File, password: CharArray? = null,
                                     mode: NativeRestoreMode = NativeRestoreMode.ADD_MISSING): NativeRestoreInspection {
        onProcessStart()
        return NativeRestoreInspectionService(db, paths, tasks, dataGate, credentials).inspect(archive, password, mode)
    }
    /** The content URI is already authorized; no persistable permission or replay is retained. */
    suspend fun inspectNativeRestore(archive: Uri, password: CharArray? = null,
                                     mode: NativeRestoreMode = NativeRestoreMode.ADD_MISSING): NativeRestoreInspection {
        onProcessStart()
        return restoreTasks.inspect(archive, password, mode)
    }
    suspend fun startNativeRestore(archive: File, password: CharArray? = null,
                                   mode: NativeRestoreMode = NativeRestoreMode.ADD_MISSING): TaskSnapshot {
        onProcessStart()
        return restoreTasks.start(archive, password, mode)
    }
    suspend fun startNativeRestore(archive: Uri, password: CharArray? = null,
                                   mode: NativeRestoreMode = NativeRestoreMode.ADD_MISSING): TaskSnapshot {
        onProcessStart()
        return restoreTasks.start(archive, password, mode)
    }
    suspend fun getNativeRestoreProgress(taskId: String): NativeRestoreProgress {
        onProcessStart()
        return restoreTasks.progress(taskId)
    }
    fun observeNativeRestoreProgress() = restoreTasks.observe()
    suspend fun restoreNativeBackup(archive: File, password: CharArray? = null,
                                    mode: NativeRestoreMode = NativeRestoreMode.ADD_MISSING): NativeRestoreProgress =
        restoreTasks.await(startNativeRestore(archive, password, mode).id)
    suspend fun restoreNativeBackup(archive: Uri, password: CharArray? = null,
                                    mode: NativeRestoreMode = NativeRestoreMode.ADD_MISSING): NativeRestoreProgress =
        restoreTasks.await(startNativeRestore(archive, password, mode).id)
    suspend fun getBackupProgress(taskId: String): BackupTaskProgress {
        onProcessStart()
        return backupTasks.progress(taskId)
    }
    fun observeBackupProgress() = backupTasks.observe()
    suspend fun exportBackup(destZip: File, options: BackupOptions, password: CharArray? = null, overwrite: Boolean = false): File {
        val task = startBackup(destZip, options, password, overwrite)
        return backupTasks.await(task.id)
    }
    /** URI writes use wt to replace the user-authorized target; failures may leave partial bytes and are not atomic or replayed. */
    suspend fun exportBackup(destination: Uri, options: BackupOptions = BackupOptions(), password: CharArray? = null): Uri {
        val task = startBackup(destination, options, password)
        return backupTasks.awaitDocument(task.id)
    }
    /** Cancel data transactions before the host waits for the Room STOPPING transaction. */
    fun signalDataTaskHostInterruption(reason: TaskTerminalReason) {
        conversation.signalHostInterruption(reason)
        memory.signalHostInterruption(reason)
        sandboxTasks.signalHostInterruption(reason)
        copyTasks.signalHostInterruption(reason)
        exportTasks.signalHostInterruption(reason)
        speechTasks.signalHostInterruption(reason)
        voiceDesignTasks.signalHostInterruption(reason)
        speechPlayback.signalHostInterruption(reason)
        geminiCacheTasks.signalHostInterruption(reason)
        backupTasks.signalHostInterruption(reason)
        restoreTasks.signalHostInterruption(reason)
        importTasks.signalHostInterruption(reason)
    }
    fun signalBackupHostInterruption(reason: TaskTerminalReason) = signalDataTaskHostInterruption(reason)

    private suspend fun <T> writeData(block: suspend () -> T): T {
        onProcessStart()
        return dataGate.write(block)
    }

    // ---- sandbox ----
    suspend fun createSandbox(name: String) = sandbox.create(name)
    suspend fun listSandboxes() = sandbox.list()
    suspend fun getSandboxRuntimeStatus(id: String) = sandbox.runtimeStatus(id)
    suspend fun initializeSandboxRuntime(id: String) = writeData { sandbox.initializeRuntime(id) }
    suspend fun deleteSandbox(id: String) = sandbox.delete(id)
    suspend fun importIntoSandbox(sandboxId: String, source: File, relativeTarget: String): File =
        copyTasks.await(startFileCopy(sandboxId, source, relativeTarget).id)
    suspend fun importIntoSandbox(sandboxId: String, source: Uri, relativeTarget: String): File =
        copyTasks.await(startFileCopy(sandboxId, source, relativeTarget).id)
    suspend fun startFileCopy(sandboxId: String, source: File, relativeTarget: String): TaskSnapshot {
        onProcessStart()
        return copyTasks.start(sandboxId, source, relativeTarget)
    }
    suspend fun startFileCopy(sandboxId: String, source: Uri, relativeTarget: String): TaskSnapshot {
        onProcessStart()
        return copyTasks.start(sandboxId, source, relativeTarget)
    }
    suspend fun startCopyAttachmentToSandbox(attachmentId: String, sandboxId: String, targetPath: String): TaskSnapshot {
        onProcessStart()
        return copyTasks.start(sandboxId, chatAttachments.copySource(attachmentId), targetPath)
    }
    suspend fun startCopyAssistantWorkspaceFileToSandbox(assistantId: String, workspacePath: String,
                                                        sandboxId: String, targetPath: String): TaskSnapshot {
        onProcessStart()
        return copyTasks.startWorkspaceText(sandboxId, workspace.read(assistantId, workspacePath).content, targetPath)
    }
    suspend fun startCopyAssistantWorkspaceAssetToSandbox(assistantId: String, workspacePath: String,
                                                         sandboxId: String, targetPath: String): TaskSnapshot {
        onProcessStart()
        val asset = workspace.asset(assistantId, workspacePath)
        return startCopyAttachmentToSandbox(asset.attachment.id, sandboxId, targetPath)
    }
    suspend fun startCopyAssistantSkillFileToSandbox(assistantId: String, directory: String, path: String,
                                                    sandboxId: String, targetPath: String): TaskSnapshot {
        onProcessStart()
        val file = skills.read(assistantId, directory, path)
        return if (file.content != null) copyTasks.startWorkspaceText(sandboxId, file.content!!, targetPath)
            else startCopyAttachmentToSandbox(file.attachment!!.id, sandboxId, targetPath)
    }
    /** Copies a coherent skill snapshot using existing FILE_COPY tasks; never runs or mounts it. */
    suspend fun copyAssistantSkillToSandbox(assistantId: String, directory: String, sandboxId: String,
                                          targetDirectory: String? = null): SkillSandboxCopyResult {
        onProcessStart()
        return skills.copy(assistantId, directory, sandboxId, targetDirectory)
    }
    suspend fun startCopyBetweenSandboxes(sourceSandboxId: String, sourcePath: String, targetSandboxId: String,
                                         targetPath: String): TaskSnapshot {
        onProcessStart()
        sandbox.requireSandbox(sourceSandboxId)
        val source = withContext(Dispatchers.IO) { sandbox.resolveInSandbox(sourceSandboxId, sourcePath) }
        return copyTasks.start(targetSandboxId, source, targetPath)
    }
    suspend fun exportSandboxTextToAssistantWorkspace(sandboxId: String, sourcePath: String, assistantId: String,
                                                      workspacePath: String, expectedContent: String? = null): AssistantWorkspaceFile = writeData {
        workspace.write(assistantId, workspacePath, sandbox.readWorkspaceText(sandboxId, sourcePath), expectedContent)
    }
    suspend fun exportSandboxFileToChatAttachment(sandboxId: String, sourcePath: String, chatId: String,
                                                 filename: String = sourcePath.substringAfterLast('/'), mimeType: String = "application/octet-stream"): AttachmentRef = writeData {
        sandbox.withExportStream(sandboxId, sourcePath) { input -> chatAttachments.import(chatId, filename, mimeType) { input } }
    }
    suspend fun exportSandboxFileToAssistantWorkspace(sandboxId: String, sourcePath: String, assistantId: String, workspacePath: String,
                                                      mimeType: String = "application/octet-stream", expectedAttachmentId: String? = null): AssistantWorkspaceAsset = writeData {
        if (content.getAssistant(assistantId) == null) throw StError.NotFound("assistant configuration")
        AssistantWorkspaceStore.normalize(workspacePath)
        lateinit var savedAsset: AssistantWorkspaceAsset
        sandbox.withExportStream(sandboxId, sourcePath) { input ->
            chatAttachments.importAsset(workspacePath.substringAfterLast('/'), mimeType, { input }) { ref ->
                savedAsset = workspace.linkAsset(assistantId, workspacePath, ref.id, expectedAttachmentId)
            }
        }
        savedAsset
    }
    suspend fun startExportSandboxTextToAssistantWorkspace(sandboxId: String, sourcePath: String, assistantId: String,
                                                           workspacePath: String, expectedContent: String? = null): TaskSnapshot {
        onProcessStart()
        return exportTasks.startText(sandboxId, sourcePath, assistantId, workspacePath, expectedContent)
    }
    suspend fun startExportSandboxFileToChatAttachment(sandboxId: String, sourcePath: String, chatId: String,
                                                       filename: String = sourcePath.substringAfterLast('/'),
                                                       mimeType: String = "application/octet-stream"): TaskSnapshot {
        onProcessStart()
        return exportTasks.startAttachment(sandboxId, sourcePath, chatId, filename, mimeType)
    }
    suspend fun startExportSandboxFileToAssistantWorkspace(sandboxId: String, sourcePath: String, assistantId: String,
                                                           workspacePath: String, mimeType: String = "application/octet-stream",
                                                           expectedAttachmentId: String? = null): TaskSnapshot {
        onProcessStart()
        return exportTasks.startAsset(sandboxId, sourcePath, assistantId, workspacePath, mimeType, expectedAttachmentId)
    }
    /** Writes to a user-authorized content document, replacing the chosen destination bytes; failure may leave a partial document. */
    suspend fun startExportSandboxFileToDocument(sandboxId: String, sourcePath: String, destination: Uri): TaskSnapshot {
        onProcessStart()
        return exportTasks.startDocument(sandboxId, sourcePath, destination)
    }
    suspend fun getSandboxExportProgress(taskId: String): SandboxExportProgress {
        onProcessStart()
        return exportTasks.progress(taskId)
    }
    fun observeSandboxExportProgress() = exportTasks.observe()
    suspend fun getFileCopyProgress(taskId: String): FileCopyProgress { onProcessStart(); return copyTasks.progress(taskId) }
    fun observeFileCopyProgress() = copyTasks.observe()
    suspend fun sandboxListDir(sandboxId: String, path: String) = sandbox.listDir(sandboxId, path)
    suspend fun listWorkspaceFiles(sandboxId: String, path: String): List<WorkspaceFileEntry> =
        sandbox.workspaceEntries(sandboxId, path)
    suspend fun sandboxRead(sandboxId: String, path: String) = sandbox.readFile(sandboxId, path)
    suspend fun sandboxWrite(sandboxId: String, taskId: String, path: String, content: String) {
        onProcessStart()
        val args = kotlinx.serialization.json.buildJsonObject {
            put("path", kotlinx.serialization.json.JsonPrimitive(path)); put("content", kotlinx.serialization.json.JsonPrimitive(content))
        }.toString()
        val task = sandboxTasks.start(sandboxId, "write_file", args, requestedId = taskId)
        sandboxTasks.await(task.id)
        val terminal = getTask(task.id)
        if (terminal.status != TaskStatus.SUCCEEDED) throw StError.Sandbox(terminal.errorMessage ?: "file task did not complete")
    }
    suspend fun runShell(sandboxId: String, taskId: String, command: String): com.simpletavern.runtime.sandbox.ShellResult {
        onProcessStart()
        val args = kotlinx.serialization.json.buildJsonObject { put("command", kotlinx.serialization.json.JsonPrimitive(command)) }.toString()
        val task = sandboxTasks.start(sandboxId, "shell", args, requestedId = taskId)
        val progress = sandboxTasks.await(task.id)
        val terminal = getTask(task.id)
        val result = Jsonx.decodeOrNull<com.simpletavern.runtime.sandbox.ShellResult>(progress.resultJson)
        val output = progress.shellOutput ?: com.simpletavern.runtime.sandbox.ShellOutput()
        if (result == null && terminal.status !in setOf(TaskStatus.STOPPED, TaskStatus.INTERRUPTED))
            throw StError.Sandbox(terminal.errorMessage ?: "shell did not execute")
        return (result ?: com.simpletavern.runtime.sandbox.ShellResult(-1, "", "", "", cancelled = true)).copy(
            stdout = output.stdout, stderr = output.stderr,
            combined = output.stdout + (if (output.stderr.isEmpty()) "" else "\n[stderr]\n" + output.stderr) + "\n[exit]=${result?.exitCode ?: -1}",
            stdoutBytes = output.stdoutBytes, stderrBytes = output.stderrBytes,
            stdoutTruncated = output.stdoutTruncated, stderrTruncated = output.stderrTruncated)
    }

    suspend fun startSandboxTask(sandboxId: String, toolName: String, argumentsJson: String, chatId: String? = null): TaskSnapshot {
        onProcessStart()
        return sandboxTasks.start(sandboxId, toolName, argumentsJson, chatId)
    }
    suspend fun startShell(sandboxId: String, command: String, timeoutSec: Long = 300, chatId: String? = null) =
        startSandboxTask(sandboxId, "shell", kotlinx.serialization.json.buildJsonObject {
            put("command", kotlinx.serialization.json.JsonPrimitive(command))
            put("timeoutSec", kotlinx.serialization.json.JsonPrimitive(timeoutSec))
        }.toString(), chatId)
    suspend fun getSandboxTaskProgress(taskId: String): com.simpletavern.core.tools.SandboxTaskProgress {
        onProcessStart()
        return sandboxTasks.progress(taskId)
    }

    // ---- approvals ----
    fun approvalPolicy(): StateFlow<ApprovalPolicy> = tools.policy()
    fun updateApprovalPolicy(policy: ApprovalPolicy) = tools.updatePolicy(policy)
    suspend fun pendingApprovals(sessionId: String) = approvals.pendingFifo(sessionId)
    suspend fun pendingApprovalCount() = approvals.pendingCount()
    fun observePendingApprovals(sessionId: String) = approvals.observePending(sessionId)
    suspend fun getUserQuestion(requestId: String): UserQuestionRequest {
        onProcessStart()
        return tools.userQuestion(requestId)
    }
    suspend fun submitUserAnswers(requestId: String, answers: Map<String, UserQuestionAnswer>) =
        writeData { tools.submitUserAnswers(requestId, answers) }
    suspend fun approvalPremiseManifest(approvalId: String, offset: Int = 0, limit: Int = 100): String =
        tools.approvalPremiseManifest(approvalId, offset, limit)
    suspend fun approvalPremiseChunk(approvalId: String, entry: Int, offset: Long = 0, limit: Int = 65_536) =
        tools.approvalPremiseChunk(approvalId, entry, offset, limit)
    suspend fun approve(approvalId: String) = writeData { tools.approve(approvalId) }
    suspend fun reject(approvalId: String) = writeData { tools.reject(approvalId) }

    // ---- tasks ----
    suspend fun getTask(id: String) = tasks.get(id) ?: throw StError.NotFound(id)
    suspend fun recentTasks(limit: Int = 100) = tasks.recent(limit)
    fun observeActiveTasks() = tasks.observeNonTerminal()

    /** The schedule and its flags come from the same task row. Do not poll or rebuild it on navigation. */
    fun observeGroupRounds(): Flow<Map<String, GroupGenerationProgress>> =
        db.tasks().observeRunningOrPending().map { rows ->
            buildMap {
                for (row in rows) {
                    if (row.kind != TaskKind.GROUP_GENERATION.name || row.chatId == null) continue
                    val schedule = Jsonx.decodeOrNull<GroupGenerationProgress>(row.payloadJson) ?: continue
                    if (schedule.taskId == row.id && schedule.chatId == row.chatId) put(schedule.chatId, schedule)
                }
            }
        }.distinctUntilChanged().flowOn(Dispatchers.Default)
    fun observeForegroundHost() = taskHost.observeState()
    fun taskNotificationsEnabled() = taskHost.notificationsEnabled()
    suspend fun fileChangesForTask(taskId: String) = fileChanges.forTask(taskId)
    suspend fun fileChangesForSandbox(sandboxId: String, limit: Int = 200): List<FileChangeRecord> {
        require(limit in 1..2000)
        return fileChanges.forSandbox(sandboxId, limit)
    }

    suspend fun fileChangesPage(sandboxId: String, cursor: FileChangeCursor? = null, limit: Int = 100,
                                throughSequence: Long? = null): FileChangePage {
        onProcessStart()
        return fileChanges.page(sandboxId, cursor, limit, throughSequence)
    }

    suspend fun onProcessStart() {
        initialization.await()
    }

    companion object {
        @Volatile private var instance: SimpleTavernCore? = null

        fun get(context: Context): SimpleTavernCore {
            return instance ?: synchronized(this) {
                instance ?: buildInstance(context.applicationContext).also { instance = it }
            }
        }

        /** Compatibility alias: all workers and foreground stop actions must share process ownership. */
        fun create(context: Context): SimpleTavernCore = get(context)

        private fun buildInstance(context: Context): SimpleTavernCore {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val db = AppDatabase.get(context)
            val paths = StoragePaths(context)
            val dataGate = DataOperationGate()
            val chatRepo = ChatRepository(db)
            val contentRepo = ContentRepository(db)
            val memoryStore = MemoryStore(db)
            val taskHost = ForegroundTaskHost(context, scope)
            val taskStore = TaskStore(db, taskHost, dataGate)
            val approvalStore = ApprovalStore(db)
            val fileChangeStore = FileChangeStore(db)
            val sandboxStore = SandboxStore(db)
            val importStore = ImportStore(db)
            val attachmentStore = AttachmentStore(db, paths)
            val usageStore = UsageStore(db)
            val searchUsage = SearchUsageStore(db, dataGate)
            val speechUsage = SpeechUsageStore(db, dataGate)
            val credentialStore = CredentialStore(context)
            val providerOAuth = ProviderOAuthService(contentRepo,
                CopilotAuthService(contentRepo, credentialStore, dataGate), CodexAuthService(contentRepo, credentialStore, dataGate),
                VertexAuthService(contentRepo, credentialStore, dataGate, chatRepo),
                SubscriptionAuthService(contentRepo, credentialStore, dataGate))
            val providerResolver = ProviderResolver(contentRepo, credentialStore, providerOAuth)
            val geminiCachePrices = GeminiCachePriceStore(db)
            val geminiCacheTasks = GeminiCacheTaskService(chatRepo, providerResolver, taskStore, dataGate, scope, geminiCachePrices,
                MessageAttachmentReader(attachmentStore, paths), credentials = credentialStore)
            val llm = LlmClient(prepareGeminiCache = geminiCacheTasks::prepareUse)
            val sandboxMgr = SandboxManager(paths, sandboxStore, fileChangeStore, taskStore, dataGate,
                com.simpletavern.runtime.sandbox.SandboxRuntime(context))
            val tools = ToolRuntime(sandboxMgr, approvalStore, tasks = taskStore)
            val sandboxTasks = SandboxTaskService(taskStore, sandboxMgr, tools, chatRepo, fileChangeStore, scope)
            val searchResolver = WebSearchResolver(db, credentialStore, WebSearchService(searchUsage), geminiCacheTasks::searchMode)
            val chatAttachments = ChatAttachmentService(attachmentStore, chatRepo, paths, context.applicationContext.contentResolver)
            val speech = SpeechResolver(db, credentialStore, SpeechService(speechUsage), SpeechPreprocessor(llm, usageStore, dataGate),
                providerResolver::resolvePreprocessing) { id ->
                val row = attachmentStore.get(id) ?: throw StError.NotFound("managed speech reference")
                com.simpletavern.core.tools.LocalSpeechReference(chatAttachments.copySource(id), row.filename,
                    AttachmentMimeTypes.normalize(row.mimeType))
            }
            val speechCache = SpeechCacheService(db, paths, taskStore)
            val speechTasks = SpeechTaskService(speech, speechCache, taskStore, dataGate, scope)
            val voiceDesignTasks = SpeechVoiceDesignTaskService(speech, db, paths, taskStore, dataGate, scope, chatAttachments)
            val speechPlayback = SpeechPlaybackService(DeviceAudioOutput(context.applicationContext), speech, speechTasks,
                speechCache, taskStore, contentRepo, chatRepo, dataGate, chatAttachments, scope)
            val nativeBackup = NativeBackupService(db, paths, taskStore, dataGate, credentialStore)
            val backupTasks = BackupTaskService(taskStore, nativeBackup, scope, paths, context.applicationContext.contentResolver)
            val nativeRestore = NativeRestoreService(db, paths, taskStore, dataGate, credentialStore)
            val restoreInputs = SourceArchiveInputs(paths, taskStore, dataGate, context.applicationContext.contentResolver,
                scope, ownerKind = TaskKind.RESTORE, root = File(paths.backups, "restore_inputs"),
                maxBytes = NativeBackupService.MAX_BYTES + 512L * 1024 * 1024)
            val restoreTasks = RestoreTaskService(taskStore, nativeRestore, scope, restoreInputs)
            val memory = MemoryService(memoryStore, chatRepo, taskStore, llm, usageStore, scope,
                { providerResolver.resolve(it, useSelectedCache = false) }, contentRepo, { providerResolver.resolveMaintenance(it) })
            val contextBuilder = ContextBuilder(chatRepo, contentRepo, memory)
            val attachmentReader = MessageAttachmentReader(attachmentStore, paths)
            val workspace = AssistantWorkspaceService(AssistantWorkspaceStore(db), contentRepo, chatRepo, attachmentStore)
            val mcp = AssistantMcpService(contentRepo, credentialStore, dataGate, sandboxMgr)
            val mcpPromptApplications = McpPromptApplicationService(contentRepo, chatRepo, attachmentStore, paths, taskStore, dataGate)
            val skillInputRoot = File(context.applicationContext.cacheDir, "skill_inputs").apply { mkdirs() }
            val skillInputs = SourceArchiveInputs(paths, taskStore, dataGate, context.applicationContext.contentResolver,
                scope, root = skillInputRoot, maxBytes = AssistantSkillInstaller.MAX_ARCHIVE_BYTES)
            val copyInputs = SourceArchiveInputs(paths, taskStore, dataGate, context.applicationContext.contentResolver,
                scope, TaskKind.FILE_COPY, paths.copyInputs)
            val copyTasks = FileCopyTaskService(paths, taskStore, fileChangeStore, sandboxMgr, copyInputs, dataGate, scope)
            val exportTasks = SandboxExportTaskService(taskStore, sandboxMgr, workspace, chatAttachments, contentRepo, chatRepo, scope, context.applicationContext.contentResolver)
            val skills = AssistantSkillService(contentRepo, attachmentStore, dataGate,
                AssistantSkillInstaller(contentRepo, attachmentStore, dataGate, paths, skillInputs, skillInputRoot),
                sandboxMgr, copyTasks, chatAttachments)
            val deviceTools = AssistantDeviceTools(context.applicationContext)
            val assistantSpeech = AssistantSpeechService(contentRepo, chatRepo, speechPlayback, dataGate)
            val assistants = AssistantService(contentRepo, chatRepo, memory, contextBuilder, providerResolver, dataGate, workspace, mcp, skills, context.applicationContext, deviceTools, assistantSpeech)
            val conversationReferences = AssistantConversationService(contentRepo, chatRepo)
            val characterTools = CharacterTools(contentRepo, chatRepo, dataGate, context.applicationContext, deviceTools, assistantSpeech)
            val sourceTools: suspend (ChatSession, String?, Boolean) -> com.simpletavern.core.tools.AssistantToolSession? =
                { session, member, offline ->
                    val actorId = member ?: session.characterId
                    val character = contentRepo.getCharacter(actorId)
                    // The tools a character turned on itself, on top of any an import brought along.
                    val own = if (character != null && session.overrides.assistant == null) characterTools.prepare(session, actorId, member) else null
                    val actor = character?.takeIf { it.sourceNamespace == session.sourceNamespace }
                    val config = actor?.let { contentRepo.sourceAssistant(it) }
                    val pool = config?.let { contentRepo.assistantMemoryPool(it) }?.takeIf { it.enabled }
                    val imported = config?.let { config ->
                        val memoryTools = pool?.let { AssistantMemoryTools(contentRepo, dataGate, it, allowWrite = true, allowDelete = true) }
                        val referencesEnabled = conversationReferences.enabled(config)
                        val localTools = AssistantLocalTools(contentRepo, dataGate, config, context.applicationContext, deviceTools, assistantSpeech, session.id)
                        val skillTools = skills.tools(config, session.sandboxId)
                        val remoteTools = mcp.prepare(config, offline)
                        val categories = memoryTools?.categories.orEmpty() + localTools.categories + skillTools.categories + remoteTools.categories +
                            (if (referencesEnabled) conversationReferences.categories else emptyMap())
                        if (categories.isEmpty()) { remoteTools.close(); null } else com.simpletavern.core.tools.AssistantToolSession(
                            UUID.randomUUID().toString(),
                            JsonArray(memoryTools?.definitions.orEmpty() + localTools.definitions + skillTools.definitions + remoteTools.definitions +
                                (if (referencesEnabled) conversationReferences.definitions else emptyList())),
                            categories, beforeCall = {
                                val current = chatRepo.getSession(session.id) ?: throw StError.NotFound("chat")
                                if (current.sourceNamespace != session.sourceNamespace || current.overrides.assistant != null || current.sandboxId != session.sandboxId ||
                                    (member == null && current.characterId != actorId) ||
                                    (member != null && (!current.isGroup || actorId !in current.memberIds)))
                                    throw StError.Conflict("source tool chat role changed")
                            }, remoteSchemaTools = remoteTools.categories.keys, forceApprovalTools = remoteTools.forceApprovalTools + localTools.forceApprovalTools,
                            beforeUserQuestion = localTools.beforeUserQuestion,
                            onClose = remoteTools::close, categoryResolver = { name, args -> memoryTools?.category(name, args) ?: localTools.category(name, args) ?: skillTools.category(name, args) }) { name, args ->
                            if (name in memoryTools?.categories.orEmpty()) memoryTools!!.dispatch(name, args)
                            else if (name in localTools.categories) localTools.dispatch(name, args)
                            else if (name in skillTools.categories) skillTools.dispatch(name, args)
                            else if (name in remoteTools.categories) remoteTools.dispatch(name, args)
                            else dataGate.write { conversationReferences.dispatch(config, name, args) }
                        }
                    }
                    if (imported != null && own != null) imported + own else imported ?: own
                }
            val conversation = ConversationService(
                chatRepo, contentRepo, memory, contextBuilder, llm, tools, taskStore, usageStore, scope,
                resolveSearch = { chat, member, provider, options ->
                    dataGate.write { searchResolver.forGeneration(chat, provider, options, member) }
                },
                validateSearch = { chat, provider, members, options ->
                    searchResolver.validateRoutes(chat, provider, members, options, providerResolver)
                },
                prepareAttachments = attachmentReader::prepare,
                saveToolResult = chatAttachments::saveToolResult,
                saveGeneratedMedia = chatAttachments::saveGeneratedMedia,
                applyExplicitModes = { session, member, provider -> dataGate.write { providerResolver.applyExplicitModes(session, member, provider) } },
                prepareAssistant = { session, provider, throughOrder -> assistants.prepare(session, provider, throughOrder) },
                prepareSourceTools = { session, member -> sourceTools(session, member, false) },
            ) { session, member -> providerResolver.resolve(session, member) }
            val importer = ImportService(paths, chatRepo, contentRepo, memoryStore, importStore, attachmentStore, dataGate)
            val sourceInputs = SourceArchiveInputs(paths, taskStore, dataGate, context.applicationContext.contentResolver, scope)
            val importTasks = ImportTaskService(taskStore, importer, scope, sourceInputs, dataGate, context.applicationContext.cacheDir)
            val core = SimpleTavernCore(
                db, paths, chatRepo, contentRepo, memoryStore, memory, contextBuilder,
                conversation, importer, sandboxMgr, tools, taskStore, approvalStore, fileChangeStore, scope,
                taskHost, sandboxTasks, credentialStore, providerResolver, dataGate, nativeBackup, backupTasks, restoreTasks, importTasks, copyTasks, exportTasks, usageStore, searchResolver, searchUsage, speechUsage, speech, speechTasks, speechCache, geminiCacheTasks, geminiCachePrices, chatAttachments, assistants, providerOAuth, workspace, mcp, skills, deviceTools, speechPlayback, mcpPromptApplications,
                AssistantSkillExporter(contentRepo, chatAttachments, dataGate, context.applicationContext.cacheDir, context.applicationContext.contentResolver),
                voiceDesignTasks, sourceTools,
            )
            core.initialization = scope.async(start = CoroutineStart.LAZY) {
                withContext(Dispatchers.IO) { ModelCatalog.load(context.applicationContext.cacheDir) }
                sandboxMgr.clearAbandonedPremises()
                nativeBackup.clearInterruptedStaging()
                backupTasks.onProcessStart()
                NativeRestoreInspectionService(db, paths, taskStore, dataGate, credentialStore).clearInterruptedStaging()
                nativeRestore.recoverInterrupted()
                speechCache.recover()
                voiceDesignTasks.onProcessStart()
                geminiCacheTasks.onProcessStart()
                searchUsage.interruptPending()
                speechUsage.interruptPending()
                usageStore.interruptPendingTokenRequests()
                importer.onProcessStart()
                dataGate.write { memoryStore.settleLegacyMemories() }
                importTasks.onProcessStart()
                copyTasks.onProcessStart()
                memory.markSummariesInterruptedOnProcessStart()
                memory.markStateMaintenanceInterruptedOnProcessStart()
                conversation.markInterruptedOnProcessStart()
            }
            core.initialization.start()
            return core
        }

    }
}
