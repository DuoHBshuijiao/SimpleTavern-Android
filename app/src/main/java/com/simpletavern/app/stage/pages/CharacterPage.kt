package com.simpletavern.app.stage.pages

import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import com.simpletavern.core.model.MvuValidation
import androidx.compose.ui.unit.dp
import com.simpletavern.app.stage.ledger.FullEditor
import com.simpletavern.app.stage.ledger.Ledger
import com.simpletavern.app.stage.ledger.LedgerButton
import com.simpletavern.app.stage.ledger.LedgerButtons
import com.simpletavern.app.stage.ledger.LedgerConfirm
import com.simpletavern.app.stage.ledger.LedgerField
import com.simpletavern.app.stage.ledger.LedgerNote
import com.simpletavern.app.stage.ledger.LedgerPage
import com.simpletavern.app.stage.ledger.LedgerSection
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.model.CharacterCard
import com.simpletavern.core.model.PromptInjection
import com.simpletavern.core.data.BookListing
import com.simpletavern.app.stage.ledger.LedgerRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

/**
 * A character card's fields as the desktop editor names them (CharacterEditorModal.vue), and the world books bound
 * to it, which its new sessions use. [CharacterForm.apply] preserves group and independently saved regex settings.
 */
data class CharacterDraft(
    val name: String = "",
    val description: String = "",
    val personality: String = "",
    val scenario: String = "",
    val systemPrompt: String = "",
    val firstMessage: String = "",
    /** 额外首句: other openings a new session can start from. */
    val extraFirstMessages: List<String> = emptyList(),
    val exampleDialogue: String = "",
    /** The world books bound to the card, in order. */
    val worldBooks: List<String> = emptyList(),
    val openingDrafts: List<String> = emptyList(),
    /** Extra desktop fields on individual entries, including duplicate greetings. */
    internal val openingFields: Map<Pair<Boolean, Int>, String> = emptyMap(),
    /** Null on older drafts leaves the existing state configuration intact. */
    val state: CharacterStateDraft? = null,
) {
    internal val openings: List<Opening> get() =
        extraFirstMessages.mapIndexed { i, text -> Opening(text, true, openingFields[true to i]) } +
            openingDrafts.mapIndexed { i, text -> Opening(text, false, openingFields[false to i]) }

    internal fun withOpenings(entries: List<Opening>): CharacterDraft {
        val messages = mutableListOf<String>()
        val drafts = mutableListOf<String>()
        val fields = mutableMapOf<Pair<Boolean, Int>, String>()
        for (entry in entries) {
            val texts = if (entry.chip) messages else drafts
            entry.fields?.let { fields[entry.chip to texts.size] = it }
            texts += entry.text
        }
        return copy(extraFirstMessages = messages, openingDrafts = drafts, openingFields = fields)
    }

    /** Keep the source fields with their own row when it moves between the two sections. */
    internal fun changeOpening(index: Int, entry: Opening?): CharacterDraft {
        val rows = openings.toMutableList()
        when {
            entry == null -> rows.removeAt(index)
            index == rows.size -> rows += entry
            else -> rows[index] = entry
        }
        return withOpenings(rows)
    }
}

/** Only chips appear in the opening picker for new conversations. */
internal data class Opening(val text: String, val chip: Boolean, val fields: String? = null)
internal data class CharacterOpeningEdit(val index: Int, val entry: Opening)

/** Between a stored card and the page's draft. */
object CharacterForm {
    fun draftOf(c: CharacterCard): CharacterDraft {
        val extra = runCatching { JSONObject(c.extraJson ?: "{}").optJSONArray("extraFirstMessageEntries") }.getOrNull()
        val alternates = buildList {
            if (extra != null) for (i in 0 until extra.length()) {
                val o = extra.optJSONObject(i) ?: continue
                val text = o.opt("text") as? String ?: continue
                if (text.isBlank()) continue
                val chip = o.optBoolean("chip", true)
                o.remove("text")
                o.remove("chip")
                add(Opening(text, chip, if (o.length() == 0) null else o.toString()))
            }
        }
        return CharacterDraft(c.name, c.description, c.personality, c.scenario, c.systemPrompt, c.firstMessage,
            exampleDialogue = c.exampleDialogue, worldBooks = c.attachedWorldBookIds,
            state = CharacterStateDraft(c)).withOpenings(alternates)
    }

