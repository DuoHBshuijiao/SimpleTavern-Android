package com.simpletavern.app.stage.session

import com.simpletavern.app.stage.ledger.Ledger
import androidx.lifecycle.viewmodel.compose.viewModel
import com.simpletavern.app.stage.pages.AccountBackend
import com.simpletavern.app.stage.pages.AccountKind
import com.simpletavern.app.stage.pages.AccountSessions
import com.simpletavern.app.stage.pages.accountLabel
import com.simpletavern.core.api.ProviderOAuthStatus
import com.simpletavern.app.stage.pages.DefaultConnectionPage
import com.simpletavern.app.stage.pages.SessionFastRow
import com.simpletavern.app.stage.pages.QueryField
import com.simpletavern.core.api.DefaultConnection
import com.simpletavern.core.api.PromptCacheChoice
import com.simpletavern.core.api.PromptCacheEditor
import com.simpletavern.app.stage.ledger.LedgerButton
import com.simpletavern.app.stage.ledger.LedgerButtons
import com.simpletavern.app.stage.ledger.LedgerNote
import com.simpletavern.app.stage.ledger.LedgerRow
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import com.simpletavern.core.api.ProviderCatalogEntry
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.data.CredentialStore
import com.simpletavern.core.llm.ProviderHttpOptions
import com.simpletavern.core.model.AwsBedrockCredentials
import com.simpletavern.core.model.ModelPreset
import com.simpletavern.core.model.ProviderModelPage
import com.simpletavern.core.model.StError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/**
 * Which model a session plays on, and how hard it thinks (the desktop's chat model control, T-824): a preset
 * (connection and key) and one of its models, written on the session as its preset and its `model` /
 * `reasoning_effort` parameters. [effort] null leaves thinking to the preset.
 */
data class ModelChoice(val presetId: String?, val model: String?, val effort: String?)

/** A preset as the panel lists it. Its key is read only when its editor opens. */
class PresetInfo(
    val id: String,
    val name: String,
    /** Null when the preset leaves it to its imported type. */
    val protocol: String?,
    val baseUrl: String,
    /** Its models, the main one first. */
    val models: List<String>,
    val credentialId: String,
    val updatedAt: String,
    val imported: Boolean,
    val config: JSONObject,
) {
    /** Signs in with a Google service account (Vertex AI) rather than an API key. */
    val vertex: Boolean get() = config.text("providerId") == VERTEX
    internal val account = AccountKind.of(config)
    val bedrock: Boolean get() = config.text("providerId") == BEDROCK || protocol == CONVERSE ||
        BedrockSettings.regionFromBase(baseUrl) != null
    val sigV4: Boolean get() = config.text("authStyle").trim().replace('-', '_').equals("aws_sigv4", ignoreCase = true)
}

/** The backend's provider id for Vertex AI presets. */
const val VERTEX = "google-vertex"
private const val BEDROCK = "amazon-bedrock"
private const val CONVERSE = "bedrock_converse"

/** Only the public region, authentication style and the core's credential reference enter preset JSON. */
class BedrockSettings(val region: String, val sigV4: Boolean, val replacement: AwsBedrockCredentials? = null) {
    companion object {
        private val regionPattern = Regex("[a-z]{2}(?:-[a-z0-9]+)+-[0-9]+")
        private val endpointPattern = Regex("https://bedrock-runtime\\.(${regionPattern.pattern})\\.amazonaws\\.com(?:\\.cn)?/?")
        fun regionFromBase(base: String): String? = endpointPattern.matchEntire(base)?.groupValues?.get(1)
    }

    fun configure(config: JSONObject) {
        val region = region.trim().lowercase()
        if (!regionPattern.matches(region)) throw StError.Validation("请输入有效的 AWS 区域，例如 us-east-1")
        val suffix = if (region.startsWith("cn-")) "amazonaws.com.cn" else "amazonaws.com"
        config.put("providerId", BEDROCK)
        config.put("providerParams", (config.optJSONObject("providerParams") ?: JSONObject()).put("region", region))
        config.put("baseUrl", "https://bedrock-runtime.$region.$suffix")
        config.put("authStyle", if (sigV4) "aws_sigv4" else "bearer")
        config.put("protocolVariant", if (config.text("protocol") == CONVERSE) "bedrock_converse" else "bedrock")
    }

    suspend fun credential(core: SimpleTavernCore, config: JSONObject, id: String, key: String): String {
        if (sigV4 && replacement != null) {
            replacement.validate()
            return core.setBedrockAwsCredentials(id, replacement.accessKeyId, replacement.secretAccessKey, replacement.sessionToken)
        }
        if (!sigV4 && key.isNotBlank()) {
            core.setProviderCredential(id, key.trim())
            return id
        }
        val existing = ModelSettings.credentialOf(id, config)
        if (existing.startsWith(CredentialStore.AWS_PREFIX) != sigV4 || !core.hasProviderCredential(existing)) {
            throw StError.Validation(if (sigV4) "请填写 AWS 访问密钥 ID 和秘密访问密钥" else "请填写 Bedrock API Key")
        }
        return existing
    }
}

object ModelSettings {
    /** Thinking depths as the desktop offers them; null is the preset's own. */
    val EFFORTS = listOf(null to "按预设", "none" to "关闭", "minimal" to "极低", "low" to "低", "medium" to "中", "high" to "高", "xhigh" to "极高", "max" to "上限")

    fun effortLabel(e: String?) = EFFORTS.firstOrNull { it.first == e }?.second ?: e.orEmpty()

    val PROTOCOLS = listOf(
        Triple("openai_compatible_chat", "OpenAI 兼容", "https://api.deepseek.com"),
        Triple("anthropic_messages", "Anthropic", "https://api.anthropic.com"),
        Triple("gemini_generate_content", "Gemini", "https://generativelanguage.googleapis.com"),
        Triple("openai_responses", "OpenAI Responses", "https://api.openai.com"),
    )

