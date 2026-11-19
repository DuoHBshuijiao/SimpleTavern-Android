package com.simpletavern.app.stage.session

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.llm.ProviderHttpOptions
import com.simpletavern.core.model.ModelPreset
import com.simpletavern.core.model.StError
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
}

/** The backend's provider id for Vertex AI presets. */
const val VERTEX = "google-vertex"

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
        val chat = core.getChat(chatId)
        val p = runCatching { JSONObject(chat.overrides.paramsJson ?: "{}") }.getOrDefault(JSONObject())
        if (choice.model.isNullOrBlank()) p.remove("model") else p.put("model", choice.model)
        p.remove("reasoningEffort")
        if (choice.effort == null) p.remove("reasoning_effort") else p.put("reasoning_effort", choice.effort)
        core.saveChat(chat.copy(overrides = chat.overrides.copy(presetId = choice.presetId, paramsJson = if (p.length() == 0) null else p.toString())))
    }

    /** Whether the app has a connection of its own for sessions that name no preset (desktop's default connection). */
    suspend fun hasDefaultConnection(core: SimpleTavernCore): Boolean = withContext(Dispatchers.IO) {
        val s = runCatching { JSONObject(core.getSettingsJson() ?: "{}") }.getOrDefault(JSONObject())
        val llm = s.optJSONObject("llm") ?: s
        llm.text("baseUrl").isNotBlank() && (llm.text("model").isNotBlank() || llm.text("defaultModel").isNotBlank())
    }

    /** The key stored for [p], shown in its editor. */
    suspend fun keyOf(core: SimpleTavernCore, p: PresetInfo): String =
        withContext(Dispatchers.IO) { runCatching { core.getProviderCredential(p.credentialId) }.getOrNull().orEmpty() }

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
    )

    /** The `name: value` lines of a preset's extra headers. A key must not sit here in plain text: it goes in the key field. */
    fun parseHeaders(text: String): Map<String, String> = text.lines().map { it.trim() }.filter { it.isNotEmpty() }.associate { line ->
        val at = line.indexOf(':')
        if (at <= 0) throw StError.Validation("请求头要写成「名字: 值」：$line")
        val name = line.substring(0, at).trim()
        val value = line.substring(at + 1).trim()
        runCatching { ProviderHttpOptions.validateHeader(name, value) }.onFailure { throw StError.Validation("这个请求头不能用：$name") }
        if (ProviderHttpOptions.sensitive(name)) throw StError.Validation("「$name」放的是密钥，这里不存明文。Key 写在上面的 API Key 里。")
        name to value
    }

    fun headersText(config: JSONObject?): String = config?.optJSONObject("headers")?.let { h ->
        h.keys().asSequence().joinToString("\n") { "$it: ${h.optString(it)}" }
    }.orEmpty()

    /** Saves [d] (the connection fields only; other configuration a preset carries is kept); returns its id. */
    suspend fun save(core: SimpleTavernCore, d: Draft): String = withContext(Dispatchers.IO) {
        val models = d.models.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val missing = listOfNotNull("地址".takeIf { d.baseUrl.isBlank() && !d.vertex }, "模型".takeIf { models.isEmpty() },
            "API Key".takeIf { d.id == null && d.key.isBlank() && !d.vertex })
        if (missing.isNotEmpty()) throw StError.Validation("还差：" + missing.joinToString("、"))
        val now = Instant.now().toString()
        val old = d.id?.let { core.getPreset(it) }
        val config = (old?.configJson?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject())
        d.protocol?.let { config.put("protocol", it) }
        // A Vertex preset's address is worked out from its project and region when it is configured.
        if (!d.vertex || config.text("baseUrl").isBlank()) config.put("baseUrl", d.baseUrl.trim().trimEnd('/').ifBlank { "https://aiplatform.googleapis.com" })
        d.replayReasoning?.let { if (it) config.put("replayReasoningContent", true) else config.remove("replayReasoningContent") }
        d.headers?.let { text ->
            val headers = parseHeaders(text)
            if (headers.isEmpty()) config.remove("headers") else config.put("headers", JSONObject(headers))
        }
        config.put("model", models.first())
        config.put("models", JSONArray(models))
        val id = old?.id ?: UUID.randomUUID().toString().replace("-", "")
        val name = d.name.trim().ifBlank { models.first() }
        core.savePreset(old?.copy(name = name, configJson = config.toString(), updatedAt = now) ?: ModelPreset(id, name, config.toString(), now, now))
        if (d.key.isNotBlank() && !d.vertex) core.setProviderCredential(credentialOf(id, config), d.key.trim())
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
        // A key kept under the old preset's own id goes with the copy under its own.
        val key = if (p.credentialId == p.id && !p.vertex) core.getProviderCredential(p.id) else null
        core.savePreset(ModelPreset(id, p.name + "（副本）", config.toString(), now, now))
        if (!key.isNullOrBlank()) core.setProviderCredential(id, key)
        id
    }

    fun readable(e: Throwable): String = (e as? StError)?.message ?: e.message ?: e.javaClass.simpleName
}