    /** [base] (or a new card) with the draft's fields; the rest of the card, unknown extra fields included, stays. */
    fun apply(base: CharacterCard?, d: CharacterDraft, now: String = Instant.now().toString()): CharacterCard {
        val card = base ?: CharacterCard(id = UUID.randomUUID().toString().replace("-", ""), createdAt = now, updatedAt = now)
        val state = d.state ?: CharacterStateDraft(card)
        return card.copy(
            name = d.name.trim(),
            mvuEnabled = state.enabled,
            mvuMode = state.mode,
            mvuDirective = state.directive?.takeUnless { it.isBlank() && it != card.mvuDirective },
            initialStateTablesJson = state.initialJson,
            description = d.description.trim(),
            personality = d.personality.trim(),
            scenario = d.scenario.trim(),
            systemPrompt = d.systemPrompt.trim(),
            firstMessage = d.firstMessage.trim(),
            exampleDialogue = d.exampleDialogue.trim(),
            attachedWorldBookIds = d.worldBooks.distinct(),
            extraJson = withExtraFirst(base, d.openings),
            updatedAt = now,
        )
    }

    private fun withExtraFirst(base: CharacterCard?, entries: List<Opening>): String? {
        val kept = entries.filter { it.text.isNotBlank() }
        if (kept == base?.let { draftOf(it).openings }.orEmpty()) return base?.extraJson
        val root = JSONObject(base?.extraJson ?: "{}")
        val source = root.optJSONArray("extraFirstMessageEntries")
        require(root.isNull("extraFirstMessageEntries") || source != null) { "额外开场白格式异常，未覆盖原数据" }
        root.put("extraFirstMessageEntries", JSONArray().apply {
            for (entry in kept) {
                val item = JSONObject(entry.fields ?: "{}")
                put(item.put("text", entry.text).put("chip", entry.chip))
            }
            // Leave entries from newer or unrecognized formats intact.
            if (source != null) for (i in 0 until source.length()) {
                if ((source.optJSONObject(i)?.opt("text") as? String).isNullOrBlank()) put(source.get(i))
            }
        })
        return root.toString()
    }
}

internal enum class CharacterField(val label: String, val get: (CharacterDraft) -> String, val set: (CharacterDraft, String) -> CharacterDraft) {
    DESCRIPTION("简介", { it.description }, { d, v -> d.copy(description = v) }),
    PERSONALITY("Personality（性格/外貌）", { it.personality }, { d, v -> d.copy(personality = v) }),
    SCENARIO("Scenario（情景/世界观）", { it.scenario }, { d, v -> d.copy(scenario = v) }),
    SYSTEM("系统提示词", { it.systemPrompt }, { d, v -> d.copy(systemPrompt = v) }),
    FIRST("首句", { it.firstMessage }, { d, v -> d.copy(firstMessage = v) }),
    EXAMPLES("示例对话", { it.exampleDialogue }, { d, v -> d.copy(exampleDialogue = v) }),
}

/**
 * Writing a character card (features C02–C04), with the prompt injections (X15) and tools (X11, X14) it
 * brings to its sessions: a new one when [characterId] is null. [onSaved] gets its id
 * after each save; [onDeleted] after the card (and its sessions) is gone.
 */
