package com.simpletavern.app.stage.pages

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.PersistableBundle
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.stage.session.ModelDirectoryContent
import com.simpletavern.core.api.ProviderOAuthStatus
import com.simpletavern.core.model.StError
import kotlinx.coroutines.*
import java.text.DateFormat
import java.util.Date
import kotlin.math.ceil

private fun Context.openWebPage(link: String): Boolean = try {
    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).addCategory(Intent.CATEGORY_BROWSABLE))
    true
} catch (_: Exception) { false }

@Composable
private fun ProtectLoginWindow() {
    val context = LocalContext.current
    DisposableEffect(context) {
        val window = generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>().firstOrNull()?.window
        val flag = WindowManager.LayoutParams.FLAG_SECURE
        val acquired = window != null && window.attributes.flags and flag == 0
        if (acquired) window?.addFlags(flag)
        onDispose { if (acquired) window?.clearFlags(flag) }
    }
}

@Composable
private fun WaitingPage(editor: AccountEditor, kind: AccountKind, attempt: PendingAccount) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var failed by remember(attempt) { mutableStateOf(false) }
    var copied by remember(attempt) { mutableStateOf(false) }
    var manual by remember(attempt) { mutableStateOf(kind == AccountKind.CODEX) }
    var callback by remember(attempt) { mutableStateOf("") }
    var now by remember(attempt) { mutableLongStateOf(System.currentTimeMillis()) }
    fun launchBrowser() {
        failed = !kind.accepts(attempt.link) || !context.openWebPage(attempt.link)
    }
    ProtectLoginWindow()
    LaunchedEffect(attempt, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (attempt.launch) {
                attempt.launch = false
                launchBrowser()
            }
            while (isActive && editor.pending === attempt) {
                now = System.currentTimeMillis()
                editor.poll(now)
                delay(1000)
            }
        }
    }
    LedgerPage("登录 ${kind.title}", editor.saved?.name, onClose = editor::cancel) {
        val remaining = ceil((attempt.expires - now).coerceAtLeast(0L) / 1000.0).toInt()
        LedgerSection(if (attempt.browser) "在浏览器中完成登录" else "在授权页输入设备码")
        if (attempt.browser) {
            LedgerNote(if (kind == AccountKind.CHATGPT) "授权后请返回此页，应用会自动检查登录结果。"
                else "旧版 Codex 授权后，浏览器可能显示无法访问本机地址。请复制地址栏的完整地址，回到这里提交。")
        } else {
            BasicText(attempt.code, Modifier.fillMaxWidth().padding(vertical = 12.dp)
                .background(Ledger.panel, RoundedCornerShape(14.dp)).padding(18.dp),
                style = Ledger.title.copy(color = Ledger.accent, fontFamily = FontFamily.Monospace, fontSize = 24.sp))
            LedgerNote("请核对服务和账号。设备码只用于你刚发起的登录，请勿分享。")
        }
        LedgerButtons {
            if (!attempt.browser) LedgerButton(if (copied) "已复制" else "复制设备码") {
                val clip = ClipData.newPlainText("设备码", attempt.code)
                clip.description.extras = PersistableBundle().also { it.putBoolean("android.content.extra.IS_SENSITIVE", true) }
                context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
                copied = true
            }
            LedgerButton(if (attempt.browser) "重新打开浏览器" else "打开授权页", selected = true) { launchBrowser() }
        }
        if (failed) BasicText("无法打开授权页，请检查系统浏览器。", style = Ledger.error)
        LedgerNote("等待授权 · 剩余 ${remaining / 60}:${(remaining % 60).toString().padStart(2, '0')}")
        editor.error?.let { BasicText(it, style = Ledger.error) }
        if (attempt.browser) {
            if (!manual) LedgerRow("没有自动返回？", "手动提交本次授权的回调地址") { manual = true }
            if (manual) {
                LedgerField("回调地址", callback, { callback = it.take(16_385) },
                    hint = "粘贴本次登录返回的完整地址", singleLine = true, password = true)
                LedgerNote("只在此处提交，地址中含有一次性授权信息。")
                LedgerButton("提交回调", enabled = !editor.busy && callback.isNotBlank(), selected = true) {
                    editor.submit(callback)
                    callback = ""
                }
            }
        }
        LedgerButton("取消登录", danger = true, onClick = editor::cancel)
    }
}

internal fun ProviderOAuthStatus?.accountLabel(): String = when {
    this == null -> "状态未知"
    !loggedIn -> "未登录"
    subscriptionAuthorized == false -> "需要订阅授权"
    needsRefresh -> "需要刷新"
    else -> "已登录"
}

private fun safeAccount(id: String): String {
    val domain = id.substringAfter('@', "")
    return if (domain.isNotBlank()) id.take(1) + "•••@" + domain.take(64)
        else if (id.length > 5) "••••" + id.takeLast(4) else "••••"
}