private val ivory = Color(0xFFE9E1CF)
private val muted = Color(0x99E9E1CF)
private val gold = Color(0xFFC9A354)
private val sheet = Color(0xF5171411)
private val serif = FontFamily.Serif

/**
 * The capsule at the thumb (bottom right): this session's model and thinking depth; a tap opens [ModelPanel].
 * Without a model chosen it asks for one, in gold.
 */
@Composable
fun ModelChip(choice: ModelChoice?, presets: List<PresetInfo>, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val preset = presets.firstOrNull { it.id == choice?.presetId }
    val model = choice?.model ?: preset?.models?.firstOrNull()
    // A preset that is not (or no longer) among the text presets plays nothing.
    val none = preset == null
    val text = if (none) "选择模型" else listOfNotNull(model ?: "模型", choice?.effort?.let { "思考 " + ModelSettings.effortLabel(it) }).joinToString("  ·  ")
    BasicText(
        text,
        style = TextStyle(fontFamily = serif, fontSize = 13.sp, color = if (none) gold else ivory),
        maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .background(Color(0xCC15120F), RoundedCornerShape(20.dp))
            .border(1.dp, if (none) gold else Color(0x55C9A354), RoundedCornerShape(20.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 11.dp),
    )
}

/**
 * The model panel (scene-spec §15's ledger, the connection part brought forward): a sheet from the bottom, so
 * all of it is under the thumb. Every preset's models, tapped to play on; the thinking depth at the very bottom;
 * presets made, edited (key shown on request, as the desktop does), tested and deleted from here.
 */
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
    var presets by remember { mutableStateOf<List<PresetInfo>?>(null) }
    var editing by remember { mutableStateOf<PresetInfo?>(null) }
    var creating by remember { mutableStateOf(false) }
    var line by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var reloads by remember { mutableStateOf(0) }
    LaunchedEffect(reloads) {
        runCatching { ModelSettings.presets(core) }.onSuccess { presets = it; onPresets(it) }.onFailure { line = ModelSettings.readable(it) to true }
    }
    fun pick(c: ModelChoice) {
        if (chatId == null) return
        scope.launch {
            runCatching { ModelSettings.apply(core, chatId, c) }
                .onSuccess { onChoice(c) }
                .onFailure { line = ModelSettings.readable(it) to true }
        }
    }

    Box(
        Modifier.fillMaxSize().background(Color(0x66000000))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 640.dp)
                .background(sheet, RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))
                .border(1.dp, Color(0x40C9A354), RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                .navigationBarsPadding()
                .imePadding()
                .padding(top = 18.dp, bottom = 12.dp),
        ) {
            val edit = editing
            if (edit != null || creating) {
                PresetEditor(core, edit, onDone = { msg ->
                    editing = null; creating = false
                    msg?.let { line = it to false }
                    reloads++
                }, onLine = { line = it })
            } else {
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                    BasicText(if (chatId == null) "模型预设" else "本局模型", style = TextStyle(fontFamily = serif, fontSize = 17.sp, color = ivory, letterSpacing = 2.sp))
                    Spacer(Modifier.weight(1f))
                    Pill("新建预设", false) { creating = true }
                }
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp)) {
                    val list = presets
                    when {
                        list == null -> Small("读取中…")
                        list.isEmpty() -> Small("还没有预设。点右上角「新建预设」，填地址、模型和 API Key。")
                        else -> list.forEach { p ->
                            Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                BasicText(p.name, style = TextStyle(fontFamily = serif, fontSize = 14.sp, color = muted), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                BasicText("编辑", style = TextStyle(fontFamily = serif, fontSize = 13.sp, color = gold), modifier = Modifier.clickable { editing = p }.padding(horizontal = 8.dp, vertical = 4.dp))
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (p.models.isEmpty()) Small("这个预设还没有模型，点「编辑」添上。")
                                p.models.forEach { m ->
                                    val on = choice?.presetId == p.id && (choice.model ?: p.models.firstOrNull()) == m
                                    Pill(m, on) { pick(ModelChoice(p.id, m, choice?.effort)) }
                                }
                            }
                        }
                    }
                }
                line?.let { (t, bad) -> Small(t, if (bad) Color(0xFFE08A7A) else gold, Modifier.padding(horizontal = 20.dp, vertical = 6.dp)) }
                // The thinking depth: last, nearest the thumb.
                if (chatId != null) BasicText("思考深度", style = TextStyle(fontFamily = serif, fontSize = 13.sp, color = muted), modifier = Modifier.padding(start = 20.dp, top = 10.dp, bottom = 8.dp))
                if (chatId != null) FlowRow(Modifier.padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ModelSettings.EFFORTS.forEach { (value, label) ->
                        Pill(label, choice?.effort == value) {
                            val c = choice ?: ModelChoice(null, null, null)
                            pick(c.copy(effort = value))
                        }
                    }
                }
            }
        }
    }
}