    suspend fun presets(core: SimpleTavernCore): List<PresetInfo> = withContext(Dispatchers.IO) {
        core.listPresets().mapNotNull { p ->
            val c = runCatching { JSONObject(p.configJson) }.getOrDefault(JSONObject())
            // Speech presets cannot write text.
            if (c.text("presetKind").lowercase() in setOf("tts", "minimax")) return@mapNotNull null
            val main = c.text("model").ifBlank { c.optJSONObject("selectedModel")?.text("modelId").orEmpty() }.ifBlank { c.text("defaultModel") }
            val more = listOf("models", "modelCandidates").flatMap { key ->
                val a = c.optJSONArray(key) ?: return@flatMap emptyList()
                (0 until a.length()).mapNotNull { i -> (a.optJSONObject(i)?.text("modelId") ?: if (a.isNull(i)) "" else a.optString(i)).takeIf { it.isNotBlank() } }
            }
            val models = (listOf(main) + more).filter { it.isNotBlank() }.distinct()
            PresetInfo(
                id = p.id,
                name = p.name.ifBlank { main.ifBlank { "未命名预设" } },
                protocol = c.text("protocol").ifBlank { null },
                baseUrl = c.text("baseUrl"),
                models = models,
                credentialId = credentialOf(p.id, c),
                updatedAt = p.updatedAt,
                imported = p.sourceNamespace != null,
                config = c,
            )
        }
    }

    /** Same key slot the core resolves: an explicit credential, the source provider's, else the preset's own id. */
    fun credentialOf(id: String, c: JSONObject): String = c.text("credentialId").ifBlank { c.text("sourceProviderId") }.ifBlank { id }

    suspend fun choiceOf(core: SimpleTavernCore, chatId: String): ModelChoice = withContext(Dispatchers.IO) {
        val chat = core.getChat(chatId)
        val p = runCatching { JSONObject(chat.overrides.paramsJson ?: "{}") }.getOrDefault(JSONObject())
        ModelChoice(chat.overrides.presetId, p.text("model").ifBlank { null },
            p.text("reasoning_effort").ifBlank { p.text("reasoningEffort") }.ifBlank { null })
    }

    /** Puts session [chatId] on [choice]. Its time of last play is kept: choosing a model is not playing. */
    suspend fun apply(core: SimpleTavernCore, chatId: String, choice: ModelChoice) = withContext(Dispatchers.IO) {
        core.selectSessionModel(chatId, choice.presetId, choice.model, choice.effort)
    }

    suspend fun hasDefaultConnection(core: SimpleTavernCore): Boolean = core.defaultConnection().usable

    /** The key stored for [p], shown in its editor. */
    suspend fun keyOf(core: SimpleTavernCore, p: PresetInfo): String =
        if (p.account != null) "" else withContext(Dispatchers.IO) {
            runCatching { core.getProviderCredential(p.credentialId) }.getOrNull().orEmpty()
        }

    class Draft(
        val id: String?,
        val name: String,
        val protocol: String?,
        val baseUrl: String,
        val models: List<String>,
        val key: String,
        /** A Vertex AI preset: no key or address of its own (the service account and [location] give them). */
        val vertex: Boolean = false,
        /** Send earlier replies' reasoning back (feature M10); null leaves the preset as it is. */
        val replayReasoning: Boolean? = null,
        /** Extra request headers, a `name: value` a line (feature M08); null leaves the preset as it is. */
        val headers: String? = null,
        val bedrock: BedrockSettings? = null,
        val maxTokenField: String? = null,
        val expectedUpdatedAt: String? = null,
        val clearKey: Boolean = false,
        val modelsChanged: Boolean = true,
        val promptCache: PromptCacheChoice? = null,
    )

    fun parseHeaders(text: String) = AdvancedConnection.parseHeaders(text)

    fun headersText(config: JSONObject?) = AdvancedConnection.headersText(config)

    internal fun changedEndpoint(old: JSONObject, address: String, protocol: String?): Boolean {
        val before = old.text("protocol").ifBlank { "auto" }
        return address.trim().trimEnd('/') != old.text("baseUrl").trim().trimEnd('/') ||
            (protocol != null && !protocol.ifBlank { "auto" }.equals(before, ignoreCase = true))
    }

    /** Saves [d] (the connection fields only; other configuration a preset carries is kept); returns its id. */
    suspend fun save(core: SimpleTavernCore, d: Draft): String = withContext(Dispatchers.IO) {
        val models = d.models.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        // A new SigV4 connection can read its directory before the user knows any model ID.
        val directoryOnly = d.id == null && d.bedrock?.sigV4 == true && models.isEmpty()
        val missing = listOfNotNull("地址".takeIf { d.baseUrl.isBlank() && !d.vertex && d.bedrock == null }, "模型".takeIf { models.isEmpty() && !directoryOnly },
            "API Key".takeIf { d.id == null && d.key.isBlank() && !d.vertex && d.bedrock == null })
        if (missing.isNotEmpty()) throw StError.Validation("还差" + missing.joinToString("、") + "。")
        val now = Instant.now().toString()
        val old = d.id?.let { core.getPreset(it) }
        if (d.expectedUpdatedAt != null && old?.updatedAt != d.expectedUpdatedAt)
            throw StError.Conflict("预设已在别处修改，请返回列表后重新打开。")
        var config = old?.let { runCatching { JSONObject(it.configJson) }.getOrElse {
            throw StError.Validation("原预设格式无效，已保留原文。")
        } } ?: JSONObject()
        if (AccountKind.of(config) != null) throw StError.Validation("请在账号预设中管理订阅登录。")
        val moved = old != null && !d.vertex && d.bedrock == null && changedEndpoint(config, d.baseUrl, d.protocol)
        val key = d.key.trim()
        if (d.clearKey && key.isNotEmpty()) throw StError.Validation("请先取消移除密钥。")
        if (moved) {
            if (AdvancedConnection.hasProtectedHeaders(config) || !config.isNull("selectedModel") ||
                config.text("providerId") in setOf(VERTEX, BEDROCK, "github-copilot", "openai-codex", "openai-chatgpt", "xai-oauth"))
                throw StError.Validation("预设含有专用配置或凭据，请新建连接后更换服务。")
            if (key.isBlank() && !d.clearKey)
                throw StError.Validation("更改地址或协议后，请重新填写密钥或明确移除密钥。")
            listOf("providerId", "sourceProviderId", "providerParams", "authStyle", "protocolPaths", "protocolVariant",
                "generationPath", "apiVersion", "supportedProtocols", "defaultProtocol").forEach { config.remove(it) }
        }
        if (!d.vertex && d.bedrock == null && (old == null || moved)) {
            val address = runCatching { java.net.URI(d.baseUrl.trim()) }.getOrNull()
            if (address == null || address.scheme !in setOf("http", "https") || address.host.isNullOrBlank() ||
                address.rawUserInfo != null || address.rawQuery != null || address.rawFragment != null ||
                address.port != -1 && address.port !in 1..65535 || address.path?.split('/')?.any { it in setOf(".", "..") } == true)
                throw StError.Validation("请填写完整的 API 地址，不要带登录信息、查询参数或片段。")
        }
        if (key.isNotEmpty() && !d.vertex && d.bedrock?.sigV4 != true) {
            try { ProviderHttpOptions.validateSecret(key) }
            catch (_: StError.Validation) { throw StError.Validation("请检查密钥格式，去除空格和换行。") }
        }
        d.protocol?.let { config.put("protocol", it) }
        // Preserve the exact provider metadata for renamed and imported presets.
        if (old == null || moved) config.put("baseUrl", d.baseUrl.trim().trimEnd('/').ifBlank { "https://aiplatform.googleapis.com" })
        d.replayReasoning?.let { if (it) config.put("replayReasoningContent", true) else config.remove("replayReasoningContent") }
        AdvancedConnection.apply(config, d.headers, d.maxTokenField)
        if (old == null || d.modelsChanged) {
            models.firstOrNull()?.let { config.put("model", it) }
            val byId = config.optJSONArray("models")?.let { saved ->
                (0 until saved.length()).mapNotNull { saved.optJSONObject(it) }.associateBy { it.text("modelId") }
            }.orEmpty()
            config.put("models", JSONArray(models.map { byId[it] ?: it }))
        }
        val id = old?.id ?: UUID.randomUUID().toString().replace("-", "")
        val name = d.name.trim().ifBlank { models.firstOrNull() ?: "AWS Bedrock" }
        if (old != null && !d.vertex && d.bedrock == null) {
            // A visible key pasted into an innocuous-looking header must not end up in public JSON.
            val previous = core.getProviderCredential(credentialOf(old.id, JSONObject(old.configJson)))
            if (!previous.isNullOrBlank() && previous.length >= 6 &&
                (name.contains(previous) || config.toString().contains(previous)))
                throw StError.Validation("请勿将密钥放入名称、地址或请求头。")
        }
        d.bedrock?.configure(config)
        if (d.promptCache != null || moved) {
            val source = PromptCacheEditor.read(config.toString())
            if (source.readOnly) throw StError.Validation("请在原来源管理缓存设置。更换地址时请新建预设。")
            val choice = d.promptCache ?: source.value
            if (d.promptCache != null || choice.mode.isNotEmpty()) {
                val next = PromptCacheEditor.update(config.toString(), choice, models.firstOrNull().orEmpty(), d.vertex)
                if (d.promptCache != null) config = JSONObject(next)
            }
        }
        d.bedrock?.let { config.put("credentialId", it.credential(core, config, id, d.key)) }
        val updated = old?.copy(name = name, configJson = config.toString(), updatedAt = now)
            ?: ModelPreset(id, name, config.toString(), now, now)
        if (!d.vertex && d.bedrock == null && (key.isNotEmpty() || d.clearKey))
            core.savePresetWithCredential(updated, old?.updatedAt, key)
        else core.savePreset(updated, old?.updatedAt)
        id
    }