@Composable
fun CharacterPage(core: SimpleTavernCore, characterId: String?, onClose: () -> Unit, onSaved: (String) -> Unit = {}, onDeleted: () -> Unit = {}, onRules: ((CharacterCard) -> Unit)? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val editors: CharacterEdits = viewModel()
    val editor = remember(characterId) { editors.open(characterId) }
    val pageState = rememberSaveableStateHolder()
    var avatar by editor.avatar
    var loaded by editor.loaded
    var original by editor.original
    var saved by editor.saved
    var draft by editor.draft
    var sessions by editor.sessions
    var line by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var expanded by editor.expanded
    var expandedOpening by editor.expandedOpening
    var deleting by remember { mutableStateOf(false) }
    var library by remember { mutableStateOf<List<BookListing>>(emptyList()) }
    var bookLoadError by remember { mutableStateOf(false) }
    var choosingBook by remember { mutableStateOf(false) }
    var settings by editor.settings
    var savedSettings by editor.savedSettings
    var injections by remember { mutableStateOf<List<PromptInjection>>(emptyList()) }
    var choosingInjection by remember { mutableStateOf(false) }
    var importedTools by editor.importedTools
    LaunchedEffect(Unit) {
        library = runCatching { withContext(Dispatchers.IO) { core.listBookBindings() } }
            .onFailure { bookLoadError = true }.getOrDefault(emptyList())
        injections = runCatching { withContext(Dispatchers.IO) { core.listPromptInjections() } }.getOrDefault(emptyList())
    }
    LaunchedEffect(characterId) {
        if (characterId == null || editor.settingsLoaded) return@LaunchedEffect
        runCatching { withContext(Dispatchers.IO) { core.getCharacterSettings(characterId) to core.characterHasImportedTools(characterId) } }
            .onSuccess { (s, imported) -> settings = s; savedSettings = s; importedTools = imported; editor.settingsLoaded = true }
    }

    LaunchedEffect(characterId) {
        if (characterId == null || loaded) return@LaunchedEffect
        runCatching {
            withContext(Dispatchers.IO) { core.getCharacter(characterId) to core.listChats().count { it.characterId == characterId } }
        }.onSuccess { (c, n) -> original = c; saved = CharacterForm.draftOf(c); draft = saved; sessions = n; loaded = true }
            .onFailure { e -> line = (e.message ?: "读不出这张角色卡") to true; loaded = true }
    }

    fun work(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            runCatching { block() }.onFailure { e -> line = (e.message ?: e.javaClass.simpleName) to true }
            busy = false
        }
    }
    fun save(then: () -> Unit = {}) {
        if (draft.name.isBlank()) { line = "角色至少要有个名字。" to true; return }
        val submitted = draft
        val submittedSettings = settings
        val previousSettings = savedSettings
        val submittedAvatar = avatar
        val previous = original
        val avatarOnly = submittedAvatar != null && submitted == saved && submittedSettings == savedSettings
        work {
            val (card, storedSettings) = withContext(Dispatchers.IO) {
                val base = previous?.let { core.getCharacter(it.id) }
                if (submittedAvatar != null && base?.avatarRelativePath != previous?.avatarRelativePath) {
                    error("头像已在其他页面更换，请重新打开角色卡后再试。")
                }
                if (avatarOnly && base != null) base to core.getCharacterSettings(base.id)
                else core.saveCharacterForm(CharacterForm.apply(base, submitted), previous, submittedSettings, previousSettings)
            }
            original = card; saved = CharacterForm.draftOf(card); savedSettings = storedSettings
            if (settings == submittedSettings) settings = storedSettings
            if (storedSettings.promptInjectionIds != submittedSettings.promptInjectionIds) {
                injections = withContext(Dispatchers.IO) { core.listPromptInjections() }
            }
            if (draft == submitted) draft = saved
            if (submittedAvatar != null) {
                line = "正在保存头像…" to false
                try {
                    val path = submittedAvatar.commit(context, { core.clearCharacterAvatar(card.id) }) { uri ->
                        core.setCharacterAvatar(card.id, uri, "avatar.png", "image/png")
                    }
                    original = card.copy(avatarRelativePath = path)
                    avatar = null
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    onSaved(card.id)
                    line = (if (avatarOnly) "头像未更新。请重试或重新选择。" else "角色资料已保存，头像未更新。请重试或重新选择。") to true
                    return@work
                }
            }
            line = "「${card.name}」已保存。" to false
            onSaved(card.id)
            then()
        }
    }

    val state = draft.state ?: CharacterStateDraft()
    val initial = remember(state.initialJson) { runCatching { MvuValidation.initial(state.initialJson) } }
    fun updateState(next: CharacterStateDraft) {
        draft = draft.copy(state = next.takeUnless { saved.state == null && it == CharacterStateDraft() })
        line = null
    }
    if (editor.tablesOpen && initial.isSuccess) {
        InitialTablesEditor(initial.getOrThrow(), state.initialJson, "character:${original?.id ?: "new"}",
            onClose = { editor.tablesOpen = false },
            onDone = { updateState(state.copy(initialJson = it)); editor.tablesOpen = false })
        return
    }
    if (editor.directiveOpen) {
        fun closeDirective() { editor.directiveOpen = false; editor.fullText = null }
        FullEditor("状态更新指令", state.directive.orEmpty(), onDone = {
            updateState(state.withDirective(it))
            closeDirective()
        }, onClose = ::closeDirective, saveLabel = "写好了",
            restored = editor.fullText, onField = { editor.fullText = it })
        return
    }

    expanded?.let { f ->
        fun finish() { expanded = null; editor.fullText = null }
        FullEditor(f.label, f.get(draft), onDone = { draft = f.set(draft, it); finish() },
            onClose = ::finish, saveLabel = "写好了", restored = editor.fullText, onField = { editor.fullText = it })
        return
    }

    // Keep the parent's scroll position while a full-screen editor replaces the form.
    pageState.SaveableStateProvider(editor.initialId.orEmpty()) {
        LedgerPage(
            if (characterId == null && original == null) "新角色" else draft.name.ifBlank { "角色卡" },
            if (original == null) "写好名字就能保存" else "首句和额外首句都能当会话的开场",
            onClose = { editors.close(editor); onClose() },
            dirty = draft != saved || settings != savedSettings || avatar != null, onSave = { save() },
        ) {
            if (!loaded) { LedgerNote("正在读角色卡…"); return@LedgerPage }
            line?.let { (text, bad) -> BasicText(text, style = if (bad) Ledger.error else Ledger.note, modifier = Modifier.padding(top = 6.dp)) }

            AvatarEditor(draft.name.ifBlank { "角色" }, original?.avatarRelativePath, avatar, !busy) { avatar = it; line = null }
            LedgerSection("基本")
            LedgerField("名称", draft.name, { draft = draft.copy(name = it) }, hint = "角色名称", singleLine = true)
            LedgerField(CharacterField.DESCRIPTION.label, draft.description, { draft = draft.copy(description = it) }, hint = "简短描述", onExpand = { expanded = CharacterField.DESCRIPTION })

            LedgerSection("设定")
            for (f in listOf(CharacterField.PERSONALITY, CharacterField.SCENARIO, CharacterField.SYSTEM)) {
                LedgerField(f.label, f.get(draft), { draft = f.set(draft, it) }, hint = HINTS[f], onExpand = { expanded = f })
            }

            LedgerSection("开场")
            LedgerField(CharacterField.FIRST.label, draft.firstMessage, { draft = draft.copy(firstMessage = it) }, hint = "开场白…", onExpand = { expanded = CharacterField.FIRST })
            LedgerNote("草稿随角色卡一起保存。转为开场白后，新会话才能选用。")
            val openings = draft.openings
            openings.forEachIndexed { i, entry ->
                val label = if (entry.chip) "额外开场白 ${i + 1}" else "开场草稿 ${i + 1 - draft.extraFirstMessages.size}"
                LedgerField(label, entry.text, { draft = draft.changeOpening(i, entry.copy(text = it)) },
                    hint = "其他开场情景…", onExpand = { expandedOpening = CharacterOpeningEdit(i, entry) })
                LedgerButtons {
                    LedgerButton(if (entry.chip) "转为草稿" else "转为开场白", enabled = entry.text.isNotBlank()) {
                        draft = draft.changeOpening(i, entry.copy(chip = !entry.chip))
                    }
                    LedgerButton("移除", danger = true) { draft = draft.changeOpening(i, null) }
                }
            }
            LedgerButtons {
                LedgerButton("添加开场白") { expandedOpening = CharacterOpeningEdit(openings.size, Opening("", true)) }
                LedgerButton("新建草稿") { expandedOpening = CharacterOpeningEdit(openings.size, Opening("", false)) }
            }

            CharacterStateFields(state, initial, ::updateState,
                onDirective = { if (!busy) editor.directiveOpen = true },
                onTables = { if (!busy) editor.tablesOpen = true })
            if (onRules != null) {
                LedgerSection("正文正则")
                val savedCard = original
                if (savedCard == null) LedgerNote("保存角色后可以添加正文规则。")
                else LedgerRow("角色正文正则", "单独保存，供跟随角色设置的会话使用") {
                    if (!busy) onRules(savedCard)
                }
            }

            LedgerSection("世界书")
            LedgerNote("按显示顺序参与匹配。已使用独立书单的会话不随角色调整。")
            val byId = remember(library) { library.associateBy { it.id } }
            val selectedBooks = draft.worldBooks
            if (selectedBooks.isEmpty()) LedgerNote("尚未挂载世界书。")
            selectedBooks.forEachIndexed { index, id ->
                val book = byId[id]
                BookOrderRow(index, book?.name ?: "无法读取的世界书", when {
                    book == null -> "原引用保留，可手动移除"
                    book.globalActive -> "角色挂载 · 全局启用"
                    else -> "角色挂载"
                }, index > 0, index < selectedBooks.lastIndex, move = { by ->
                    draft = draft.copy(worldBooks = selectedBooks.moveBook(index, by))
                }, remove = { draft = draft.copy(worldBooks = selectedBooks - id) })
            }
            if (bookLoadError) LedgerNote("未能读取书库，已有挂载会保留。")
            LedgerButtons {
                LedgerButton("添加世界书", enabled = !busy && library.any { it.id !in selectedBooks }) { choosingBook = true }
            }
            if (library.isEmpty() && !bookLoadError) LedgerNote("可在「设置 → 世界书」中新建或导入。")

            LedgerSection("提示词注入")
            LedgerNote("选中的提示词会用于这个角色的所有会话。在「设置 → 提示词注入」中管理内容和启用状态。")
            if (settings.promptInjectionIds.isEmpty()) LedgerNote("尚未选择提示词。")
            settings.promptInjectionIds.forEach { id ->
                val p = injections.firstOrNull { it.id == id }
                LedgerRow(p?.name?.ifBlank { "未命名" } ?: "无法读取的提示词",
                    (p?.let { (if (it.enabled) "" else "已停用 · ") + AgentWords.where(it) } ?: "已保留原引用") + " · 点按移除") {
                    settings = settings.copy(promptInjectionIds = settings.promptInjectionIds - id)
                }
            }
            val moreInjections = injections.filter { it.id !in settings.promptInjectionIds }
            if (choosingInjection) {
                if (moreInjections.isEmpty()) LedgerNote("已选择库中的全部提示词。")
                moreInjections.forEach { p ->
                    LedgerRow(p.name.ifBlank { "未命名" }, (if (p.enabled) "" else "已停用 · ") + AgentWords.where(p)) {
                        settings = settings.copy(promptInjectionIds = settings.promptInjectionIds + p.id); choosingInjection = false
                    }
                }
                LedgerButtons { LedgerButton("取消") { choosingInjection = false } }
            } else LedgerButtons { LedgerButton("选择提示词", enabled = moreInjections.isNotEmpty()) { choosingInjection = true } }

            LedgerSection("工具")
            LedgerNote("开了工具，模型在回复中途可以调用它们；在「会话设置 → 工作区」挂一个，「工作区」会自动打开，就能读写文件、运行命令。")
            if (importedTools) LedgerNote("这个角色从 RikkaHub 导入，导入时带来的工具照常能用，这里开的会加上去。")
            AgentWords.tools.forEach { (key, words) ->
                val on = key in settings.localTools
                LedgerRow((if (on) "开 · " else "关 · ") + words.first, words.second, picked = on) {
                    settings = settings.copy(localTools = if (on) settings.localTools - key else settings.localTools + key)
                }
            }
            LedgerRow((if (settings.workspaceTools) "开 · " else "关 · ") + "工作区", "读写会话工作区里的文件、运行命令；新建、改文件和运行命令要你同意",
                picked = settings.workspaceTools) { settings = settings.copy(workspaceTools = !settings.workspaceTools) }
            if (settings.workspaceTools) LedgerRow((if (settings.destructiveTools) "开 · " else "关 · ") + "允许删文件和改名", "也要你同意",
                picked = settings.destructiveTools) { settings = settings.copy(destructiveTools = !settings.destructiveTools) }

            LedgerSection("示例")
            LedgerField(CharacterField.EXAMPLES.label, draft.exampleDialogue, { draft = draft.copy(exampleDialogue = it) }, hint = "示例对话…", onExpand = { expanded = CharacterField.EXAMPLES })

            original?.let { c ->
                LedgerSection("删除")
                if (deleting) {
                    LedgerConfirm(
                        "删除「${c.name}」、全部情景记忆" + (if (sessions > 0) "和 $sessions 个会话" else "") + "？删除后无法恢复。",
                        yes = "删除角色",
                        onYes = {
                            deleting = false
                            work {
                                withContext(Dispatchers.IO) { core.deleteCharacter(c.id, core.getCharacter(c.id).updatedAt, deleteRelatedChats = true) }
                                editors.close(editor)
                                onDeleted()
                            }
                        },
                        onNo = { deleting = false },
                    )
                } else LedgerButtons { LedgerButton("删除这个角色…", danger = true, enabled = !busy) { deleting = true } }
            }
        }
    }
    if (choosingBook) {
        val available = remember(library, draft.worldBooks) { library.filterNot { it.id in draft.worldBooks } }
        BookPicker(available, onAdd = { book ->
            if (book.id !in draft.worldBooks) draft = draft.copy(worldBooks = draft.worldBooks + book.id)
            choosingBook = false
        }, onClose = { choosingBook = false })
    }
    expandedOpening?.let { (index, entry) ->
        fun finish() { expandedOpening = null; editor.fullText = null }
        FullEditor(if (entry.chip) "额外开场白" else "开场草稿", entry.text,
            onDone = { text ->
                if (text.isNotBlank() || index < draft.openings.size) draft = draft.changeOpening(index, entry.copy(text = text))
                finish()
            },
            onClose = ::finish, saveLabel = "写好了", restored = editor.fullText, onField = { editor.fullText = it })
    }
}

private val HINTS = mapOf(
    CharacterField.PERSONALITY to "详细设定…",
    CharacterField.SCENARIO to "世界背景…",
    CharacterField.SYSTEM to "回复格式要求…",
)
