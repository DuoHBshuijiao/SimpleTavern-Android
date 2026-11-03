package com.simpletavern.app.stage.pages

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.FullEditor
import com.simpletavern.app.stage.ledger.Ledger
import com.simpletavern.app.stage.ledger.LedgerButton
import com.simpletavern.app.stage.ledger.LedgerButtons
import com.simpletavern.app.stage.ledger.LedgerConfirm
import com.simpletavern.app.stage.ledger.LedgerField
import com.simpletavern.app.stage.ledger.LedgerNote
import com.simpletavern.app.stage.ledger.LedgerPage
import com.simpletavern.app.stage.ledger.LedgerRow
import com.simpletavern.app.stage.ledger.LedgerSection
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.UserPersona
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID

/** What the Persona page is opened for. */
sealed interface PersonaFor {
    /** The list and the default, from the settings page. */
    data object Manage : PersonaFor
    /** Who the player is in session [chatId] (feature P05); [played] when it already has messages. */
    data class Session(val chatId: String, val characterId: String, val title: String, val played: Boolean) : PersonaFor
    /** A new session of character [characterId] as one of them. */
    data class NewSession(val characterId: String) : PersonaFor
}

/** The writes behind the Persona page, apart from it so they can be tested without a screen. */
object PersonaActions {
    /** [id] becomes the default for sessions that name none, and the one new sessions start with. */
    suspend fun setDefault(core: SimpleTavernCore, id: String?) {
        core.saveSettings(core.getSettings().copy(selectedPersonaId = id))
    }

    /**
     * Session [chatId] goes on as [id] (the desktop's 「继续对话」). Messages already sent keep the name they were
     * sent under: each player message carries its sender. [id] becomes the default too, as on the desktop.
     */
    suspend fun bind(core: SimpleTavernCore, chatId: String, id: String) {
        val chat = core.getChat(chatId)
        if (chat.userPersonaId != id) core.saveChat(chat.copy(userPersonaId = id, updatedAt = Instant.now().toString()))
        setDefault(core, id)
    }

    /** A new session of [characterId] played as [id] (the desktop's 「新建会话」); its id. */
    suspend fun newSession(core: SimpleTavernCore, characterId: String, id: String, title: String = "新对话"): String {
        setDefault(core, id)
        return core.createChat(characterId, title, userPersonaId = id).id
    }

    /** A new Persona, or [base] edited; saved and returned. */
    suspend fun save(core: SimpleTavernCore, base: UserPersona?, name: String, description: String): UserPersona {
        val now = Instant.now().toString()
        val p = (base ?: UserPersona(UUID.randomUUID().toString().replace("-", ""), name, createdAt = now, updatedAt = now))
            .copy(name = name.trim(), description = description.trim(), updatedAt = now)
        core.savePersona(p)
        return p
    }
}

/**
 * Personas (features P01–P05): every one with the default marked; tapped, it opens its buttons. Opened for a
 * session it also says which one plays there and switches it; opened for a new session it starts one.
 * [onOpen] asks the stage to open a session just made.
 */
