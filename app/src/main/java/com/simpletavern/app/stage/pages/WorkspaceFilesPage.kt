package com.simpletavern.app.stage.pages

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.ui.Glyph
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.api.WorkspaceFileEntry
import com.simpletavern.core.data.MessageAttachmentReader
import com.simpletavern.core.model.AttachmentRef
import java.nio.file.NoSuchFileException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class WorkspaceFolder(val id: String, val name: String, val path: String = "/home") {
    fun parent() = if (path == "/") null else copy(path = path.substringBeforeLast('/').ifEmpty { "/" })
    fun child(name: String) = path.trimEnd('/') + "/" + name
}

/** Browse a workspace without changing the chat's mount or granting additional tools to its character. */
@Composable
fun WorkspaceFilesPage(core: SimpleTavernCore, chatId: String, onPick: (AttachmentRef) -> Unit, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var roots by remember(chatId) { mutableStateOf<List<WorkspaceFolder>?>(null) }
    var mounted by remember(chatId) { mutableStateOf<String?>(null) }
    var folder by remember(chatId) { mutableStateOf<WorkspaceFolder?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var entries by remember(folder) { mutableStateOf<List<WorkspaceFileEntry>?>(null) }
    var warning by remember(folder) { mutableStateOf<String?>(null) }
    var transfer by remember { mutableStateOf<Job?>(null) }
    var selected by remember(folder) { mutableStateOf<String?>(null) }
    val current = folder
    val busy = transfer != null
    LaunchedEffect(core, chatId, current, attempt) {
        warning = null
        entries = null
        try {
            if (current == null) {
                val (id, list) = withContext(Dispatchers.IO) {
                    core.getChat(chatId).sandboxId to core.listSandboxes().map { WorkspaceFolder(it.id, it.name) }
                }
                val initial = roots == null
                mounted = id
                roots = list
                if (initial) folder = list.find { it.id == id }
            } else {
                entries = withContext(Dispatchers.IO) { core.listWorkspaceFiles(current.id, current.path) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: NoSuchFileException) {
            // Some restored workspaces predate /home. The guest root is still browsable.
            if (current?.path == "/home") folder = current.parent() else warning = Attachments.problem(e)
        } catch (e: Exception) {
            warning = Attachments.problem(e)
        }
    }

    fun cancel() { transfer?.cancel() }
    fun add(file: WorkspaceFileEntry, mime: String) {
        if (current == null || transfer != null) return
        selected = file.name
        warning = null
        transfer = scope.launch {
            try {
                val ref = withContext(Dispatchers.IO) {
                    core.exportSandboxFileToChatAttachment(current.id, current.child(file.name), chatId, file.name, mime)
                }
                onPick(ref)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                warning = Attachments.problem(e)
            } finally {
                transfer = null
                selected = null
            }
        }
    }
    AttachmentSurface(current?.name ?: "工作区文件", current?.path ?: "选择文件不会切换会话的工作区",
        close = { cancel(); onClose() },
        back = if (current == null) null else ({ if (busy) cancel() else folder = current.parent() }),
    ) {
        if (current != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                LedgerButton("所有工作区", enabled = !busy) { folder = null }
                Spacer(Modifier.weight(1f))
                LedgerButton("刷新", enabled = !busy) { attempt++ }
            }
        }
        key(current) {
            LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 28.dp)) {
                val list = roots
                val files = entries
                when {
                    current == null && list != null -> {
                        if (list.isEmpty()) item { LedgerNote("还没有工作区。可在会话设置中创建工作区，或返回从设备选择文件。") }
                        items(list, key = { it.id }) { root ->
                            FileEntry(root.name, if (root.id == mounted) "当前会话使用中" else "浏览工作目录",
                                true, select = { folder = root }) { Glyph(R.drawable.ic_folder_input, Ledger.accent, 24) }
                        }
                    }
                    current != null && files != null -> {
                        if (files.isEmpty()) item { LedgerNote("此目录为空。可以返回上一级或切换工作区。") }
                        items(files, key = { it.name }) { file ->
                            val mime = remember(file.name) { Attachments.mimeOf(file.name) }
                            val reason = when {
                                file.isDirectory -> null
                                file.size == 0L -> "空文件"
                                (file.size ?: 0L) > MessageAttachmentReader.MAX_UPLOAD_FILE_BYTES -> "文件超过 256 MB"
                                !Attachments.supported(mime) -> "暂不支持此格式"
                                else -> null
                            }
                            val detail = if (file.isDirectory) "文件夹" else listOfNotNull(reason ?: mime, file.size?.let(::fileSize)).joinToString(" · ")
                            FileEntry(file.name, detail, !busy && reason == null, select = {
                                if (file.isDirectory) folder = current.copy(path = current.child(file.name))
                                else add(file, mime)
                            }) {
                                if (file.isDirectory) Glyph(R.drawable.ic_folder_input, Ledger.accent, 24)
                                else Glyph(R.drawable.ic_files, size = 24)
                            }
                        }
                    }
                    warning == null -> item { LedgerNote("正在读取工作区…") }
                }
            }
        }
        warning?.let { problem ->
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                BasicText(problem, style = Ledger.error, modifier = Modifier.weight(1f))
                LedgerButton("重试") { attempt++ }
            }
        }
        if (busy) Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicText("正在添加 $selected", style = Ledger.note, modifier = Modifier.weight(1f),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            LedgerButton("取消添加", onClick = ::cancel)
        }
    }
}
