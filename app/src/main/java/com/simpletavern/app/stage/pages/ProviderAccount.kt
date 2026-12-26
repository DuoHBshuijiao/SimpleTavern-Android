package com.simpletavern.app.stage.pages

import androidx.compose.runtime.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.simpletavern.app.stage.session.ModelSettings
import com.simpletavern.app.stage.session.PresetInfo
import com.simpletavern.app.stage.session.text
import com.simpletavern.core.api.*
import com.simpletavern.core.model.ModelPreset
import com.simpletavern.core.model.StError
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.time.Instant
import java.util.UUID

internal enum class AccountKind(
    val id: String, val title: String, val base: String, val description: String,
) {
    CHATGPT("openai-chatgpt", "ChatGPT", "https://api.openai.com/v1", "浏览器登录 · 使用 ChatGPT 订阅"),
    GROK("xai-oauth", "Grok", "https://api.x.ai/v1", "设备码登录 · 使用 xAI 账号"),
    COPILOT("github-copilot", "GitHub Copilot", "https://api.individual.githubcopilot.com", "设备码登录 · 兼容 GitHub.com"),
    CODEX("openai-codex", "Codex（旧版）", "https://chatgpt.com/backend-api/codex", "设备码或浏览器登录 · 兼容旧预设");

    val browser get() = this == CHATGPT || this == CODEX
    val device get() = this != CHATGPT
    val protocol get() = if (this == COPILOT) "openai_compatible_chat" else "openai_responses"

    fun config(): JSONObject = JSONObject().put("providerId", id).put("baseUrl", base)
        .put("authStyle", if (browser) "oauth_pkce" else "oauth_device").put("protocol", protocol)
        .also { if (this == CHATGPT) it.put("protocolVariant", "chatgpt_subscription") }

    companion object {
        /** Keep imported aliases consistent with ProviderConnectionSettings without claiming API-key roots. */
        fun of(config: JSONObject): AccountKind? {
            val id = config.text("providerId")
            if (id.isNotBlank()) return when (id) {
                "copilot" -> COPILOT
                "codex" -> CODEX
                else -> entries.find { it.id == id }
            }
            val root = config.text("baseUrl").trimEnd('/')
            if (root == CODEX.base) return CODEX
            return COPILOT.takeIf { runCatching { URI(root).host?.lowercase() }.getOrNull() in
                setOf("api.individual.githubcopilot.com", "api.business.githubcopilot.com", "api.enterprise.githubcopilot.com") }
        }
    }

    fun accepts(link: String, management: Boolean = false): Boolean {
        val url = runCatching { URI(link) }.getOrNull() ?: return false
        if (url.scheme != "https" || url.rawUserInfo != null || url.port != -1 || url.rawFragment != null) return false
        if (management) return when (this) {
            CHATGPT -> link == "https://chatgpt.com/settings/usage"
            GROK -> link in setOf("https://grok.com/settings", "https://grok.com", "https://grok.com/")
            else -> false
        }
        return when (this) {
            CHATGPT -> url.host == "auth.openai.com" && url.rawPath == "/api/accounts/authorize"
            CODEX -> url.host == "auth.openai.com" && url.rawPath in setOf("/oauth/authorize", "/codex/device")
            GROK -> url.host in setOf("auth.x.ai", "accounts.x.ai", "grok.com", "x.ai")
            COPILOT -> link == "https://github.com/login/device"
        }
    }
}

internal val copilotProtocols = linkedMapOf(
    "auto" to "自动选择",
    "openai_compatible_chat" to "Chat",
    "openai_responses" to "Responses",
    "anthropic_messages" to "Claude Messages",
)

internal data class AccountFields(
    val name: String,
    val models: String,
    val client: String = "",
    val copilotProtocol: String? = null,
) {
    fun ids() = models.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.distinct().toList()

    companion object {
        fun of(provider: AccountKind, preset: PresetInfo?) = AccountFields(
            preset?.name ?: provider.title, preset?.models.orEmpty().joinToString("\n"),
            if (provider == AccountKind.GROK) preset?.config?.optJSONObject("providerParams")?.text("client_id").orEmpty() else "",
            if (provider == AccountKind.COPILOT) preset?.protocol ?: provider.protocol else null
        )
    }
}

/** Only the chosen preset changes. Login secrets never enter the editable draft or provider JSON. */
internal open class AccountBackend(val core: SimpleTavernCore) {
    open suspend fun status(id: String) = core.getProviderOAuthStatus(id)
    open suspend fun refresh(id: String) = core.refreshProviderOAuth(id)
    open suspend fun usage(id: String) = core.getProviderSubscriptionUsage(id)
    open suspend fun logout(id: String) = core.logoutProviderOAuth(id)
    open suspend fun browser(id: String) = core.startProviderBrowserLogin(id)
    open suspend fun device(id: String) = core.startProviderDeviceLogin(id)
    open suspend fun poll(login: String) = core.pollProviderDeviceLogin(login)
    open suspend fun cancel(login: String) = core.cancelProviderDeviceLogin(login)
    open suspend fun complete(login: String, callback: String) = core.completeProviderBrowserLogin(login, callback)