private fun percent(value: Double?) = value?.takeIf { it.isFinite() && it in 0.0..100.0 }
    ?.let { "${it.toString().removeSuffix(".0")}%" } ?: "未知"

@Composable
private fun SubscriptionUsage(editor: AccountEditor, kind: AccountKind) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val value = editor.usage
    var failed by remember(value) { mutableStateOf(false) }
    LaunchedEffect(editor, editor.status, lifecycle, editor.busy) {
        if (!editor.busy) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive && editor.signedIn) {
                editor.checkUsage()
                delay(60_000)
            }
        }
    }
    LedgerSection("订阅用量" + value?.plan?.let { " · $it" }.orEmpty())
    when {
        editor.usageFailed -> BasicText(if (value?.state == "available") "刷新失败，以下为上次查询结果。" else "暂时无法查询用量。", style = Ledger.error)
        value == null -> LedgerNote("正在读取…")
        value.state == "unsupported" || value.windows.isEmpty() -> LedgerNote("此连接暂不提供可核实的订阅额度。",
            Modifier.semantics(mergeDescendants = true) { })
    }
    value?.windows?.forEach { window ->
        LedgerRow(window.label.ifBlank { window.id },
            "剩余 ${percent(window.remainingPercent)}" + window.usedPercent?.let { " · 已用 ${percent(it)}" }.orEmpty() +
                window.resetsAt?.let { "\n重置时间 $it" }.orEmpty())
    }
    LedgerButtons {
        val link = value?.manageUrl?.takeIf { kind.accepts(it, management = true) }
        if (link != null) LedgerButton("管理订阅") { failed = !context.openWebPage(link) }
        LedgerButton("刷新用量", enabled = !editor.busy && !editor.checkingUsage) {
            scope.launch { editor.checkUsage(manual = true) }
        }
    }
    if (failed) BasicText("无法打开管理页，请检查系统浏览器。", style = Ledger.error)
}

private enum class AccountAction(val prompt: String, val confirm: String) {
    SignOut("仅移除本机这个预设的授权，保留模型和会话。", "确认退出"),
    Delete("移除这个预设及其本机授权，此操作无法撤销。", "确认删除"),
    Test("使用已保存的预设发送一条测试请求，可能消耗订阅额度。", "发送测试")
}

