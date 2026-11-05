package com.simpletavern.app.stage.pages

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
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
import com.simpletavern.core.model.CharacterSettings
import com.simpletavern.core.model.PromptInjection
import com.simpletavern.core.model.WorldBook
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
 * to it, which its new sessions use. Group play, MVU and regex stay as they are: [CharacterForm.apply] carries
 * everything else of the card through untouched.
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
)

/** Between a stored card and the page's draft. */
object CharacterForm {
    fun draftOf(c: CharacterCard): CharacterDraft {
        val extra = runCatching { JSONObject(c.extraJson ?: "{}").optJSONArray("extraFirstMessageEntries") }.getOrNull()
        val alternates = buildList {
            if (extra != null) for (i in 0 until extra.length()) {
                val o = extra.optJSONObject(i) ?: continue
                // Unsaved drafts of the desktop's (chip false) are not openings yet.
                if (o.has("chip") && !o.optBoolean("chip")) continue
                o.optString("text").trim().takeIf { it.isNotEmpty() }?.let(::add)
            }
        }
        return CharacterDraft(c.name, c.description, c.personality, c.scenario, c.systemPrompt, c.firstMessage, alternates, c.exampleDialogue, c.attachedWorldBookIds)
    }

    /** [base] (or a new card) with the draft's fields; the rest of the card, unknown extra fields included, stays. */
    fun apply(base: CharacterCard?, d: CharacterDraft, now: String = Instant.now().toString()): CharacterCard {
        val card = base ?: CharacterCard(id = UUID.randomUUID().toString().replace("-", ""), createdAt = now, updatedAt = now)
        return card.copy(
            name = d.name.trim(),
            description = d.description.trim(),
            personality = d.personality.trim(),
            scenario = d.scenario.trim(),
            systemPrompt = d.systemPrompt.trim(),
            firstMessage = d.firstMessage.trim(),
            exampleDialogue = d.exampleDialogue.trim(),
            attachedWorldBookIds = d.worldBooks.distinct(),
            extraJson = withExtraFirst(base?.extraJson, d.extraFirstMessages),
            updatedAt = now,
        )
    }

    /** Alternate openings stored the way the desktop stores them: saved entries are "chips"; its drafts are kept. */
    private fun withExtraFirst(extraJson: String?, entries: List<String>): String? {
        val root = runCatching { JSONObject(extraJson ?: "{}") }.getOrDefault(JSONObject())
        val kept = entries.map { it.trim() }.filter { it.isNotEmpty() }
        if (kept.isEmpty() && !root.has("extraFirstMessageEntries")) return extraJson
        val drafts = root.optJSONArray("extraFirstMessageEntries")?.let { a ->
            (0 until a.length()).mapNotNull { a.optJSONObject(it) }.filter { it.has("chip") && !it.optBoolean("chip") }
        }.orEmpty()
        root.put("extraFirstMessageEntries", JSONArray().apply {
            kept.forEach { put(JSONObject().put("text", it).put("chip", true)) }
            drafts.forEach { put(it) }
        })
        return root.toString()
    }
}