    /**
     * Puts preset [id] on Vertex AI (feature M14): the service account key file's text [json], whose project it
     * runs in, at [location]. Without [json] (an edit that did not pick a new file) only the region changes.
     */
    suspend fun configureVertex(core: SimpleTavernCore, id: String, json: String?, location: String) = withContext(Dispatchers.IO) {
        val old = core.getPreset(id)
        val config = JSONObject(old.configJson)
        val project = json?.let { JSONObject(it).text("project_id") }
            ?: config.optJSONObject("googleVertex")?.text("projectId").orEmpty()
        if (project.isBlank()) throw StError.Validation("服务账号文件里没有 project_id")
        core.configureGoogleVertexPreset(id, com.simpletavern.core.model.GoogleVertexOptions(project, location.trim().ifBlank { "global" }), old.updatedAt)
        if (json != null) core.setGoogleVertexServiceAccount(id, json)
    }

    /** A copy of [p] (feature M06), named as its copy, with its key; returns the new id. A Vertex copy needs its service account again. */
    suspend fun copy(core: SimpleTavernCore, p: PresetInfo): String = withContext(Dispatchers.IO) {
        val old = core.getPreset(p.id)
        val now = Instant.now().toString()
        val id = UUID.randomUUID().toString().replace("-", "")
        val config = JSONObject(old.configJson)
        if (old.updatedAt != p.updatedAt) throw StError.Conflict("预设已在别处修改，请重新打开。")
        val key = if (AccountKind.of(config) == null && !p.imported && !p.vertex && !p.bedrock) core.getProviderCredential(p.credentialId) else null
        AdvancedConnection.detachReferences(config)
        if (p.bedrock) config.put("credentialId", id)
        val copy = ModelPreset(id, p.name + "（副本）", config.toString(), now, now)
        if (!key.isNullOrBlank()) core.savePresetWithCredential(copy, null, key) else core.savePreset(copy)
        id
    }

    fun readable(e: Throwable): String = (e as? StError)?.message ?: e.message ?: e.javaClass.simpleName
}

internal fun org.json.JSONObject.text(key: String): String = if (isNull(key)) "" else optString(key)