@Composable
fun PersonaPage(core: SimpleTavernCore, purpose: PersonaFor, onClose: () -> Unit, onOpen: (chatId: String) -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var personas by remember { mutableStateOf<List<UserPersona>?>(null) }
    var avatars by remember { mutableStateOf<Map<String, ImageBitmap>>(emptyMap()) }
    var defaultId by remember { mutableStateOf<String?>(null) }
    var sessionId by remember { mutableStateOf<String?>(null) }
    var open by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<UserPersona?>(null) }
    var creating by remember { mutableStateOf(false) }
    var switching by remember { mutableStateOf<UserPersona?>(null) }
    var deleting by remember { mutableStateOf<String?>(null) }
    var line by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(refresh) {
        runCatching {
            withContext(Dispatchers.IO) {
                Triple(core.listPersonas(), core.getSettings().selectedPersonaId, (purpose as? PersonaFor.Session)?.let { core.getChat(it.chatId).userPersonaId })
            }
        }.onSuccess { (list, d, s) -> personas = list; defaultId = d; sessionId = s }
            .onFailure { e -> line = (e.message ?: "读不出身份") to true }
        // The names first; the avatars as they are read.
        for (p in personas.orEmpty()) {
            val path = p.avatarRelativePath ?: continue
            withContext(Dispatchers.IO) { thumbnail(core, path) }?.let { avatars = avatars + (p.id to it) }
        }
    }
    fun work(done: String? = null, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            line = runCatching { withContext(Dispatchers.IO) { block() }; done?.let { it to false } }
                .getOrElse { e -> (e.message ?: e.javaClass.simpleName) to true }
            busy = false
            refresh++
        }
    }

    if (editing != null || creating) {
        PersonaEdit(core, editing, onClose = { editing = null; creating = false; refresh++ })
        return
    }

    val title = when (purpose) {
        PersonaFor.Manage -> "身份"
        is PersonaFor.Session -> "这一局的身份"
        is PersonaFor.NewSession -> "用哪个身份开一局"
    }
    val current = (purpose as? PersonaFor.Session)?.let { sessionId ?: defaultId }
    LedgerPage(title, when (purpose) {
        PersonaFor.Manage -> "「默认」是新开的一局用的身份"
        is PersonaFor.Session -> "现在是：" + (personas?.firstOrNull { it.id == current }?.name ?: "未指定")
        is PersonaFor.NewSession -> "点一个身份，就用它开新的一局"
    }, onClose) {
        line?.let { (text, bad) -> BasicText(text, style = if (bad) Ledger.error else Ledger.note, modifier = Modifier.padding(top = 6.dp)) }
        switching?.let { p ->
            val s = purpose as PersonaFor.Session
            LedgerNote("这一局已经有对话了。换成「${p.name}」继续，还是用它新开一局？已经发出的消息仍署原来的名字。")
            LedgerButtons {
                LedgerButton("仍然继续") { switching = null; work("这一局换成了「${p.name}」") { PersonaActions.bind(core, s.chatId, p.id) } }
                LedgerButton("新建会话") {
                    switching = null
                    work { val id = PersonaActions.newSession(core, s.characterId, p.id, "${s.title}（新建会话）"); withContext(Dispatchers.Main) { onOpen(id) } }
                }
                LedgerButton("算了") { switching = null }
            }
        }
        LedgerSection("全部身份")
        val list = personas
        if (list == null) LedgerNote("正在读身份…") else if (list.isEmpty()) LedgerNote("还没有身份。")
        for (p in list.orEmpty()) {
            val tags = listOfNotNull("默认".takeIf { p.id == defaultId }, "这一局".takeIf { p.id == current })
            Row(verticalAlignment = Alignment.CenterVertically) {
                avatars[p.id]?.let { Avatar(it, 40) }
                androidx.compose.foundation.layout.Box(Modifier.weight(1f).padding(start = if (avatars[p.id] != null) 10.dp else 0.dp)) {
                    LedgerRow(p.name + if (tags.isEmpty()) "" else "　· " + tags.joinToString(" · "),
                        p.description.lineSequence().firstOrNull()?.take(40)?.ifBlank { null }, picked = open == p.id) {
                        when (purpose) {
                            is PersonaFor.NewSession -> work { val id = PersonaActions.newSession(core, purpose.characterId, p.id); withContext(Dispatchers.Main) { onOpen(id) } }
                            else -> open = if (open == p.id) null else p.id
                        }
                    }
                }
            }
            if (open == p.id) {
                if (deleting == p.id) {
                    LedgerConfirm("删除身份「${p.name}」？已经发出的消息仍署这个名字。", yes = "删除",
                        onYes = { deleting = null; open = null; work("已删除") { core.deletePersona(p.id, core.getPersona(p.id).updatedAt); if (defaultId == p.id) PersonaActions.setDefault(core, null) } },
                        onNo = { deleting = null })
                } else LedgerButtons {
                    if (purpose is PersonaFor.Session && p.id != current) LedgerButton("这一局用它", enabled = !busy) {
                        if (purpose.played) switching = p else work("这一局换成了「${p.name}」") { PersonaActions.bind(core, purpose.chatId, p.id) }
                    }
                    if (p.id != defaultId) LedgerButton("设为默认", enabled = !busy) { work("默认身份：${p.name}") { PersonaActions.setDefault(core, p.id) } }
                    LedgerButton("编辑", enabled = !busy) { editing = p }
                    LedgerButton("删除…", danger = true, enabled = !busy) { deleting = p.id }
                }
            }
        }
        LedgerButtons { LedgerButton("新建身份", enabled = !busy) { creating = true } }
        LedgerNote("身份的名字会替换提示词里的 {{user}}；描述会写进提示词。")
    }
}

