package com.simpletavern.app.stage.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.core.llm.ProviderHttpOptions
import com.simpletavern.core.model.StError
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** Read the same two public-header layers as ProviderHeaderSettings. Never convert a
 * credential reference into a literal or flatten an imported model-specific overlay. */
internal object AdvancedConnection {
    private const val MAX_SIZE = 60 * 1024
    private val layers = listOf("headers", "customHeaders")
    private val tokenKeys = listOf("max_token_field", "maxTokenField")
    private val fields = setOf("max_tokens", "max_completion_tokens")
    private val secret = Regex("""(?i)(?:^(?:bearer|basic)\s+\S+|\bsk-[\w-]{8,}|(?:^|[?&])(?:key|token|api[-_]?key)=\S+)""")

    private fun validate(name: String, value: String, line: Int) {
        if (ProviderHttpOptions.sensitive(name) || secret.containsMatchIn(value))
            throw StError.Validation("第 $line 行可能含有凭据。请把密钥填入 API Key。")
        try {
            ProviderHttpOptions.validateHeader(name, value)
        } catch (_: StError.Validation) {
            throw StError.Validation("第 $line 行格式无效。请使用英文标点和可打印字符，避开系统管理的请求头。")
        }
    }

    fun parseHeaders(text: String): Map<String, String> {
        if (text.length > 65_536) throw StError.Validation("请求头文本过长。请缩短后重试。")
        val result = linkedMapOf<String, String>()
        val names = mutableSetOf<String>()
        text.lineSequence().forEachIndexed { i, raw ->
            val line = raw.trim(' ', '\t')
            if (line.isEmpty()) return@forEachIndexed
            val split = line.indexOf(':')
            if (split <= 0) throw StError.Validation("第 ${i + 1} 行需要名称、英文冒号和内容。")
            val name = line.take(split).trim(' ', '\t')
            val value = line.substring(split + 1).trim(' ', '\t')
            validate(name, value, i + 1)
            if (!names.add(name.lowercase(Locale.ROOT)))
                throw StError.Validation("第 ${i + 1} 行的请求头名称重复，名称不区分大小写。")
            result[name] = value
            if (result.size > 64) throw StError.Validation("最多可添加 64 个请求头。")
        }
        if (result.entries.sumOf { it.key.length + it.value.length + 4 } > MAX_SIZE ||
            JSONObject(result).toString().toByteArray().size > 65_536)
            throw StError.Validation("请求头总长度超限。请缩短后重试。")
        return result
    }

    private class Existing {
        val text = mutableListOf<String>()
        val names = mutableSetOf<String>()
        val reserved = mutableSetOf<String>()
        val references = linkedMapOf<String, JSONObject>()
    }

    private fun read(config: JSONObject?): Existing {
        val existing = Existing()
        fun add(name: String, source: Any, model: Boolean) {
            val key = name.lowercase(Locale.ROOT)
            val descriptor = source as? JSONObject
            val referenced = descriptor != null && !descriptor.isNull("credentialId")
            if (model || referenced) {
                existing.reserved.add(key)
                if (!model) {
                    require(existing.names.add(key))
                    existing.references[name] = requireNotNull(descriptor)
                }
                return
            }
            require(existing.names.add(key))
            val literal = (descriptor?.opt("value") ?: source) as? String ?: error("Unsupported header")
            validate(name, literal, existing.text.size + 1)
            existing.text.add("$name: $literal")
        }
        fun layer(container: JSONObject, model: Boolean) {
            for (field in layers) {
                if (container.isNull(field)) continue
                when (val headers = container.get(field)) {
                    is JSONObject -> headers.keys().forEach { add(it, headers.get(it), model) }
                    is JSONArray -> for (i in 0 until headers.length()) {
                        val row = headers.getJSONObject(i)
                        add(row.text("name").ifBlank { row.text("key") }, row, model)
                    }
                    else -> error("Unsupported headers")
                }
            }
        }
        config?.let {
            layer(it, false)
            it.optJSONObject("selectedModel")?.let { model -> layer(model, true) }
        }
        return existing
    }

    /** A copy cannot borrow the source provider's secret slots. Keep ordinary headers. */
    fun detachReferences(config: JSONObject) {
        for (layer in listOfNotNull(config, config.optJSONObject("selectedModel"))) {
            val plain = headersText(layer)
            for (field in layers) layer.remove(field)
            if (plain.isNotEmpty()) layer.put("headers", JSONObject(parseHeaders(plain)))
        }
        config.remove("sourceProviderId")
        config.remove("credentialId")
    }

    fun editable(config: JSONObject?): Boolean = runCatching { read(config) }.isSuccess
    fun hasProtectedHeaders(config: JSONObject): Boolean = runCatching { read(config).reserved.isNotEmpty() }.getOrDefault(true)
    fun headersText(config: JSONObject?): String = runCatching { read(config).text.joinToString("\n") }.getOrDefault("")

    /** Explicit overrides only. Empty follows the provider, including the legacy limit alias. */
    fun maxTokenField(config: JSONObject?): String {
        if (config == null) return ""
        for (obj in listOfNotNull(config.optJSONObject("generationConfig"), config)) {
            for (key in tokenKeys) if (!obj.isNull(key)) return obj.text(key).takeIf { it in fields }.orEmpty()
        }
        return ""
    }