private val bodyColor @Composable get() = Ledger.ink
private val muted @Composable get() = Ledger.muted
private val accent @Composable get() = Ledger.accent
private val sheet @Composable get() = Ledger.paper
private val sans = FontFamily.SansSerif
private enum class EditorExit { List, Panel }

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ModelPanel(
    core: SimpleTavernCore,
    /** The session the panel picks for; null (from the settings page) only manages presets. */
    chatId: String?,
    choice: ModelChoice?,
    onChoice: (ModelChoice) -> Unit,
    onPresets: (List<PresetInfo>) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val sessions: AccountSessions = viewModel()
    val backend = remember(core) { AccountBackend(core) }
    var presets by remember { mutableStateOf<List<PresetInfo>?>(null) }
    var editing by remember { mutableStateOf<PresetInfo?>(null) }
    var creating by remember { mutableStateOf(false) }
    var exit by remember { mutableStateOf<EditorExit?>(null) }
    var line by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var reloads by remember { mutableStateOf(0) }
    var connection by remember { mutableStateOf<DefaultConnection?>(null) }
    var editDefault by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var imported by remember { mutableStateOf(false) }
    var effortOpen by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf("") }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(filter) { if (listState.firstVisibleItemIndex != 0) listState.scrollToItem(0) }
    LaunchedEffect(reloads, chatId, sessions.revision) {
        try {
            imported = chatId != null && core.getChat(chatId).sourceNamespace != null
            presets = ModelSettings.presets(core).also(onPresets)
            if (!imported) connection = core.defaultConnection()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { line = "未能读取连接，请重新打开面板。" to true }
    }
    if (editDefault) {
        DefaultConnectionPage(core) { editDefault = false; reloads++ }
        return
    }
    fun requestExit(destination: EditorExit) {
        if (!picking) {
            if (creating || editing != null) exit = destination else onDismiss()
        }
    }
    BackHandler { requestExit(EditorExit.List) }
    fun pick(c: ModelChoice) {
        if (chatId == null || picking) return
        picking = true
        line = null
        scope.launch {
            try {
                ModelSettings.apply(core, chatId, c)
                onChoice(c)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { line = "未能切换，请检查会话和模型预设。" to true }
            finally { picking = false }
        }
    }

    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = .45f))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { requestExit(EditorExit.Panel) },
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            Modifier
                .statusBarsPadding().widthIn(max = 640.dp).fillMaxWidth()
                .heightIn(max = 720.dp)
                .background(sheet, RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))
                .border(1.dp, Ledger.rule, RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                .navigationBarsPadding()
                .imePadding()
                .padding(top = 18.dp, bottom = 12.dp),
        ) {
            val edit = editing
            if (edit != null || creating) {
                PresetEditor(
                    core, edit, exitRequested = exit != null, line = line,
                    onBack = { requestExit(EditorExit.List) }, onKeep = { exit = null },
                    onDone = { msg ->
                        val dismissPanel = msg == null && exit == EditorExit.Panel
                        editing = null; creating = false; exit = null
                        line = msg?.let { it to false }
                        if (msg != null) reloads++
                        if (dismissPanel) onDismiss()
                    },
                    onLine = { line = it },
                    onAccount = { provider, clean ->
                        if (clean) creating = false
                        sessions.open(backend, provider)
                    },
                )
            } else {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    BasicText(if (chatId == null) "模型预设" else "会话模型", Modifier.weight(1f), style = Ledger.title,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Pill("新建预设", false) { line = null; creating = true }
                    BasicText("完成", style = Ledger.action, modifier = Modifier.clickable(role = Role.Button) { requestExit(EditorExit.Panel) }
                        .padding(horizontal = 12.dp, vertical = 14.dp))
                }
                line?.let { (message, bad) ->
                    BasicText(message, Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp),
                        style = if (bad) Ledger.error else Ledger.note, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
                val local = connection
                val search = presets.orEmpty().sumOf { it.models.size + 1 } + (local?.candidates?.size ?: 0) > 9
                val term = if (search) filter.trim() else ""
                val visible = remember(presets, term) {
                    presets.orEmpty().filter { preset -> preset.name.contains(term, true) || preset.models.any { it.contains(term, true) } }
                }
                val localMatches = remember(local, term, imported) {
                    if (local == null || imported) emptyList()
                    else (listOf(local.model) + local.candidates).filter { it.contains(term, true) }
                }
                if (search) QueryField(filter, "搜索预设或模型", false, { filter = it },
                    Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp))
                LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth().padding(horizontal = 18.dp),
                    state = listState, contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 16.dp)) {
                    if (local != null && !imported && (term.isEmpty() || localMatches.isNotEmpty())) item("default") {
                        val detail = when {
                            !local.configured -> "设置地址、密钥和模型"
                            !local.usable -> "${local.model} · 需要密钥"
                            chatId != null -> "点此编辑 · " + local.baseUrl.substringAfter("://").substringBefore('/')
                            else -> local.model
                        }
                        LedgerRow("默认连接", detail) { line = null; editDefault = true }
                    }
                    if (term.isEmpty()) item("accounts") {
                        LedgerRow("订阅登录", "ChatGPT、Grok、Copilot 与旧版 Codex") { sessions.open(backend) }
                    }
                    if (imported && term.isEmpty()) item("source") {
                        LedgerNote("导入会话使用明确选择的预设，不会自动使用本机默认连接。")
                    }
                    if (chatId != null && !imported && local?.usable == true) {
                        if (localMatches.isNotEmpty()) item("local-models") {
                            ConnectionModels(localMatches, choice?.takeIf { it.presetId == null }?.let { it.model ?: local.model }) { selected ->
                                pick(ModelChoice(null, selected.takeUnless { it == local.model }, choice?.effort))
                            }
                        }
                    }
                    if (presets == null) item("loading") { Small("读取中…") }
                    if (presets?.isEmpty() == true && term.isEmpty()) item("empty") {
                        LedgerNote(if (local?.usable == true && !imported) "还没有模型预设，可继续使用默认连接。"
                            else if (imported) "还没有模型预设。请新建预设后再选择。" else "还没有模型预设。可配置默认连接，或为不同服务新建预设。")
                    }
                    if (term.isNotEmpty() && visible.isEmpty() && localMatches.isEmpty()) item("no-match") {
                        LedgerNote("没有匹配的预设或模型。")
                    }
                    items(visible.size, key = { "preset:" + visible[it].id }) { i ->
                        val preset = visible[i]
                        val account = preset.account
                        val revision = sessions.revision
                        var status by remember(preset, revision) { mutableStateOf<ProviderOAuthStatus?>(null) }
                        if (account != null) LaunchedEffect(preset, revision) {
                            status = try { backend.status(preset.id).takeIf { it.providerId == account.id && it.presetId == preset.id } }
                                catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                BasicText(preset.name, style = Ledger.body, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (account != null) BasicText("${account.title} · ${status.accountLabel()}", style = Ledger.note)
                                if (preset.imported) BasicText("导入预设", style = Ledger.note)
                            }
                            BasicText(if (account == null) "编辑" else "账号", style = Ledger.action, modifier = Modifier.clickable(role = Role.Button) {
                                line = null
                                if (account != null) sessions.open(backend, account, preset) else editing = preset
                            }.padding(horizontal = 12.dp, vertical = 14.dp))
                        }
                        val models = if (term.isBlank() || preset.name.contains(term, true)) preset.models
                            else preset.models.filter { it.contains(term, true) }
                        when {
                            account != null && models.isEmpty() -> LedgerNote("点「账号」登录并添加模型。")
                            models.isEmpty() -> LedgerNote("还没有模型，点「编辑」添加。")
                            chatId == null -> BasicText(models.take(4).joinToString(" · ") +
                                if (models.size > 4) " 等 ${models.size} 个模型" else "",
                                style = Ledger.note, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            else -> ConnectionModels(models, choice?.takeIf { it.presetId == preset.id }?.let {
                                it.model ?: preset.models.firstOrNull()
                            }) {
                                if (account != null && (status?.loggedIn != true || status?.subscriptionAuthorized == false))
                                    sessions.open(backend, account, preset)
                                else pick(ModelChoice(preset.id, it, choice?.effort))
                            }
                        }
                    }
                    if (chatId != null && term.isEmpty() && (!presets.isNullOrEmpty() || local?.usable == true && !imported)) {
                        item("effort") {
                            LedgerRow("思考深度", ModelSettings.effortLabel(choice?.effort)) { effortOpen = !effortOpen }
                            androidx.compose.animation.AnimatedVisibility(visible = effortOpen) {
                                LedgerButtons {
                                    ModelSettings.EFFORTS.forEach { (value, label) ->
                                        Pill(label, choice?.effort == value) {
                                            val current = choice ?: ModelChoice(null, null, null)
                                            pick(current.copy(effort = value))
                                        }
                                    }
                                }
                            }
                        }
                        item("fast") { SessionFastRow(core, chatId, choice to reloads) }
                    }
                }
            }
        }
    }
}