/** Writing one Persona: name, description, avatar. A new one is saved before its avatar can be set. */
@Composable
private fun PersonaEdit(core: SimpleTavernCore, start: UserPersona?, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var persona by remember { mutableStateOf(start) }
    var name by remember { mutableStateOf(start?.name.orEmpty()) }
    var description by remember { mutableStateOf(start?.description.orEmpty()) }
    var avatar by remember { mutableStateOf<ImageBitmap?>(null) }
    var full by remember { mutableStateOf(false) }
    var line by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var busy by remember { mutableStateOf(false) }
    val dirty = name != persona?.name.orEmpty() || description != persona?.description.orEmpty()
    LaunchedEffect(persona?.avatarRelativePath) {
        avatar = persona?.avatarRelativePath?.let { withContext(Dispatchers.IO) { thumbnail(core, it) } }
    }
    fun work(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            runCatching { block() }.onFailure { e -> line = (e.message ?: e.javaClass.simpleName) to true }
            busy = false
        }
    }
    fun save() {
        if (name.isBlank()) { line = "身份至少要有个名字。" to true; return }
        work { persona = withContext(Dispatchers.IO) { PersonaActions.save(core, persona?.let { core.getPersona(it.id) }, name, description) }; line = "已保存" to false }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        if (name.isBlank()) { line = "先写名字，再放头像。" to true; return@rememberLauncherForActivityResult }
        work {
            persona = withContext(Dispatchers.IO) {
                val p = persona?.takeIf { !dirty } ?: PersonaActions.save(core, persona?.let { core.getPersona(it.id) }, name, description)
                val (file, mime) = describe(context, uri)
                core.setPersonaAvatar(p.id, uri, file, mime)
                core.getPersona(p.id)
            }
        }
    }

    if (full) {
        FullEditor("身份描述", description, onDone = { description = it; full = false }, onClose = { full = false }, saveLabel = "写好了")
        return
    }
    LedgerPage(if (persona == null) "新身份" else name.ifBlank { "身份" }, null, onClose, dirty = dirty, onSave = { save() }) {
        line?.let { (text, bad) -> BasicText(text, style = if (bad) Ledger.error else Ledger.note, modifier = Modifier.padding(top = 6.dp)) }
        LedgerField("名称", name, { name = it }, hint = "你在故事里的名字", singleLine = true)
        LedgerField("描述", description, { description = it }, hint = "外貌、身份、和角色的关系…", onExpand = { full = true })
        LedgerSection("头像")
        avatar?.let { Avatar(it, 96) } ?: LedgerNote("还没有头像。")
        LedgerButtons {
            LedgerButton(if (avatar == null) "选一张图…" else "换一张…", enabled = !busy) { picker.launch(arrayOf("image/*")) }
            if (avatar != null) LedgerButton("去掉头像", enabled = !busy) {
                work { persona = withContext(Dispatchers.IO) { core.clearPersonaAvatar(persona!!.id) } }
            }
        }
        LedgerButtons { LedgerButton(if (busy) "正在保存…" else "保存", enabled = !busy && (dirty || persona == null)) { save() } }
    }
}

@Composable
private fun Avatar(image: ImageBitmap, sizeDp: Int) {
    Image(image, null, contentScale = ContentScale.Crop, modifier = Modifier
        .size(sizeDp.dp)
        .clip(RoundedCornerShape(4.dp))
        .border(1.dp, Ledger.ink.copy(alpha = 0.3f), RoundedCornerShape(4.dp)))
}

/** A small decode of the avatar at [path], or null when it cannot be read. */
private suspend fun thumbnail(core: SimpleTavernCore, path: String): ImageBitmap? = runCatching {
    val file = core.getAvatarFile(path)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 256) sample *= 2
    BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
}.getOrNull()

/** The picked file's name and type, as the backend wants them for the copy it keeps. */
private fun describe(context: Context, uri: Uri): Pair<String, String> {
    val resolver = context.contentResolver
    val mime = resolver.getType(uri) ?: "image/png"
    val name = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull() ?: "avatar.${mime.substringAfter('/', "png")}"
    return name to mime
}