    fun apply(config: JSONObject, headers: String?, maxTokenField: String?) {
        if (!maxTokenField.isNullOrEmpty() && maxTokenField !in fields) throw StError.Validation("请选择有效的输出长度字段。")
        if (headers != null) {
            val existing = runCatching { read(config) }.getOrElse { throw StError.Validation("保留导入的请求头，请在原来源修改。") }
            if (headers != existing.text.joinToString("\n")) {
                val values = parseHeaders(headers)
                if (values.keys.any { it.lowercase(Locale.ROOT) in existing.reserved })
                    throw StError.Validation("名称与凭据或模型专属请求头重复，请换一个名称。")
                if (values.size + existing.reserved.size > 64) throw StError.Validation("请求头总数不能超过 64 个。")
                val result = JSONObject(values)
                existing.references.forEach { (name, descriptor) -> result.put(name, descriptor) }
                if (result.toString().toByteArray().size > 65_536) throw StError.Validation("请求头总长度超限。请缩短后重试。")
                config.remove("customHeaders")
                if (result.length() == 0) config.remove("headers") else config.put("headers", result)
            }
        }
        if (maxTokenField != null) {
            val nested = config.optJSONObject("generationConfig")
            for (obj in listOfNotNull(config, nested)) tokenKeys.forEach { obj.remove(it) }
            if (maxTokenField.isNotEmpty()) {
                // GenerationParameters normalizes nested options last. Override an implicit
                // max_completion_tokens selection there as well without altering the limit.
                val target = if (nested != null && !nested.isNull("max_completion_tokens")) nested else config
                target.put("maxTokenField", maxTokenField)
            }
        }
    }
}

@Composable
internal fun AdvancedConnectionFields(
    protocol: String?,
    headers: String,
    onHeaders: (String) -> Unit,
    maxTokenField: String,
    onMaxTokenField: (String) -> Unit,
    editable: Boolean = true,
    protectedHeaders: Boolean = false,
) {
    var open by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val canSelect = protocol.isNullOrBlank() || protocol in setOf("openai_compatible_chat", "auto", "openai_compatible", "openai")
    val status = remember(headers) {
        try { ModelSettings.parseHeaders(headers).size to null }
        catch (e: StError.Validation) { 0 to e.message }
    }
    val headerSummary = when {
        !editable -> "保留来源请求头"
        status.second != null -> "请检查请求头"
        status.first == 0 -> "自定义请求头"
        else -> "${status.first} 个请求头"
    }
    val fieldSummary = if (!canSelect) "按协议发送" else maxTokenField.ifBlank { "输出长度字段" }
    Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
            .clickable(role = Role.Button) { focus.clearFocus(); open = !open }
            .heightIn(min = 48.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                BasicText("高级连接", style = Ledger.body)
                if (!open) BasicText("$headerSummary · $fieldSummary",
                    style = if (status.second == null) Ledger.note else Ledger.error)
            }
            BasicText(if (open) "收起" else "展开", style = Ledger.action, modifier = Modifier.padding(start = 8.dp))
        }
        AnimatedVisibility(open, enter = expandVertically(tween(160)) + fadeIn(tween(125)),
            exit = shrinkVertically(tween(135)) + fadeOut(tween(100))) {
            Column(Modifier.fillMaxWidth()) {
                BasicText("输出长度字段", style = Ledger.label, modifier = Modifier.padding(top = 6.dp))
                if (canSelect) {
                    LedgerButtons {
                        for (field in listOf("", "max_tokens", "max_completion_tokens")) {
                            val active = field == maxTokenField
                            Box(Modifier.semantics { selected = active }) {
                                LedgerButton(field.ifEmpty { "跟随默认" }, selected = active) {
                                    focus.clearFocus()
                                    onMaxTokenField(field)
                                }
                            }
                        }
                    }
                    LedgerNote("仅影响 OpenAI 兼容的 Chat 请求。部分推理模型要求 max_completion_tokens。长度数值在会话参数里设置。")
                } else LedgerNote(when (protocol) {
                    "openai_responses" -> "Responses 固定使用 max_output_tokens。"
                    "gemini_generate_content" -> "Gemini 固定使用 maxOutputTokens。"
                    "bedrock_converse" -> "Bedrock Converse 使用 maxTokens。"
                    else -> "当前协议使用 max_tokens。"
                })
                if (editable) {
                    BasicText("自定义请求头", style = Ledger.label, modifier = Modifier.padding(top = 10.dp, bottom = 6.dp))
                    BasicTextField(value = headers, onValueChange = onHeaders, maxLines = 8,
                        textStyle = Ledger.body, cursorBrush = SolidColor(Ledger.accent),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        modifier = Modifier.fillMaxWidth().background(Ledger.field, RoundedCornerShape(10.dp))
                            .heightIn(min = 72.dp).padding(12.dp).semantics { contentDescription = "自定义请求头" },
                        decorationBox = { input ->
                            Box {
                                if (headers.isEmpty()) BasicText("X-Title: SimpleTavern", style = Ledger.body.copy(color = Ledger.muted))
                                input()
                            }
                        })
                    status.second?.let { BasicText(it, style = Ledger.error, modifier = Modifier.padding(top = 4.dp)) }
                    LedgerNote("每行一个，用英文冒号分隔。这里保存明文，请勿填写密钥或 Cookie。")
                    if (protectedHeaders) LedgerNote("凭据引用和模型专属请求头会单独保留。")
                } else LedgerNote("当前请求头包含特殊配置。保留来源内容，避免覆盖凭据。")
            }
        }
    }
}