@Composable
internal fun ProviderAccountPage(editor: AccountEditor) {
    val kind = editor.kind
    if (kind == null) {
        LedgerPage("订阅登录", "新建独立的模型预设", editor::close) {
            LedgerSection("选择服务")
            AccountKind.entries.forEach { account ->
                LedgerRow(account.title, account.description) { editor.choose(account) }
            }
            LedgerNote("已有账号预设可在模型列表中点「账号」管理。")
        }
        return
    }
    val waiting = editor.pending
    if (waiting != null) {
        WaitingPage(editor, kind, waiting)
        return
    }
    var confirm by remember(editor) { mutableStateOf<AccountAction?>(null) }
    var directory by remember(editor) { mutableStateOf(false) }
    var protocols by remember(editor) { mutableStateOf(false) }
    var relogin by remember(editor, editor.signedIn) { mutableStateOf(false) }
    val saved = editor.saved
    val status = editor.status
    val fields = editor.fields
    val ready = !editor.busy
    fun request(action: AccountAction) { if (ready) confirm = action }
    val close: () -> Unit = { if (ready || editor.checkingStatus || editor.starting) editor.close() }
    LedgerPage(kind.title, if (saved == null) "新建账号预设" else "账号与模型", close,
        dirty = ready && editor.dirty, onSave = editor::save) {
        if (editor.busy) LedgerNote(when {
            editor.starting -> "正在请求授权…"
            editor.checkingStatus -> "正在读取登录状态…"
            else -> "正在处理…"
        })
        editor.message?.let { LedgerNote(it) }
        editor.error?.let { BasicText(it, Modifier.padding(4.dp), Ledger.error) }
        LedgerField("预设名称", fields.name, { editor.update(fields.copy(name = it)) }, kind.title, singleLine = true)
        LedgerSection("账号")
        if (saved != null) {
            val identity = status?.accountId?.takeIf { editor.signedIn && it.isNotBlank() }?.let { " · ${safeAccount(it)}" }.orEmpty()
            val expires = status?.expiresAt?.takeIf { it > 0 }?.let {
                "授权有效期至 " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(it))
            }
            LedgerRow(status.accountLabel() + identity, when {
                status?.subscriptionAuthorized == false -> "未授予订阅权限，请重新登录。"
                status?.needsRefresh == true -> "授权即将过期或已过期，可尝试刷新。"
                editor.signedIn -> expires
                else -> kind.description
            })
        }
        if (!editor.usable || relogin) {
            if (saved != null && status == null && ready) LedgerButton("重新读取", onClick = editor::readStatus)
            if (kind == AccountKind.GROK && !editor.signedIn) LedgerField("公开客户端 ID（可选）", fields.client,
                { editor.update(fields.copy(client = it)) }, "留空使用内置客户端", singleLine = true)
            LedgerNote(when (kind) {
                AccountKind.CHATGPT -> editor.backend.core.getChatGPTSubscriptionNotice()
                AccountKind.GROK -> "使用 xAI 设备授权，模型访问取决于账号权限。"
                AccountKind.COPILOT -> "使用 GitHub.com 设备授权。此兼容连接的可用性取决于账号与服务。"
                AccountKind.CODEX -> "兼容旧版 Codex 连接。新建 ChatGPT 订阅连接时，请优先选择 ChatGPT。"
            })
            if (editor.signedIn) LedgerNote("更换账号前，请先退出当前登录。")
            val prefix = if (editor.dirty) "保存并" else ""
            LedgerButtons {
                if (kind.device) LedgerButton(prefix + "设备码登录", enabled = ready, selected = true) { editor.start(false) }
                if (kind.browser) LedgerButton(prefix + "浏览器登录", enabled = ready, selected = !kind.device) { editor.start(true) }
            }
            if (editor.dirty) LedgerNote("登录前仅保存这个预设。取消授权后可继续编辑。")
        }
        if (editor.signedIn) {
            LedgerButtons {
                LedgerButton("刷新授权", enabled = ready, onClick = editor::refresh)
                if (editor.usable) LedgerButton(if (relogin) "收起登录" else "重新登录", enabled = ready) {
                    relogin = !relogin
                    confirm = null
                }
                LedgerButton("退出登录", enabled = ready, danger = true) { request(AccountAction.SignOut) }
            }
            if (confirm == AccountAction.SignOut) AccountConfirmation(editor, AccountAction.SignOut) { confirm = null }
            SubscriptionUsage(editor, kind)
        }
        LedgerSection("模型")
        LedgerField("模型 ID", fields.models, { editor.update(fields.copy(models = it)) }, "每行一个，第一行为默认模型")
        if (kind == AccountKind.CODEX) LedgerNote("旧版 Codex 需要手动填写模型 ID。")
        else if (!editor.usable) LedgerNote("可以先登录，再拉取账号可用的模型。")
        else if (saved != null) LedgerButtons {
            LedgerButton("拉取模型列表", enabled = ready) { directory = true }
        }
        if (kind == AccountKind.COPILOT) {
            LedgerRow("请求协议", copilotProtocols[fields.copilotProtocol] ?: "沿用原预设") { protocols = !protocols }
            androidx.compose.animation.AnimatedVisibility(protocols) {
                Column {
                    LedgerButtons {
                        copilotProtocols.forEach { (id, label) ->
                            LedgerButton(label, enabled = ready, selected = id == fields.copilotProtocol) {
                                editor.update(fields.copy(copilotProtocol = id))
                            }
                        }
                    }
                    LedgerNote("自动选择会按模型名称匹配协议，无法判断时沿用 Chat。")
                }
            }
            LedgerNote("GitHub Copilot · 由账号确定服务地址")
        } else LedgerNote("Responses · " + kind.base.substringAfter("://").substringBefore('/'))
        if (saved != null) {
            LedgerSection("管理预设")
            LedgerButtons {
                if (editor.usable && saved.models.isNotEmpty())
                    LedgerButton("测试连接", enabled = ready && !editor.dirty) { request(AccountAction.Test) }
                LedgerButton("复制一份", enabled = ready && !editor.dirty, onClick = editor::copy)
                LedgerButton("删除预设", enabled = ready, danger = true) { request(AccountAction.Delete) }
            }
            if (editor.dirty) LedgerNote("保存修改后可以测试或复制预设。")
            confirm?.takeUnless { it == AccountAction.SignOut }?.let { action ->
                AccountConfirmation(editor, action) { confirm = null }
            }
        }
    }
    if (directory && saved != null && editor.usable) Dialog(onDismissRequest = { directory = false }) {
        ModelDirectoryContent(fields.models, load = { token ->
            try {
                editor.backend.check(saved)
                editor.backend.core.listProviderModels(saved.id, pageToken = token)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { throw StError.Validation("模型列表暂不可用，请检查登录状态或手动填写。") }
        }, onApply = { editor.update(fields.copy(models = it)); directory = false }, onDismiss = { directory = false })
    }
}

@Composable
private fun AccountConfirmation(editor: AccountEditor, action: AccountAction, dismiss: () -> Unit) {
    BackHandler(onBack = dismiss)
    LedgerNote(action.prompt)
    LedgerButtons {
        LedgerButton("取消", onClick = dismiss)
        LedgerButton(action.confirm, danger = action != AccountAction.Test, enabled = !editor.busy) {
            dismiss()
            when (action) {
                AccountAction.SignOut -> editor.logout()
                AccountAction.Delete -> editor.delete()
                AccountAction.Test -> editor.testConnection()
            }
        }
    }
}