    suspend fun check(preset: PresetInfo): ModelPreset {
        val value = core.getPreset(preset.id)
        if (value.updatedAt != preset.updatedAt || AccountKind.of(JSONObject(value.configJson)) != AccountKind.of(preset.config))
            throw StError.Conflict("预设已变化")
        return value
    }

    suspend fun save(kind: AccountKind, previous: PresetInfo?, fields: AccountFields): PresetInfo {
        val old = previous?.let { check(it) }
        val config = old?.let { JSONObject(it.configJson) } ?: kind.config()
        if (AccountKind.of(config) != kind) throw StError.Conflict("供应商已变化")
        val ids = fields.ids()
        val protocol = fields.copilotProtocol
        if (protocol != null && (previous == null || previous.protocol != protocol)) {
            if (kind != AccountKind.COPILOT || protocol !in copilotProtocols)
                throw StError.Validation("此连接不支持所选协议")
            config.put("protocol", protocol)
        }
        val client = fields.client.trim()
        if (client.isNotEmpty() && (kind != AccountKind.GROK || !client.matches(Regex("[A-Za-z0-9._:-]{1,256}"))))
            throw StError.Validation("客户端 ID 格式无效")
        if (kind == AccountKind.GROK && client != AccountFields.of(kind, previous).client) {
            if (previous != null && status(previous.id).loggedIn) throw StError.Conflict("请先退出原账号")
            val params = config.optJSONObject("providerParams") ?: JSONObject()
            if (client.isEmpty()) params.remove("client_id") else params.put("client_id", client)
            config.put("providerParams", params)
        }
        if (previous == null || previous.models != ids) {
            fun models(key: String): JSONArray {
                val list = config.optJSONArray(key) ?: return JSONArray(ids)
                val prior = (0 until list.length()).mapNotNull { list.optJSONObject(it) }.associateBy { it.text("modelId") }
                return JSONArray(ids.map { prior[it] ?: it })
            }
            val selected = config.optJSONObject("selectedModel")
            val oldMain = selected?.text("modelId")
            if (ids.isEmpty()) {
                config.remove("model")
                config.remove("selectedModel")
                config.remove("defaultModel")
            } else {
                config.put("model", ids.first())
                if (oldMain != null && oldMain != ids.first()) config.remove("selectedModel")
                if (config.has("defaultModel")) config.put("defaultModel", ids.first())
            }
            config.put("models", models("models"))
            if (config.has("modelCandidates")) config.put("modelCandidates", models("modelCandidates"))
        }
        val now = Instant.now().toString()
        val name = fields.name.trim().ifEmpty { kind.title }
        val value = old?.copy(name = name, configJson = config.toString(), updatedAt = now)
            ?: ModelPreset(UUID.randomUUID().toString().replace("-", ""), name, config.toString(), now, now)
        core.savePreset(value, old?.updatedAt)
        val saved = ModelSettings.presets(core).firstOrNull { it.id == value.id }
        if (saved == null || saved.updatedAt != now || AccountKind.of(saved.config) != kind)
            throw StError.Conflict("预设已变化")
        return saved
    }
}

internal class PendingAccount(
    val login: String, val browser: Boolean, val link: String, val code: String, val expires: Long,
    var nextPoll: Long, var launch: Boolean = browser,
) {
    override fun toString() = "PendingAccount(<redacted>)"
}

internal class AccountSessions : ViewModel() {
    var editor by mutableStateOf<AccountEditor?>(null)
        private set
    var revision by mutableIntStateOf(0)
        private set

    fun open(backend: AccountBackend, provider: AccountKind? = null, preset: PresetInfo? = null) {
        if (editor != null) return
        editor = AccountEditor(backend, viewModelScope, provider, preset, changed = { revision++ }, closed = { editor = null })
    }

    override fun onCleared() { editor?.dispose() }
}