/**
 * A preset's connection: name, protocol, address, models, key (masked, the eye shows it), test, copy, delete.
 * A new one can start from the provider catalog (feature M07), or sign in with a Vertex AI service account
 * (feature M14) instead of a key.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PresetEditor(core: SimpleTavernCore, preset: PresetInfo?, onDone: (String?) -> Unit, onLine: (Pair<String, Boolean>) -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var name by remember { mutableStateOf(preset?.name.orEmpty()) }
    var protocol by remember { mutableStateOf(preset?.protocol ?: if (preset == null) ModelSettings.PROTOCOLS.first().first else null) }
    var base by remember { mutableStateOf(preset?.baseUrl ?: ModelSettings.PROTOCOLS.first().third) }
    var models by remember { mutableStateOf(preset?.models?.joinToString("\n").orEmpty()) }
    var key by remember { mutableStateOf("") }
    var showKey by remember { mutableStateOf(false) }
    var fetched by remember { mutableStateOf<List<String>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var vertex by remember { mutableStateOf(preset?.vertex == true) }
    var replay by remember { mutableStateOf(preset?.config?.optBoolean("replayReasoningContent") == true) }
    var headers by remember { mutableStateOf(ModelSettings.headersText(preset?.config)) }
    var location by remember { mutableStateOf(preset?.config?.optJSONObject("googleVertex")?.text("location")?.ifBlank { null } ?: "global") }
    /** The service account file picked: its e-mail and its text. */
    var account by remember { mutableStateOf<Pair<String, String>?>(null) }
    var catalog by remember { mutableStateOf<List<ProviderCatalogEntry>?>(null) }
    var catalogQuery by remember { mutableStateOf("") }
    LaunchedEffect(preset?.id) { if (preset != null && !preset.vertex) key = ModelSettings.keyOf(core, preset) }
    fun draft() = ModelSettings.Draft(preset?.id, name, protocol, base, models.lines(), key, vertex, replay, headers.takeUnless { preset?.imported == true })
    fun work(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch { runCatching { block() }.onFailure { onLine(ModelSettings.readable(it) to true) }; busy = false }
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

    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(if (preset == null) "新建预设" else "编辑预设", style = TextStyle(fontFamily = serif, fontSize = 17.sp, color = ivory, letterSpacing = 2.sp))
            Spacer(Modifier.weight(1f))
            Pill("返回", false) { onDone(null) }
        }
        if (preset?.imported == true) Small("从桌面导入的预设：这里只改地址、模型和 Key，其余配置保持原样。", modifier = Modifier.padding(top = 6.dp))
        if (preset == null) {
            // Start from a known provider: its address, protocol and suggested models filled in.
            val list = catalog
            if (list == null) FlowRow(Modifier.padding(top = 10.dp)) {
                Pill("从供应商目录选…", false) { work { catalog = withContext(Dispatchers.IO) { core.getProviderCatalog().providers.filter { !it.requiresOAuth || it.authStyle == "google_service_account" } } } }
            } else {
                Field("搜索供应商", catalogQuery, { catalogQuery = it }, hint = "DeepSeek、OpenRouter、硅基流动…")
                val q = catalogQuery.trim().lowercase()
                val shown = list.filter { q.isEmpty() || it.label.lowercase().contains(q) || it.name.lowercase().contains(q) || it.keywords.any { k -> k.lowercase().contains(q) } }
                shown.groupBy { it.group.ifBlank { it.region } }.forEach { (group, rows) ->
                    Small(group, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        rows.forEach { e ->
                            Pill(e.label.ifBlank { e.name }, false) {
                                val picked = CatalogPick.of(e)
                                name = picked.name
                                picked.protocol?.let { protocol = it }
                                picked.baseUrl?.let { base = it }
                                if (picked.models.isNotEmpty()) models = picked.models.joinToString("\n")
                                vertex = picked.vertex
                                catalog = null
                                onLine((if (picked.baseUrl == null && !picked.vertex) "已填好「${picked.name}」，地址里有要你补的部分。" else "已填好「${picked.name}」，再补上" + (if (picked.vertex) "服务账号文件" else " Key") + "就能用。") to false)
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
            if (preset != null && preset.protocol == null) Pill("按导入类型", protocol == null) { protocol = null }
            ModelSettings.PROTOCOLS.forEach { (id, label, defaultBase) ->
                Pill(label, protocol == id) {
                    if (base.isBlank() || ModelSettings.PROTOCOLS.any { it.third == base }) base = defaultBase
                    protocol = id
                }
            }
        }
        BasicText("登录方式", style = labelStyle, modifier = Modifier.padding(top = 12.dp, bottom = 6.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill("API Key", !vertex) { vertex = false }
            Pill("Vertex 服务账号", vertex) { vertex = true; if (protocol == null || protocol == ModelSettings.PROTOCOLS.first().first) protocol = "gemini_generate_content" }
        }
        if (!vertex) Field("API 地址", base, { base = it })
        if (protocol == ModelSettings.PROTOCOLS.first().first) {
            FlowRow(Modifier.padding(top = 12.dp)) { Pill(if (replay) "回传思考内容：开" else "回传思考内容：关", replay) { replay = !replay } }
            Small("开了就把之前回复的思考作为 reasoning_content 发回去。DeepSeek 思考模式带工具时必须开；有的模型收到会报错。", modifier = Modifier.padding(top = 4.dp))
        }
        if (preset?.imported != true) {
            Field("额外的请求头（可不填）", headers, { headers = it }, single = false, hint = "一行一个，比如 X-Title: SimpleTavern")
            Small("有的供应商要特定的头才能稳定命中缓存。Key 不写在这里。", modifier = Modifier.padding(top = 4.dp))
        }
        Field("模型（一行一个，第一个是默认）", models, { models = it }, single = false)
        if (fetched.isNotEmpty()) {
            Small("点一下加入：", modifier = Modifier.padding(top = 6.dp, bottom = 4.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                fetched.forEach { m ->
                    val have = models.lines().any { it.trim() == m }
                    Pill(m, have) { models = if (have) models.lines().filter { it.trim() != m }.joinToString("\n") else (models.trimEnd() + "\n" + m).trim() }
                }
            }
        }
        if (vertex) {
            Field("区域（location）", location, { location = it }, hint = "global")
            Small(account?.let { "服务账号：${it.first}" } ?: if (preset?.vertex == true) "已存过服务账号；要换就再选一次文件。" else "选 Google Cloud 下载的服务账号 JSON 密钥文件，项目从文件里读。",
                modifier = Modifier.padding(top = 10.dp))
            FlowRow(Modifier.padding(top = 6.dp)) { Pill("选服务账号文件…", false) { pickAccount.launch(arrayOf("application/json", "*/*")) } }
        } else Field("API Key", key, { key = it }, secret = !showKey, trailing = if (showKey) "隐藏" else "显示", onTrailing = { showKey = !showKey })
        FlowRow(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill(if (busy) "…" else "保存", true) {
                work { saveAll(); onDone(if (preset == null) "预设已存下。" else "改好了。") }
            }
            if (preset != null) {
                Pill("拉取模型列表", false) {
                    work {
                        saveAll()
                        fetched = core.listProviderModels(preset.id).models.map { it.id }.sorted()
                        if (fetched.isEmpty()) onLine("服务器没有列出模型" to true)
                    }
                }
                // Sends one real (billable) request, so only ever from this button.
                Pill("测试连接", false) {
                    work {
                        saveAll()
                        onLine("正在试牌…" to false)
                        val r = core.testConnection(preset.id)
                        onLine(if (r.success) "通了 · ${r.latencyMs} ms" + (r.model?.let { " · $it" } ?: "") to false
                            else "没通 · " + listOfNotNull(r.errorCode, r.message).joinToString(" · ").ifBlank { "未知错误" } to true)
                    }
                }
                Pill("复制一份", false) {
                    work { ModelSettings.copy(core, preset); onDone("复制好了：「${preset.name}（副本）」" + if (preset.vertex) "，要再选一次服务账号文件。" else "。") }
                }
                Pill(if (confirmDelete) "再点一次删除" else "删除", confirmDelete, danger = true) {
                    if (!confirmDelete) confirmDelete = true
                    else work { core.deletePreset(preset.id, preset.updatedAt); onDone("「${preset.name}」已删除。") }
                }
            }
        }
        Spacer(Modifier.padding(bottom = 8.dp))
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

private val labelStyle = TextStyle(fontFamily = serif, fontSize = 13.sp, color = muted)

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
        Modifier.fillMaxWidth().background(Color(0x14E9E1CF), RoundedCornerShape(10.dp)).border(1.dp, Color(0x33C9A354), RoundedCornerShape(10.dp)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 10.dp)) {
            if (value.isEmpty() && hint != null) BasicText(hint, style = TextStyle(fontFamily = serif, fontSize = 14.sp, color = Color(0x55E9E1CF)))
            BasicTextField(
                value, onValue,
                singleLine = single,
                textStyle = TextStyle(fontFamily = if (secret || trailing != null) FontFamily.Monospace else serif, fontSize = 14.sp, color = ivory),
                cursorBrush = SolidColor(gold),
                visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (trailing != null) BasicText(trailing, style = TextStyle(fontFamily = serif, fontSize = 13.sp, color = gold), modifier = Modifier.clickable(onClick = onTrailing).padding(12.dp))
    }
}

@Composable
private fun Pill(text: String, on: Boolean, danger: Boolean = false, onClick: () -> Unit) {
    val edge = when { danger && on -> Color(0xFFE08A7A); danger -> Color(0x66E08A7A); on -> gold; else -> Color(0x44C9A354) }
    BasicText(
        text,
        style = TextStyle(fontFamily = serif, fontSize = 13.sp, color = if (danger) Color(0xFFE08A7A) else if (on) Color(0xFF15120F) else ivory),
        maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .background(if (on && !danger) gold else Color(0x10E9E1CF), RoundedCornerShape(16.dp))
            .border(1.dp, edge, RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp),
    )
}

@Composable
private fun Small(text: String, color: Color = muted, modifier: Modifier = Modifier) {
    BasicText(text, style = TextStyle(fontFamily = serif, fontSize = 12.sp, color = color, lineHeight = 17.sp), modifier = modifier)
}