private enum class Field(val label: String, val get: (CharacterDraft) -> String, val set: (CharacterDraft, String) -> CharacterDraft) {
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
fun CharacterPage(core: SimpleTavernCore, characterId: String?, onClose: () -> Unit, onSaved: (String) -> Unit = {}, onDeleted: () -> Unit = {}) {
    val scope = rememberCoroutineScope()
    var loaded by remember { mutableStateOf(characterId == null) }
    var original by remember { mutableStateOf<CharacterCard?>(null) }
    var saved by remember { mutableStateOf(CharacterDraft()) }
    var draft by remember { mutableStateOf(CharacterDraft()) }
    var sessions by remember { mutableStateOf(0) }
    var line by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf<Field?>(null) }
    var expandedOpening by remember { mutableStateOf<Int?>(null) }
    var deleting by remember { mutableStateOf(false) }
    var library by remember { mutableStateOf<List<WorldBook>>(emptyList()) }
    var choosingBook by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(CharacterSettings()) }
    var savedSettings by remember { mutableStateOf(CharacterSettings()) }
    var injections by remember { mutableStateOf<List<PromptInjection>>(emptyList()) }
    var choosingInjection by remember { mutableStateOf(false) }
    var importedTools by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        library = runCatching { withContext(Dispatchers.IO) { core.listWorldBooks() } }.getOrDefault(emptyList())
        injections = runCatching { withContext(Dispatchers.IO) { core.listPromptInjections() } }.getOrDefault(emptyList())
    }
    LaunchedEffect(characterId) {
        if (characterId == null) return@LaunchedEffect
        runCatching { withContext(Dispatchers.IO) { core.getCharacterSettings(characterId) to core.characterHasImportedTools(characterId) } }
            .onSuccess { (s, imported) -> settings = s; savedSettings = s; importedTools = imported }
    }

    LaunchedEffect(characterId) {
        if (characterId == null) return@LaunchedEffect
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
        work {
            val card = withContext(Dispatchers.IO) {
                val base = original?.let { core.getCharacter(it.id) }
                CharacterForm.apply(base, draft).also { core.saveCharacter(it); core.saveCharacterSettings(it.id, settings) }
            }
            original = card; saved = draft; savedSettings = settings
            line = "「${card.name}」收进牌盒了。" to false
            onSaved(card.id)
            then()
        }
    }

    expanded?.let { f ->
        FullEditor(f.label, f.get(draft), onDone = { draft = f.set(draft, it); expanded = null }, onClose = { expanded = null }, saveLabel = "写好了")
        return
    }
    expandedOpening?.let { i ->
        FullEditor("额外首句 ${i + 1}", draft.extraFirstMessages.getOrElse(i) { "" },
            onDone = { v -> draft = draft.copy(extraFirstMessages = draft.extraFirstMessages.toMutableList().also { if (i < it.size) it[i] = v else it += v }); expandedOpening = null },
            onClose = { expandedOpening = null }, saveLabel = "写好了")
        return
    }

    LedgerPage(
        if (characterId == null && original == null) "新角色" else draft.name.ifBlank { "角色卡" },
        if (original == null) "写好名字就能保存" else "首句和额外首句都能当一局的开场",
        onClose, dirty = draft != saved || settings != savedSettings, onSave = { save() },
    ) {
        if (!loaded) { LedgerNote("正在读角色卡…"); return@LedgerPage }
        line?.let { (text, bad) -> BasicText(text, style = if (bad) Ledger.error else Ledger.note, modifier = Modifier.padding(top = 6.dp)) }

        LedgerSection("基本")
        LedgerField("名称", draft.name, { draft = draft.copy(name = it) }, hint = "角色名称", singleLine = true)
        LedgerField(Field.DESCRIPTION.label, draft.description, { draft = draft.copy(description = it) }, hint = "简短描述", onExpand = { expanded = Field.DESCRIPTION })

        LedgerSection("设定")
        for (f in listOf(Field.PERSONALITY, Field.SCENARIO, Field.SYSTEM)) {
            LedgerField(f.label, f.get(draft), { draft = f.set(draft, it) }, hint = HINTS[f], onExpand = { expanded = f })
        }

        LedgerSection("开场")
        LedgerField(Field.FIRST.label, draft.firstMessage, { draft = draft.copy(firstMessage = it) }, hint = "开场白…", onExpand = { expanded = Field.FIRST })
        draft.extraFirstMessages.forEachIndexed { i, text ->
            LedgerField("额外首句 ${i + 1}", text, { v -> draft = draft.copy(extraFirstMessages = draft.extraFirstMessages.toMutableList().also { it[i] = v }) },
                hint = "其他开场情景…", onExpand = { expandedOpening = i })
            Box(Modifier.padding(top = 2.dp)) {
                BasicText("移除这一条", style = Ledger.note.copy(color = Ledger.red), modifier = Modifier
                    .clickable { draft = draft.copy(extraFirstMessages = draft.extraFirstMessages.toMutableList().also { it.removeAt(i) }) }
                    .padding(vertical = 4.dp))
            }
        }
        LedgerButtons { LedgerButton("加一条额外首句") { draft = draft.copy(extraFirstMessages = draft.extraFirstMessages + "") } }

        LedgerSection("世界书")
        LedgerNote("挂在角色上的书，这个角色的每一局都会用；某一局里还能单独卸下或加挂（在「本局」里）。")
        if (draft.worldBooks.isEmpty()) LedgerNote("还没有挂书。")
        draft.worldBooks.forEach { id ->
            val book = library.firstOrNull { it.id == id }
            LedgerRow(book?.name ?: "（书已经不在了）", book?.let { "${it.entries.size} 条 · 点一下卸下" } ?: "点一下卸下") {
                draft = draft.copy(worldBooks = draft.worldBooks - id)
            }
        }
        val more = library.filter { it.id !in draft.worldBooks }
        if (choosingBook) {
            if (more.isEmpty()) LedgerNote("书库里没有别的书了。导入在「设置 → 世界书」。")
            more.forEach { b -> LedgerRow(b.name, "${b.entries.size} 条 · 点一下挂上") { draft = draft.copy(worldBooks = draft.worldBooks + b.id); choosingBook = false } }
            LedgerButtons { LedgerButton("算了") { choosingBook = false } }
        } else LedgerButtons { LedgerButton("挂一本书…", enabled = library.isNotEmpty()) { choosingBook = true } }

        LedgerSection("提示词注入")
        LedgerNote("从「设置 → 提示词注入」的库里选这个角色用哪几段，它的每一局都会放进请求。")
        if (settings.promptInjectionIds.isEmpty()) LedgerNote("没选。")
        settings.promptInjectionIds.forEach { id ->
            val p = injections.firstOrNull { it.id == id }
            LedgerRow(p?.let { (if (it.enabled) "" else "（关）") + it.name.ifBlank { "未命名" } } ?: "（这段已经删了）",
                (p?.let { AgentWords.where(it) + " · " } ?: "") + "点一下不用") {
                settings = settings.copy(promptInjectionIds = settings.promptInjectionIds - id)
            }
        }
        val moreInjections = injections.filter { it.id !in settings.promptInjectionIds }
        if (choosingInjection) {
            if (moreInjections.isEmpty()) LedgerNote("库里没有别的注入了。新建在「设置 → 提示词注入」。")
            moreInjections.forEach { p ->
                LedgerRow(p.name.ifBlank { "未命名" }, AgentWords.where(p) + " · 点一下选上") {
                    settings = settings.copy(promptInjectionIds = settings.promptInjectionIds + p.id); choosingInjection = false
                }
            }
            LedgerButtons { LedgerButton("算了") { choosingInjection = false } }
        } else LedgerButtons { LedgerButton("选一段…", enabled = injections.isNotEmpty()) { choosingInjection = true } }

        LedgerSection("工具")
        if (importedTools) LedgerNote("这个角色从 RikkaHub 导入，用的是导入时带来的工具设置，这里的开关不起作用。")
        else LedgerNote("开了工具，模型在回复中途可以调用它们；开了「工作区」，再在「本局 → 工作区」挂一个，就能读写文件、运行命令。")
        AgentWords.tools.forEach { (key, words) ->
            val on = key in settings.localTools
            LedgerRow((if (on) "开 · " else "关 · ") + words.first, words.second, picked = on) {
                settings = settings.copy(localTools = if (on) settings.localTools - key else settings.localTools + key)
            }
        }
        LedgerRow((if (settings.workspaceTools) "开 · " else "关 · ") + "工作区", "读写本局工作区里的文件、运行命令；新建、改文件和运行命令要你同意",
            picked = settings.workspaceTools) { settings = settings.copy(workspaceTools = !settings.workspaceTools) }
        if (settings.workspaceTools) LedgerRow((if (settings.destructiveTools) "开 · " else "关 · ") + "允许删文件和改名", "也要你同意",
            picked = settings.destructiveTools) { settings = settings.copy(destructiveTools = !settings.destructiveTools) }

        LedgerSection("示例")
        LedgerField(Field.EXAMPLES.label, draft.exampleDialogue, { draft = draft.copy(exampleDialogue = it) }, hint = "示例对话…", onExpand = { expanded = Field.EXAMPLES })

        LedgerButtons {
            LedgerButton(if (busy) "正在保存…" else "保存", enabled = !busy && (draft != saved || settings != savedSettings)) { save() }
        }

        original?.let { c ->
            LedgerSection("删除")
            if (deleting) {
                LedgerConfirm(
                    if (sessions > 0) "删除「${c.name}」，连同它的 $sessions 局会话。删了就找不回来。" else "删除「${c.name}」。删了就找不回来。",
                    yes = "删除角色",
                    onYes = {
                        deleting = false
                        work {
                            withContext(Dispatchers.IO) { core.deleteCharacter(c.id, core.getCharacter(c.id).updatedAt, deleteRelatedChats = true) }
                            onDeleted()
                        }
                    },
                    onNo = { deleting = false },
                )
            } else LedgerButtons { LedgerButton("删除这个角色…", danger = true, enabled = !busy) { deleting = true } }
        }
    }
}

private val HINTS = mapOf(
    Field.PERSONALITY to "详细设定…",
    Field.SCENARIO to "世界背景…",
    Field.SYSTEM to "回复格式要求…",
)