internal class AccountEditor(
    val backend: AccountBackend, private val host: CoroutineScope,
    provider: AccountKind?, preset: PresetInfo?,
    private val changed: () -> Unit, private val closed: () -> Unit,
) {
    var kind by mutableStateOf(provider)
        private set
    var saved by mutableStateOf(preset)
        private set
    var fields by mutableStateOf(provider?.let { AccountFields.of(it, preset) } ?: AccountFields("", ""))
        private set
    var status by mutableStateOf<ProviderOAuthStatus?>(null)
        private set
    var pending by mutableStateOf<PendingAccount?>(null)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var usage by mutableStateOf<ProviderSubscriptionUsage?>(null)
        private set
    var usageFailed by mutableStateOf(false)
        private set
    var checkingStatus by mutableStateOf(false)
        private set
    var checkingUsage by mutableStateOf(false)
        private set
    private var generation = 0
    private var lastCheck = -1L
    private var disposed = false
    private var polling = false
    private var operation: Job? = null
    val signedIn get() = status?.loggedIn == true
    val usable get() = signedIn && status?.subscriptionAuthorized != false
    val dirty get() = kind?.let { saved == null || fields != AccountFields.of(it, saved) } == true
    var starting by mutableStateOf(false)
        private set

    init { if (preset != null) readStatus() }

    fun choose(provider: AccountKind) {
        if (saved != null || busy || pending != null) return
        kind = provider
        fields = AccountFields.of(provider, null)
        error = null
    }

    fun update(value: AccountFields) {
        if (!busy && pending == null) { fields = value; error = null; message = null }
    }

    private fun run(fallback: String, action: suspend () -> Unit) {
        if (busy || disposed) return
        busy = true
        message = null
        error = null
        operation = host.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: StError.Conflict) {
                error = "预设或登录状态已变化，请关闭后重新打开。"
            } catch (_: StError.NotFound) {
                error = "预设或授权已失效，请重新打开。"
            } catch (_: Exception) {
                error = fallback
            } finally {
                busy = false
            }
        }
    }

    private fun clearUsage() {
        generation++
        lastCheck = -1L
        usage = null
        usageFailed = false
        checkingUsage = false
    }

    private fun accept(value: ProviderOAuthStatus) {
        check(value.presetId == saved?.id && value.providerId == kind?.id)
        if (!value.loggedIn || status?.accountId != value.accountId) clearUsage()
        status = value
    }

    private suspend fun readCurrent() {
        val preset = saved ?: return
        backend.check(preset)
        accept(backend.status(preset.id))
    }

    fun readStatus() = run("暂时无法读取登录状态。") {
        checkingStatus = true
        try { readCurrent() } finally { checkingStatus = false }
    }

    private suspend fun saveChanges(): PresetInfo {
        if (!dirty) return checkNotNull(saved).also { backend.check(it) }
        val result = backend.save(checkNotNull(kind), saved, fields)
        saved = result
        fields = AccountFields.of(checkNotNull(kind), result)
        changed()
        return result
    }

    fun save() = run("保存失败，请检查模型名称和客户端 ID。") {
        saveChanges()
        close()
    }

    fun start(browser: Boolean) {
        val provider = kind ?: return
        if (pending != null || (if (browser) !provider.browser else !provider.device)) return
        run("未能发起登录，请检查网络、预设和账号支持范围。") {
            val preset = saveChanges()
            if (disposed) return@run
            starting = true
            clearUsage()
            var login: String? = null
            try {
                // If the activity disappears during startup, cancel the returned ID before releasing ownership.
                val request = withContext(NonCancellable + Dispatchers.IO) {
                    if (browser) {
                        val auth = backend.browser(preset.id)
                        login = auth.loginId
                        check(auth.presetId == preset.id && auth.providerId == provider.id && provider.accepts(auth.authorizeUrl))
                        PendingAccount(auth.loginId, true, auth.authorizeUrl, "", auth.expiresAt, 0)
                    } else {
                        val auth = backend.device(preset.id)
                        login = auth.loginId
                        check(auth.presetId == preset.id && auth.providerId == provider.id && provider.accepts(auth.verificationUri))
                        check(auth.userCode.length in 1..64 && auth.userCode.all { it.isLetterOrDigit() || it in "- _" })
                        PendingAccount(auth.loginId, false, auth.verificationUri, auth.userCode, auth.expiresAt, auth.nextPollAt)
                    }
                }
                currentCoroutineContext().ensureActive()
                backend.check(preset)
                if (!disposed) {
                    pending = request
                    login = null
                }
            } finally {
                starting = false
                login?.let { cancelQuietly(it) }
            }
        }
    }

    private suspend fun cancelQuietly(id: String) = withContext(NonCancellable + Dispatchers.IO) {
        try { backend.cancel(id) } catch (_: Exception) { /* It may have expired or been replaced. */ }
    }

    private suspend fun handle(attempt: PendingAccount, reply: ProviderDeviceLogin) {
        if (disposed || pending !== attempt) return
        check(reply.loginId == attempt.login && reply.presetId == saved?.id && reply.providerId == kind?.id)
        if (reply.state == "pending") {
            attempt.nextPoll = maxOf(reply.nextPollAt, System.currentTimeMillis() + if (attempt.browser) 1250L else 1000L)
            return
        }
        pending = null
        error = when (reply.state) {
            "completed" -> null
            "expired" -> "授权已过期，请重新登录。"
            "denied" -> "账号未同意授权。"
            "cancelled" -> "已取消登录。"
            else -> "登录未成功，请重新尝试。"
        }
        clearUsage()
        changed()
        readCurrent()
        if (reply.state == "completed" && signedIn) message = "登录成功"
    }

    /** Called only from the resumed lifecycle. A late reply can never complete a newer attempt. */
    suspend fun poll(now: Long = System.currentTimeMillis()) {
        val attempt = pending ?: return
        if (busy || polling || disposed || (now < attempt.nextPoll && now < attempt.expires)) return
        polling = true
        try {
            val reply = backend.poll(attempt.login)
            if (pending !== attempt) return
            if (now >= attempt.expires && reply.state == "pending") {
                cancelQuietly(attempt.login)
                handle(attempt, reply.copy(state = "expired"))
            } else handle(attempt, reply)
        } catch (e: CancellationException) {
            throw e
        } catch (_: StError.NotFound) {
            if (pending === attempt) { pending = null; error = "授权已失效，请重新登录。" }
        } catch (_: Exception) {
            if (pending === attempt) {
                attempt.nextPoll = System.currentTimeMillis() + 10_000
                error = "暂时无法确认登录结果，稍后自动重试。"
            } else if (!disposed && pending == null) error = "请重新检查登录状态。"
        } finally {
            polling = false
        }
    }

    fun submit(callback: String) {
        val attempt = pending?.takeIf { it.browser } ?: return
        run("回调未通过验证，请核对本次登录返回的完整地址。") {
            handle(attempt, backend.complete(attempt.login, callback.trim()))
        }
    }

    fun cancel() {
        val attempt = pending ?: return
        pending = null
        clearUsage()
        operation?.cancel()
        host.launch {
            cancelQuietly(attempt.login)
            if (!disposed && pending == null && !busy) readStatus()
        }
        error = null
        message = "已取消登录"
    }

    fun refresh() = run("刷新失败，请检查网络或重新登录。") {
        val preset = checkNotNull(saved)
        backend.check(preset)
        clearUsage()
        accept(backend.refresh(preset.id))
        changed()
        message = "已刷新登录状态"
    }

    fun logout() = run("退出失败，请稍后再试。") {
        val preset = checkNotNull(saved)
        backend.check(preset)
        clearUsage()
        backend.logout(preset.id)
        status = null
        changed()
        readCurrent()
        message = "已退出当前预设的账号"
    }

    suspend fun checkUsage(manual: Boolean = false, now: Long = android.os.SystemClock.elapsedRealtime()) {
        val preset = saved ?: return
        if (disposed || busy || checkingUsage || pending != null || !signedIn) return
        if (!manual && lastCheck >= 0 && now - lastCheck < 60_000) return
        lastCheck = now
        checkingUsage = true
        val marker = generation
        try {
            val result = backend.usage(preset.id)
            val latest = backend.status(preset.id)
            if (disposed || generation != marker || saved?.id != preset.id) return
            accept(latest)
            if (generation != marker) return
            check(result.provider == kind?.id && result.state in setOf("available", "unsupported", "not_logged_in"))
            usage = result.takeUnless { it.state == "not_logged_in" }
            usageFailed = false
        } catch (e: CancellationException) {
            if (generation == marker) lastCheck = -1L
            throw e
        } catch (_: Exception) {
            if (generation == marker) usageFailed = true
        } finally {
            if (generation == marker) checkingUsage = false
        }
    }

    fun copy() = run("复制预设失败。") {
        val preset = checkNotNull(saved)
        check(!dirty)
        ModelSettings.copy(backend.core, preset)
        changed()
        message = "已复制预设，副本需要单独登录。"
    }

    fun delete() = run("无法删除，请先检查引用此预设的会话。") {
        val preset = checkNotNull(saved)
        backend.core.deletePreset(preset.id, preset.updatedAt)
        changed()
        close()
    }

    fun testConnection() = run("连接测试失败，请检查账号和模型。") {
        val preset = checkNotNull(saved)
        backend.check(preset)
        check(usable && !dirty && preset.models.isNotEmpty())
        val result = backend.core.testConnection(preset.id)
        if (result.success) message = "连接成功 · ${result.latencyMs} ms"
        else error = "连接失败，请检查账号和模型权限。"
    }

    fun close() {
        if (disposed) return
        dispose()
        closed()
    }

    fun dispose() {
        if (disposed) return
        disposed = true
        clearUsage()
        val waiting = pending
        pending = null
        if (waiting != null) host.launch(start = CoroutineStart.UNDISPATCHED) { cancelQuietly(waiting.login) }
    }
}