/** Keep very large directories compact, while keeping the chosen model easy to find. */
@Composable
private fun ConnectionModels(models: List<String>, selected: String?, pick: (String) -> Unit) {
    var limit by remember(models) { mutableStateOf(8) }
    val shown = models.take(limit)
    LedgerButtons {
        if (selected != null && selected in models && selected !in shown)
            Pill(selected, true) { pick(selected) }
        shown.forEach { name -> Pill(name, name == selected) { pick(name) } }
        if (limit < models.size) LedgerButton("更多模型") { limit += 20 }
    }
}

/**
 * A preset's connection: name, protocol, address, models, key (masked, the eye shows it), test, copy, delete.
 * A new one can start from the provider catalog (feature M07), or sign in with a Vertex AI service account
 * (feature M14) instead of a key.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PresetEditor(
    core: SimpleTavernCore,
    preset: PresetInfo?,
    exitRequested: Boolean,
    line: Pair<String, Boolean>?,
    onBack: () -> Unit,
    onKeep: () -> Unit,
    onDone: (String?) -> Unit,
    onLine: (Pair<String, Boolean>?) -> Unit,
    onAccount: (AccountKind?, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var name by remember { mutableStateOf(preset?.name.orEmpty()) }
    var protocol by remember { mutableStateOf(preset?.protocol ?: if (preset == null) ModelSettings.PROTOCOLS.first().first else null) }
    var base by remember { mutableStateOf(preset?.baseUrl ?: ModelSettings.PROTOCOLS.first().third) }
    var models by remember { mutableStateOf(preset?.models?.joinToString("\n").orEmpty()) }
    // A null edit follows async loading. An explicit edit, including clearing the field, always wins.
    val loadKey = preset != null && !preset.vertex && !preset.bedrock
    var storedKey by remember { mutableStateOf(if (loadKey) null else "") }
    var editedKey by remember { mutableStateOf<String?>(null) }
    var showKey by remember { mutableStateOf(false) }
    var removeKey by remember { mutableStateOf(false) }
    var pickingModels by remember { mutableStateOf(false) }
    var confirmTest by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var committing by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var vertex by remember { mutableStateOf(preset?.vertex == true) }
    var bedrock by remember { mutableStateOf(preset?.bedrock == true) }
    var sigV4 by remember { mutableStateOf(preset?.sigV4 == true) }
    var region by remember { mutableStateOf(preset?.config?.optJSONObject("providerParams")?.text("region").orEmpty()
        .ifBlank { BedrockSettings.regionFromBase(base).orEmpty() }) }
    var accessId by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var sessionToken by remember { mutableStateOf("") }
    var replay by remember { mutableStateOf(preset?.config?.optBoolean("replayReasoningContent") == true) }
    val originalHeaders = remember { ModelSettings.headersText(preset?.config) }
    val editableHeaders = remember { AdvancedConnection.editable(preset?.config) }
    val protectedHeaders = remember { preset?.config?.let(AdvancedConnection::hasProtectedHeaders) == true }
    val originalField = remember { AdvancedConnection.maxTokenField(preset?.config) }
    val cacheSource = remember { PromptCacheEditor.read(preset?.config?.toString() ?: "{}") }
    var cache by remember { mutableStateOf(cacheSource.value) }
    var headers by remember { mutableStateOf(originalHeaders) }
    var maxTokenField by remember { mutableStateOf(originalField) }
    fun moved() = preset != null && !bedrock && !vertex && ModelSettings.changedEndpoint(preset.config, base, protocol)
    fun currentKey() = if (removeKey) "" else editedKey ?: if (moved()) "" else storedKey.orEmpty()
    fun forgetKey() {
        editedKey = null
        removeKey = false
        showKey = false
    }
    var location by remember { mutableStateOf(preset?.config?.optJSONObject("googleVertex")?.text("location")?.ifBlank { null } ?: "global") }
    /** The service account file picked: its e-mail and its text. */
    var account by remember { mutableStateOf<Pair<String, String>?>(null) }
    var catalog by remember { mutableStateOf<List<ProviderCatalogEntry>?>(null) }
    var catalogQuery by remember { mutableStateOf("") }
    LaunchedEffect(preset?.id) { if (preset != null && loadKey) storedKey = ModelSettings.keyOf(core, preset) }
    // Compare only when leaving, so reverting a field also clears its dirty state. Search and reveal are transient.
    fun fields() = listOf(name, protocol, base, models, vertex, bedrock, sigV4, region, accessId, secret,
        sessionToken, replay, headers, location, account, maxTokenField, removeKey, cache)
    val original = remember { fields() }
    fun changed() = (editedKey != null && editedKey != storedKey) || fields() != original
    fun draft(): ModelSettings.Draft {
        val aws = if (bedrock && sigV4 && (accessId.isNotBlank() || secret.isNotBlank() || sessionToken.isNotBlank())) {
            if (accessId.isBlank() || secret.isBlank()) throw StError.Validation("请同时填写 AWS 访问密钥 ID 和秘密访问密钥")
            AwsBedrockCredentials(accessId.trim(), secret.trim(), sessionToken.trim().ifEmpty { null })
        } else null
        val replacement = editedKey?.takeUnless { !moved() && it == storedKey }.orEmpty()
        if (!removeKey && !bedrock && !vertex && editedKey != null && replacement.isBlank() && !storedKey.isNullOrEmpty() && editedKey != storedKey)
            throw StError.Validation("要删除已保存的密钥，请点「移除密钥」。")
        return ModelSettings.Draft(preset?.id, name, protocol, base, models.lines(), replacement,
            vertex, replay.takeIf { it != (preset?.config?.optBoolean("replayReasoningContent") == true) },
            headers.takeIf { editableHeaders && it != originalHeaders }, if (bedrock) BedrockSettings(region, sigV4, aws) else null,
            maxTokenField.takeIf { it != originalField }, preset?.updatedAt, removeKey,
            modelsChanged = preset == null || models != preset.models.joinToString("\n"),
            promptCache = cache.takeIf { it != cacheSource.value })
    }
    fun work(commit: Boolean = false, block: suspend () -> Unit) {
        if (busy || exitRequested) return
        busy = true
        committing = commit
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onLine(ModelSettings.readable(e) to true)
            } finally {
                busy = false
                committing = false
            }
        }
    }
    suspend fun saveAll(): String {
        if (vertex && account == null && preset?.vertex != true) throw StError.Validation("还差：服务账号 JSON 文件")
        val id = ModelSettings.save(core, draft())
        if (vertex) ModelSettings.configureVertex(core, id, account?.second, location)
        return id
    }
    val pickAccount = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        work {
            val text = withContext(Dispatchers.IO) { context.contentResolver.openInputStream(uri)!!.use { it.readBytes().toString(Charsets.UTF_8) } }
            val obj = runCatching { JSONObject(text) }.getOrNull()
            if (obj?.text("type") != "service_account") throw StError.Validation("这不是 Google 服务账号的 JSON 密钥文件")
            account = obj.text("client_email") to text
            onLine("读到了 ${obj.text("client_email")}（项目 ${obj.text("project_id")}）" to false)
        }
    }

    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            BasicText(if (preset == null) "新建预设" else "编辑预设", style = Ledger.title,
                modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            LedgerButton("返回", onClick = onBack)
            LedgerButton(if (committing) "保存中…" else "保存", selected = true, enabled = !busy) {
                work(commit = true) { saveAll(); onDone(if (preset == null) "预设已保存" else "修改已保存") }
            }
        }
        line?.let { (message, bad) ->
            BasicText(message, style = if (bad) Ledger.error else Ledger.note,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp)
                    .heightIn(max = 84.dp).verticalScroll(rememberScrollState()).padding(vertical = 6.dp))
        }
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp)) {
            if (preset?.imported == true && !bedrock) Small("导入预设。修改只影响本机。替换密钥后，本预设会单独保存新密钥。", modifier = Modifier.padding(top = 6.dp))
            if (preset == null) {
                // Start from a known provider: its address, protocol and suggested models filled in.
                val list = catalog
                if (list == null) FlowRow(Modifier.padding(top = 10.dp)) {
                    Pill("订阅登录", false) { if (!busy) onAccount(null, !changed()) }
                    Pill("从供应商目录选…", false) {
                        work {
                            catalog = withContext(Dispatchers.IO) {
                                core.getProviderCatalog().providers.filter { entry ->
                                    !entry.requiresOAuth || entry.authStyle == "google_service_account" ||
                                        AccountKind.entries.any { kind -> kind.id == entry.id }
                                }
                            }
                        }
                    }
                } else {
                    Field("搜索供应商", catalogQuery, { catalogQuery = it }, hint = "DeepSeek、OpenRouter、硅基流动…")
                    val q = catalogQuery.trim().lowercase()
                    val shown = list.filter { q.isEmpty() || it.label.lowercase().contains(q) || it.name.lowercase().contains(q) || it.keywords.any { k -> k.lowercase().contains(q) } }
                    shown.groupBy { it.group.ifBlank { it.region } }.forEach { (group, rows) ->
                        Small(group, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            rows.forEach { e ->
                                Pill(e.label.ifBlank { e.name }, false) {
                                    val login = AccountKind.entries.find { it.id == e.id }
                                    if (login != null) {
                                        if (!busy) onAccount(login, !changed())
                                        return@Pill
                                    }
                                    val picked = CatalogPick.of(e)
                                    if (bedrock != (e.id == BEDROCK) || base != picked.baseUrl || protocol != picked.protocol) {
                                        forgetKey()
                                        headers = ""
                                        maxTokenField = ""
                                        cache = PromptCacheChoice()
                                    }
                                    bedrock = e.id == BEDROCK
                                    name = picked.name
                                    picked.protocol?.let { protocol = it }
                                    picked.baseUrl?.let { base = it }
                                    if (picked.models.isNotEmpty()) models = picked.models.joinToString("\n")
                                    vertex = picked.vertex
                                    catalog = null
                                    onLine((if (bedrock) "请填写 AWS 区域、模型与凭据。" else if (picked.baseUrl == null && !picked.vertex) "已填好「${picked.name}」，地址里有要你补的部分。" else "已填好「${picked.name}」，再补上" + (if (picked.vertex) "服务账号文件" else " Key") + "就能用。") to false)
                                }
                            }
                        }
                    }
                    if (shown.isEmpty()) Small("没找到。", modifier = Modifier.padding(top = 6.dp))
                    FlowRow(Modifier.padding(top = 8.dp)) { Pill("不用目录", false) { catalog = null } }
                }
            }
            Field("名称", name, { name = it }, hint = "留空则用模型名")
            BasicText("协议", style = labelStyle, modifier = Modifier.padding(top = 12.dp, bottom = 6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!bedrock && preset != null && preset.protocol == null) Pill("按导入类型", protocol == null) { protocol = null }
                if (preset?.bedrock != true) ModelSettings.PROTOCOLS.forEach { (id, label, defaultBase) ->
                    Pill(label, !bedrock && protocol == id) {
                        if (bedrock || protocol != id) forgetKey()
                        if (bedrock) bedrock = false
                        if (base.isBlank() || ModelSettings.PROTOCOLS.any { it.third == base }) base = defaultBase
                        protocol = id
                    }
                }
                if (preset == null || bedrock) Pill("Bedrock Converse", bedrock && protocol == CONVERSE) {
                    if (!bedrock) { editedKey = ""; showKey = false }
                    bedrock = true
                    vertex = false
                    protocol = CONVERSE
                }
                if (bedrock) Pill("Bedrock Anthropic", protocol != CONVERSE) { protocol = "anthropic_messages" }
            }
            BasicText("登录方式", style = labelStyle, modifier = Modifier.padding(top = 12.dp, bottom = 6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (bedrock) {
                    Pill("Bedrock API Key", !sigV4) { sigV4 = false }
                    Pill("AWS SigV4", sigV4) { sigV4 = true; showKey = false }
                } else {
                    Pill("API Key", !vertex) { vertex = false }
                    Pill("Vertex 服务账号", vertex) { vertex = true; if (protocol == null || protocol == ModelSettings.PROTOCOLS.first().first) protocol = "gemini_generate_content" }
                }
            }
            if (bedrock) {
                Field("AWS 区域", region, { region = it }, hint = "例如 us-east-1")
                Small("按区域自动使用 AWS 官方地址。" + when {
                    !sigV4 -> "使用 API Key 时请手动填写模型。拉取模型列表需要 SigV4。"
                    preset == null -> "模型可以先留空，保存后点编辑即可拉取模型列表。"
                    else -> "使用已保存的 SigV4 凭据拉取模型列表。"
                })
            } else if (!vertex) Field("API 地址", base, {
                if (base.trim().trimEnd('/') != it.trim().trimEnd('/')) forgetKey()
                base = it
            })
            Field("模型（一行一个，第一个是默认）", models, { models = it }, single = false)
            if (bedrock && preset != null && preset.sigV4 == sigV4) {
                Small("留空沿用原凭据。更换凭据时请完整填写。", modifier = Modifier.padding(top = 8.dp))
            }
            if (bedrock && sigV4) {
                Field("访问密钥 ID（Access Key ID）", accessId, { accessId = it }, secret = true)
                Field("秘密访问密钥（Secret Access Key）", secret, { secret = it }, secret = true)
                Field("会话令牌（临时凭据需要）", sessionToken, { sessionToken = it }, secret = true)
            } else if (vertex) {
                Field("区域（location）", location, { location = it }, hint = "global")
                Small(account?.let { "服务账号：${it.first}" } ?: if (preset?.vertex == true) "已存过服务账号；要换就再选一次文件。" else "选 Google Cloud 下载的服务账号 JSON 密钥文件，项目从文件里读。",
                    modifier = Modifier.padding(top = 10.dp))
                FlowRow(Modifier.padding(top = 6.dp)) { Pill("选服务账号文件…", false) { pickAccount.launch(arrayOf("application/json", "*/*")) } }
            } else {
                if (moved()) LedgerNote("更换地址或协议后不会带入原密钥，请重新填写。")
                Field("API Key", currentKey(), { editedKey = it; removeKey = false }, secret = !showKey,
                    trailing = if (showKey) "隐藏" else "显示", onTrailing = { showKey = !showKey })
                if (loadKey && (!storedKey.isNullOrBlank() || moved())) {
                    LedgerButtons {
                        LedgerButton(if (removeKey) "撤销移除" else "移除密钥", danger = !removeKey) {
                            removeKey = !removeKey
                            editedKey = null
                            showKey = false
                        }
                    }
                    if (removeKey) LedgerNote("保存后本预设将不再使用原密钥。")
                }
            }
            AdvancedConnectionFields(protocol, headers, { headers = it }, maxTokenField, { maxTokenField = it },
                editableHeaders, protectedHeaders)
            PromptCacheFields(cacheSource, cache, protocol,
                if (bedrock) "https://bedrock-runtime.${region.trim()}.amazonaws.com" +
                    if (region.trim().startsWith("cn-")) ".cn" else "" else base,
                models.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty(),
                when { vertex -> VERTEX; bedrock -> BEDROCK; moved() -> null; else -> cacheSource.providerId }
            ) { if (!busy) { cache = it; onLine(null) } }
            if (protocol == ModelSettings.PROTOCOLS.first().first) {
                LedgerRow("回传思考内容", when {
                    replay -> "已开启 · 将之前回复的思考一并发送"
                    com.simpletavern.core.llm.isDeepSeekChatEndpoint(base) -> "自动 · 携带工具时按 DeepSeek 要求回传，开启后所有请求都回传"
                    else -> "已关闭 · 部分模型使用工具时需要开启"
                },
                    picked = replay) { replay = !replay }
            }
            if (preset != null) Small("拉取模型和测试连接只使用已保存的配置。要使用刚修改的地址或密钥，请先保存。", modifier = Modifier.padding(top = 10.dp))
            FlowRow(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (preset != null) {
                    if (!preset.bedrock || preset.sigV4) Pill("拉取模型列表", false) { if (!busy) pickingModels = true }
                    if (preset.models.isNotEmpty()) Pill("测试连接", false) { if (!busy) confirmTest = true }
                    Pill("复制一份", false) {
                        if (changed()) onLine("请先保存当前修改，再复制预设。" to true)
                        else work(commit = true) { ModelSettings.copy(core, preset); onDone("复制好了：「${preset.name}（副本）」" + when {
                            preset.bedrock -> "，请为副本单独填写 Bedrock 凭据。"
                            preset.vertex -> "，要再选一次服务账号文件。"
                            preset.imported || protectedHeaders -> "，请单独配置密钥。受保护的请求头不会复制。"
                            else -> "。"
                        }) }
                    }
                    Pill(if (confirmDelete) "再点一次删除" else "删除", confirmDelete, danger = true) {
                        if (!confirmDelete) confirmDelete = true
                        else work(commit = true) { core.deletePreset(preset.id, preset.updatedAt); onDone("「${preset.name}」已删除。") }
                    }
                }
            }
            Spacer(Modifier.padding(bottom = 8.dp))
        }
    }
    if (exitRequested) {
        when {
            committing -> LaunchedEffect(Unit) { onKeep() }
            !changed() -> LaunchedEffect(Unit) { onDone(null) }
            else -> Dialog(onDismissRequest = onKeep) {
                Column(Modifier.background(sheet, RoundedCornerShape(20.dp)).verticalScroll(rememberScrollState()).padding(20.dp)) {
                    BasicText("预设尚未保存", style = Ledger.title)
                    BasicText("放弃后将丢失本次修改。", style = Ledger.body, modifier = Modifier.padding(vertical = 14.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Pill("继续编辑", true, onClick = onKeep)
                        Pill("放弃修改", false, danger = true) { onDone(null) }
                    }
                }
            }
        }
    }
    if (preset != null && pickingModels) {
        Dialog(onDismissRequest = { pickingModels = false }) {
            ModelDirectoryContent(models, load = { token -> core.listProviderModels(preset.id, pageToken = token) },
                onApply = { models = it; pickingModels = false }, onDismiss = { pickingModels = false })
        }
    }
    if (preset != null && confirmTest) {
        Dialog(onDismissRequest = { confirmTest = false }) {
            Column(Modifier.background(sheet, RoundedCornerShape(20.dp)).verticalScroll(rememberScrollState()).padding(20.dp)) {
                BasicText("测试已保存的连接", style = Ledger.title)
                BasicText("将用「${preset.name}」已保存的配置发送一条请求，可能产生费用。当前修改不会保存。", style = Ledger.body, modifier = Modifier.padding(vertical = 14.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Pill("取消", false) { confirmTest = false }
                    Pill("发送测试", true) {
                        confirmTest = false
                        work {
                            onLine("正在测试已保存的连接…" to false)
                            val r = core.testConnection(preset.id)
                            onLine(if (r.success) "连接成功 · ${r.latencyMs} ms" + (r.model?.let { " · $it" } ?: "") to false
                                else "连接失败 · " + listOfNotNull(r.errorCode, r.message).joinToString(" · ").ifBlank { "未知错误" } to true)
                        }
                    }
                }
            }
        }
    }
}

/** A failed page leaves the previous cursor and rows intact. Repeated cursors must not loop. */
internal data class ModelDirectory(
    val ids: List<String> = emptyList(),
    val nextToken: String? = null,
    private val usedTokens: Set<String> = emptySet(),
) {
    fun append(newIds: List<String>, next: String?): ModelDirectory {
        val used = if (nextToken == null) usedTokens else usedTokens + nextToken
        val merged = (ids + newIds.filter { it.isNotBlank() }.sorted()).distinct()
        return ModelDirectory(merged, next?.takeUnless { it.isBlank() || it in used }, used)
    }
}

@Composable
internal fun ModelDirectoryContent(
    models: String,
    load: suspend (String?) -> ProviderModelPage,
    onApply: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var directory by remember { mutableStateOf(ModelDirectory()) }
    var selected by remember { mutableStateOf(models.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()) }
    var query by remember { mutableStateOf("") }
    var request by remember { mutableStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(request) {
        loading = true
        error = null
        try {
            val page = load(directory.nextToken)
            directory = directory.append(page.models.map { it.id }, page.nextPageToken)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = ModelSettings.readable(e)
        } finally {
            loading = false
        }
    }
    val shown = remember(directory, query) {
        val term = query.trim()
        directory.ids.filter { it.contains(term, ignoreCase = true) }
    }
    Column(Modifier.fillMaxWidth().heightIn(max = 560.dp).background(sheet, RoundedCornerShape(20.dp)).padding(horizontal = 16.dp)) {
        Field("搜索已加载的模型（${directory.ids.size}）", query, { query = it }, hint = "输入模型名称")
        LazyColumn(Modifier.fillMaxWidth().weight(1f).padding(vertical = 8.dp)) {
            items(shown, key = { it }) { id ->
                val picked = id in selected
                Row(Modifier.fillMaxWidth().background(if (picked) Ledger.highlight else Color.Transparent, RoundedCornerShape(10.dp))
                    .toggleable(value = picked, role = Role.Checkbox) { selected = if (it) selected + id else selected - id }
                    .heightIn(min = 48.dp).padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    BasicText(id, style = Ledger.body, modifier = Modifier.weight(1f))
                    if (picked) BasicText("✓", style = Ledger.action, modifier = Modifier.padding(start = 6.dp))
                }
            }
            item {
                when {
                    loading -> Small("正在加载模型…")
                    error != null -> Small(error.orEmpty(), Ledger.red)
                    shown.isEmpty() -> Small(if (directory.ids.isEmpty()) "尚未获取到模型" else "已加载的模型中没有匹配项")
                }
                if (!loading && (error != null || directory.nextToken != null)) {
                    Pill(if (error != null) "重试" else "加载更多", false) { request++ }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Pill("取消", false, onClick = onDismiss)
            Pill("应用到草稿（${selected.size}）", true) { onApply(selected.joinToString("\n")) }
        }
    }
}

/** What a provider from the catalog fills into a new preset: no address when its template still needs filling in. */
class CatalogPick(val name: String, val protocol: String?, val baseUrl: String?, val models: List<String>, val vertex: Boolean) {
    companion object {
        fun of(e: ProviderCatalogEntry): CatalogPick {
            val vertex = e.id == VERTEX || e.authStyle == "google_service_account"
            val protocol = if (vertex) "gemini_generate_content" else ModelSettings.PROTOCOLS.firstOrNull { it.first == e.defaultProtocol }?.first
            return CatalogPick(e.label.ifBlank { e.name }, protocol, e.baseUrlTemplate?.takeIf { '{' !in it }?.trimEnd('/'), e.suggestedModels, vertex)
        }
    }
}

private val labelStyle @Composable get() = Ledger.label

@Composable
private fun Field(
    label: String,
    value: String,
    onValue: (String) -> Unit,
    hint: String? = null,
    single: Boolean = true,
    secret: Boolean = false,
    trailing: String? = null,
    onTrailing: () -> Unit = {},
) {
    BasicText(label, style = labelStyle, modifier = Modifier.padding(top = 12.dp, bottom = 6.dp))
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).background(Ledger.field, RoundedCornerShape(10.dp)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 10.dp)) {
            if (value.isEmpty() && hint != null) BasicText(hint, style = Ledger.body.copy(color = muted))
            BasicTextField(
                value, onValue,
                singleLine = single,
                maxLines = if (single) 1 else 8,
                textStyle = Ledger.body.copy(fontFamily = if (secret || trailing != null) FontFamily.Monospace else sans),
                cursorBrush = SolidColor(accent),
                keyboardOptions = if (secret || trailing != null) KeyboardOptions(keyboardType = KeyboardType.Password) else KeyboardOptions.Default,
                visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
            )
        }
        if (trailing != null) Box(Modifier.heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onTrailing)
            .padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
            BasicText(trailing, style = Ledger.action)
        }
    }
}

@Composable
private fun Pill(text: String, on: Boolean, danger: Boolean = false, onClick: () -> Unit) {
    val fill = when { danger -> Ledger.red.copy(alpha = .1f); on -> Ledger.actionFill; else -> Ledger.highlight }
    val ink = when { danger -> Ledger.red; on -> Ledger.onAction; else -> Ledger.accent }
    val color by androidx.compose.animation.animateColorAsState(fill, androidx.compose.animation.core.tween(140), label = "选项")
    Box(Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp))
        .semantics { if (on) selected = true }.clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center) {
        BasicText(text, style = Ledger.action.copy(color = ink), maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.background(color, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 10.dp))
    }
}

@Composable
private fun Small(text: String, color: Color = muted, modifier: Modifier = Modifier) {
    BasicText(text, style = Ledger.note.copy(color = color), modifier = modifier)
}
