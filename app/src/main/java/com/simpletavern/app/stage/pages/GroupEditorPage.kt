package com.simpletavern.app.stage.pages

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import com.simpletavern.app.R
import com.simpletavern.app.stage.ledger.*
import com.simpletavern.app.stage.session.ModelSettings
import com.simpletavern.app.stage.session.PresetInfo
import com.simpletavern.app.ui.Avatar
import com.simpletavern.app.ui.Glyph
import com.simpletavern.app.ui.Line
import com.simpletavern.core.api.SimpleTavernCore
import com.simpletavern.core.conversation.GroupSetup
import com.simpletavern.core.model.*
import kotlinx.coroutines.*
import kotlin.math.roundToInt

private data class GroupCatalog(
    val source: ChatSession?,
    val characters: Map<String, CharacterCard>,
    val personas: List<UserPersona>,
    val presets: List<PresetInfo>,
    val initial: GroupSetup,
) {
    val copying get() = source?.isGroup == false
    fun name(id: String) = characters[id]?.name ?: "角色已移除"
    fun preset(id: String?, fallback: String) =
        if (id == null) fallback else presets.find { it.id == id }?.name ?: "预设不可用"
}

private suspend fun loadGroup(
    core: SimpleTavernCore, initialCharacterId: String?, sourceId: String?, editId: String?,
): GroupCatalog {
    val source = (editId ?: sourceId)?.let { core.getChat(it) }
    if (sourceId != null && editId != null || source != null &&
        (source.isGroup != (editId != null) || source.overrides.assistant != null))
        throw StError.Validation("该会话不支持此操作。")
    val cards = core.listCharacters().associateBy { it.id }
    val personas = core.listPersonas()
    val owner = source?.characterId ?: initialCharacterId?.takeIf { it in cards }
    val group = source?.takeIf { it.isGroup }
    val inheritedPersona = if (source == null) core.getSettings().selectedPersonaId else source.userPersonaId
    val draft = GroupSetup(
        title = when {
            source == null -> ""
            group == null -> source.title + " · 群聊"
            else -> source.title
        },
        memberIds = group?.memberIds ?: listOfNotNull(owner),
        memberSettings = group?.memberSettings.orEmpty(),
        delayMs = group?.groupDelayMs ?: 1500,
        systemDepth = group?.groupSystemInjectDepth ?: 5,
        systemAtBottom = group?.groupSystemAlwaysAtBottom ?: true,
        pureAi = source != null && core.effectivePureAiMode(source),
        personaId = inheritedPersona?.takeIf { id -> personas.any { it.id == id } },
        presetId = source?.overrides?.presetId,
        mvu = group?.overrides?.groupMvuEnabled ?: (source != null && owner?.let(cards::get)?.mvuEnabled == true),
        anchorId = if (sourceId != null) owner else group?.overrides?.groupMvuAnchorCharacterId,
        templateId = if (sourceId != null) owner else group?.overrides?.groupMvuTemplateCharacterId,
    )
    return GroupCatalog(source, cards, personas, ModelSettings.presets(core), draft)
}

@Composable
fun GroupEditorPage(
    core: SimpleTavernCore, initialCharacterId: String?, sourceChatId: String?, editChatId: String?,
    onSaved: (ChatSession) -> Unit, onClose: () -> Unit,
) {
    val title = when {
        editChatId != null -> "群聊设置"
        sourceChatId != null -> "复制为群聊"
        else -> "新建群聊"
    }
    var reload by remember { mutableIntStateOf(0) }
    key(core, initialCharacterId, sourceChatId, editChatId, reload) {
        var catalog by remember { mutableStateOf<GroupCatalog?>(null) }
        var failure by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(Unit) {
            try {
                catalog = withContext(Dispatchers.IO) { loadGroup(core, initialCharacterId, sourceChatId, editChatId) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { failure = DataWords.readable(e) }
        }
        val loaded = catalog
        if (loaded == null) LedgerPage(title, null, onClose) {
            LedgerNote(failure ?: "正在读取成员…")
            if (failure != null) LedgerButton("重试") { reload++ }
        } else GroupForm(core, title, loaded, onSaved, onClose, onReload = { reload++ })
    }
}

private data class Choice(val label: String, val detail: String? = null, val picked: Boolean = false, val select: () -> Unit)
private data class Picker(val title: String, val choices: List<Choice>)

/** Keep discovery and filtering off the main form. A large character library only lays out visible rows. */
@Composable
private fun GroupPicker(picker: Picker, close: () -> Unit) {
    BackHandler(onBack = close)
    var query by remember(picker) { mutableStateOf("") }
    val results = remember(picker, query) {
        val term = query.trim()
        picker.choices.filter { it.label.contains(term, true) || it.detail?.contains(term, true) == true }
    }
    Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black.copy(alpha = .44f))
        .clickable(remember { MutableInteractionSource() }, indication = null, onClick = close)
        .systemBarsPadding().imePadding().padding(12.dp), contentAlignment = Alignment.BottomCenter) {
        Column(Modifier.widthIn(max = 520.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Ledger.paper)
            .clickable(remember { MutableInteractionSource() }, indication = null) {}.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Line(picker.title, Ledger.title, Modifier.weight(1f))
                LedgerButton("取消", onClick = close)
            }
            if (picker.choices.size > 6) LedgerField("搜索", query, { query = it }, singleLine = true)
            if (results.isEmpty()) LedgerNote(if (query.isBlank()) "没有可选项。" else "没有匹配项。")
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 392.dp)) {
                items(results) { choice ->
                    LedgerRow(choice.label, choice.detail, choice.picked) {
                        close()
                        choice.select()
                    }
                }
            }
        }
    }
}

private fun GroupCatalog.presetsMenu(
    title: String, current: String?, inherit: String, set: (String?) -> Unit,
) = Picker(title, listOf(Choice(inherit, picked = current == null) { set(null) }) + presets.map { preset ->
    Choice(preset.name, preset.models.firstOrNull(), current == preset.id) { set(preset.id) }
})

private fun GroupSetup.move(index: Int, by: Int): GroupSetup {
    val next = memberIds.toMutableList()
    next.add(index + by, next.removeAt(index))
    return copy(memberIds = next)
}

private fun GroupSetup.remove(id: String) = copy(
    memberIds = memberIds - id, memberSettings = memberSettings - id,
    opening = opening?.takeUnless { it.characterId == id },
    anchorId = anchorId?.takeUnless { it == id }, templateId = templateId?.takeUnless { it == id },
)

@Composable
private fun GroupForm(
    core: SimpleTavernCore, title: String, catalog: GroupCatalog,
    onSaved: (ChatSession) -> Unit, onClose: () -> Unit, onReload: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var draft by remember { mutableStateOf(catalog.initial) }
    var delay by remember { mutableStateOf(draft.delayMs.toString()) }
    var depth by remember { mutableStateOf(draft.systemDepth.toString()) }
    var member by remember { mutableStateOf<String?>(null) }
    var picker by remember { mutableStateOf<Picker?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var conflict by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val holder = rememberSaveableStateHolder()
    val active = member
    if (active != null) {
        GroupMemberForm(catalog, draft, active, close = { member = null }, update = {
            draft = it
            member = null
        })
        return
    }
    val ids = draft.memberIds
    val dirty = draft != catalog.initial || delay != catalog.initial.delayMs.toString() || depth != catalog.initial.systemDepth.toString()
    fun choose(value: Picker) {
        if (busy) return
        focus.clearFocus()
        picker = value
    }
    fun save() {
        if (busy) return
        focus.clearFocus()
        // The pinned action can live longer than the list composition. Read the current draft here.
        val members = draft.memberIds
        val ms = delay.trim().toIntOrNull()
        val d = depth.trim().toIntOrNull()
        val problem = when {
            members.size < 2 -> "请至少选择两位成员。"
            ms == null || ms !in 0..60_000 -> "间隔应为 0 到 60000 毫秒。"
            !draft.systemAtBottom && (d == null || d < 0) -> "请填写非负整数深度。"
            else -> null
        }
        error = problem
        if (problem != null) return
        val submitted = draft.copy(title = draft.title.trim().ifEmpty { members.joinToString("、") { catalog.name(it) } },
            delayMs = checkNotNull(ms), systemDepth = d?.takeIf { it >= 0 } ?: draft.systemDepth)
        busy = true
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) { core.saveGroup(submitted, catalog.source) }
                onSaved(saved)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                conflict = e is StError.Conflict
                error = DataWords.readable(e)
                busy = false
            }
        }
    }

    fun openingPicker(id: String) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val options = core.characterOpeningMessages(id).mapIndexedNotNull { index, text ->
                    if (text.isBlank()) null else Choice(if (index == 0) "默认开场白" else "备选开场白 $index",
                        text.take(160), draft.opening?.let { it.characterId == id && it.index == index } == true) {
                        draft = draft.copy(opening = GroupSetup.Opening(id, index, text))
                    }
                }
                picker = Picker(catalog.name(id) + "的开场白", options)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = DataWords.readable(e) }
            finally { busy = false }
        }
    }

    holder.SaveableStateProvider("group") {
        LedgerPage(title, if (busy) "正在处理…" else error ?: "已选 ${ids.size} 位成员",
            { if (!busy) onClose() }, dirty = dirty && !busy, onSave = { save() }) {
            if (conflict) {
                LedgerNote("已保留当前编辑。重新载入会丢弃本页修改。")
                LedgerButtons { LedgerButton("重新载入") {
                    choose(Picker("放弃当前修改？", listOf(Choice("确认重新载入") { onReload() })))
                } }
            }
            if (catalog.copying) {
                LedgerNote("保留原单聊。新群会复制全部历史、附件引用和独立的记忆快照。之后发言的成员可读取群聊上下文。")
                if (catalog.source?.sandboxId != null) LedgerRow("沿用原工作区", "拥有工具权限的群成员也可以访问。", draft.copyWorkspace) {
                    draft = draft.copy(copyWorkspace = !draft.copyWorkspace)
                }
            }
            LedgerField("群聊名称", draft.title, { draft = draft.copy(title = it) }, singleLine = true, hint = "留空使用成员名称")
            LedgerSection("发言顺序")
            if (ids.isEmpty()) LedgerNote("至少选择两位角色。")
            ids.forEachIndexed { index, id ->
                key(id) {
                    GroupMemberRow(catalog, id, draft.memberSettings[id] ?: GroupMemberSettings(),
                        canUp = index > (if (catalog.copying) 1 else 0),
                        canDown = index < ids.lastIndex && (!catalog.copying || index > 0),
                        onOpen = { focus.clearFocus(); member = id }, onMove = { draft = draft.move(index, it) })
                }
            }
            val available = remember(ids) { catalog.characters.values.filter { it.id !in ids } }
            LedgerButtons {
                LedgerButton("添加成员", enabled = available.isNotEmpty()) {
                    choose(Picker("添加成员", available.map { card ->
                        Choice(card.name, card.description.take(64).trim().takeIf { it.isNotEmpty() }) {
                            draft = draft.copy(memberIds = ids + card.id)
                        }
                    }))
                }
            }
            if (catalog.characters.size < 2) LedgerNote("请先在角色库中添加至少两位角色。")
            else LedgerNote("点按成员设置发言概率、预设和模型。每轮无人入选时，仍会随机选一位发言。")

            LedgerSection("对话")
            LedgerRow("群聊预设", catalog.preset(draft.presetId, "使用默认连接")) {
                choose(catalog.presetsMenu("群聊预设", draft.presetId, "使用默认连接") { draft = draft.copy(presetId = it) })
            }
            LedgerRow("纯 AI 模式", if (draft.pureAi) "已开启，不使用用户身份。" else "已关闭，可指定你的身份。", draft.pureAi) {
                draft = draft.copy(pureAi = !draft.pureAi)
            }
            if (!draft.pureAi) LedgerRow("我的身份", catalog.personas.find { it.id == draft.personaId }?.name ?: "不指定") {
                choose(Picker("我的身份", listOf(Choice("不指定", picked = draft.personaId == null) { draft = draft.copy(personaId = null) }) +
                    catalog.personas.map { persona -> Choice(persona.name, picked = draft.personaId == persona.id) {
                        draft = draft.copy(personaId = persona.id)
                    } }))
            }
            if (catalog.source == null) {
                val opening = draft.opening
                LedgerRow("开场白", opening?.let { catalog.name(it.characterId) + " · " + it.text.take(80) } ?: "不添加开场白") {
                    choose(Picker("选择开场角色", listOf(Choice("不添加开场白", picked = opening == null) { draft = draft.copy(opening = null) }) +
                        ids.map { id -> Choice(catalog.name(id), picked = opening?.characterId == id) { openingPicker(id) } }))
                }
                LedgerNote("新群不沿用其他会话的情景记忆。")
            }
            LedgerField("发言间隔（毫秒）", delay, { delay = it }, singleLine = true, numeric = true)
            LedgerRow("系统提示词始终置底", if (draft.systemAtBottom) "已开启" else "已关闭，按深度插入。", draft.systemAtBottom) {
                draft = draft.copy(systemAtBottom = !draft.systemAtBottom)
            }
            if (!draft.systemAtBottom) LedgerField("系统提示词注入深度", depth, { depth = it }, singleLine = true, numeric = true)

            LedgerSection("状态表")
            LedgerRow("群聊状态维护（MVU）", if (draft.mvu) "已开启" else "已关闭", draft.mvu) {
                draft = draft.copy(mvu = !draft.mvu)
            }
            if (draft.mvu) {
                GroupReference("锚定成员", "跟随所属角色", draft.anchorId, ids, catalog, ::choose) { draft = draft.copy(anchorId = it) }
                GroupReference("模板成员", "跟随锚点", draft.templateId, ids, catalog, ::choose) { draft = draft.copy(templateId = it) }
                LedgerNote("优先使用模板成员的状态规则。未指定模板时使用锚点，未指定锚点时使用会话所属角色。" +
                    if (catalog.source == null) "首次建群会载入对应的初始表。" else "更换成员不会重置已有状态表。")
            }
        }
    }
    picker?.let { GroupPicker(it) { picker = null } }
    if (busy) Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, indication = null) {})
}

@Composable
private fun GroupReference(
    title: String, fallback: String, selected: String?, ids: List<String>, catalog: GroupCatalog,
    choose: (Picker) -> Unit, update: (String?) -> Unit,
) {
    LedgerRow(title, selected?.let(catalog::name) ?: fallback) {
        choose(Picker(title, listOf(Choice(fallback, picked = selected == null) { update(null) }) +
            ids.map { id -> Choice(catalog.name(id), picked = selected == id) { update(id) } }))
    }
}

@Composable
private fun GroupMemberRow(
    catalog: GroupCatalog, id: String, settings: GroupMemberSettings, canUp: Boolean, canDown: Boolean,
    onOpen: () -> Unit, onMove: (Int) -> Unit,
) {
    val name = catalog.name(id)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button, onClick = onOpen)
            .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Avatar(name, catalog.characters[id]?.avatarRelativePath, 36)
            Column(Modifier.padding(start = 10.dp)) {
                Line(name, Ledger.body)
                val probability = java.math.BigDecimal.valueOf(settings.probability).movePointRight(2).stripTrailingZeros().toPlainString()
                Line("$probability% · " + (settings.model ?: catalog.preset(settings.presetId, "跟随群聊")), Ledger.note)
            }
        }
        if (canUp) MoveMember("上移$name", true) { onMove(-1) }
        if (canDown) MoveMember("下移$name", false) { onMove(1) }
        else if (canUp) Spacer(Modifier.width(48.dp))
    }
}

@Composable
private fun MoveMember(label: String, up: Boolean, click: () -> Unit) {
    Box(Modifier.size(48.dp).clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button, onClick = click)
        .semantics { contentDescription = label }.rotate(if (up) 180f else 0f), contentAlignment = Alignment.Center) {
        Glyph(R.drawable.ic_arrow_down, size = 18)
    }
}

@Composable
private fun GroupMemberForm(
    catalog: GroupCatalog, draft: GroupSetup, id: String, close: () -> Unit, update: (GroupSetup) -> Unit,
) {
    val original = draft.memberSettings[id] ?: GroupMemberSettings()
    val focus = LocalFocusManager.current
    var settings by remember { mutableStateOf(original) }
    var probability by remember { mutableStateOf(original.probability.toString()) }
    var temperature by remember { mutableStateOf(original.temperature?.toString().orEmpty()) }
    var topP by remember { mutableStateOf(original.topP?.toString().orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    var picker by remember { mutableStateOf<Picker?>(null) }
    var removing by remember { mutableStateOf(false) }
    val changed = settings != original || probability != original.probability.toString() ||
        temperature != original.temperature?.toString().orEmpty() || topP != original.topP?.toString().orEmpty()
    fun readProbability() = probability.trim().ifEmpty { "1" }.toDoubleOrNull()
    fun choose(next: Picker) { focus.clearFocus(); picker = next }
    fun apply() {
        focus.clearFocus()
        val chance = readProbability()
        val temp = temperature.trim().toDoubleOrNull()
        val top = topP.trim().toDoubleOrNull()
        error = when {
            chance == null || chance !in 0.0..1.0 -> "发言概率应为 0 到 1。"
            temperature.isNotBlank() && (temp == null || temp !in 0.0..2.0) -> "温度应为 0 到 2。"
            topP.isNotBlank() && (top == null || top !in 0.0..1.0) -> "Top P 应为 0 到 1。"
            else -> null
        }
        if (error != null) return
        val edited = settings.copy(probability = checkNotNull(chance), temperature = temp, topP = top,
            model = settings.model?.trim()?.takeIf { it.isNotEmpty() })
        update(draft.copy(memberSettings = draft.memberSettings + (id to edited)))
    }
    LedgerPage(catalog.name(id), error ?: "成员设置", close, dirty = changed, onSave = { apply() }) {
        LedgerNote("返回群聊页后统一保存，修改仅适用于这个群。")
        LedgerField("发言概率（0 到 1）", probability, { probability = it }, singleLine = true, hint = "留空恢复 100%")
        ChanceSlider(readProbability() ?: 1.0) { probability = it.toString() }
        LedgerNote("拖动每格为 5%，直接输入可保留小数。指定发言不受概率影响。")
        LedgerSection("模型")
        LedgerRow("成员预设", catalog.preset(settings.presetId, "跟随群聊")) {
            choose(catalog.presetsMenu("成员预设", settings.presetId, "跟随群聊") {
                if (it != settings.presetId) settings = settings.copy(presetId = it, model = null)
            })
        }
        LedgerField("模型名称", settings.model.orEmpty(), { settings = settings.copy(model = it) }, singleLine = true, hint = "留空使用会话或预设模型")
        val models = catalog.presets.find { it.id == (settings.presetId ?: draft.presetId) }?.models.orEmpty()
        if (models.isNotEmpty()) LedgerButtons {
            LedgerButton("选择模型") {
                choose(Picker("选择模型", models.map { model -> Choice(model, picked = settings.model == model) {
                    settings = settings.copy(model = model)
                } }))
            }
        }
        LedgerRow("思考强度", ModelSettings.effortLabel(settings.reasoningEffort)) {
            choose(Picker("思考强度", ModelSettings.EFFORTS.map { (value, label) ->
                Choice(label, picked = settings.reasoningEffort == value) { settings = settings.copy(reasoningEffort = value) }
            }))
        }
        val fastOptions = listOf(null to "跟随群聊", true to "开启", false to "关闭")
        LedgerRow("Fast 模式", fastOptions.first { it.first == settings.fastMode }.second) {
            choose(Picker("Fast 模式", fastOptions.map { (value, label) ->
                Choice(label, picked = settings.fastMode == value) { settings = settings.copy(fastMode = value) }
            }))
        }
        LedgerNote("可用选项取决于连接和模型是否支持。参数留空时沿用群聊设置。")
        LedgerField("温度", temperature, { temperature = it }, singleLine = true, hint = "0 到 2")
        LedgerField("Top P", topP, { topP = it }, singleLine = true, hint = "0 到 1")
        LedgerSection("角色资料")
        LedgerRow("加入性格描述", if (settings.includePersonality) "已开启" else "已关闭", settings.includePersonality) {
            settings = settings.copy(includePersonality = !settings.includePersonality)
        }
        LedgerRow("加入场景描述", if (settings.includeScenario) "已开启" else "已关闭", settings.includeScenario) {
            settings = settings.copy(includeScenario = !settings.includeScenario)
        }
        if (catalog.source?.characterId == id) LedgerNote("该角色持有会话及情景记忆，需保留在群内。")
        else LedgerButtons {
            LedgerButton("移出群聊", danger = true) { focus.clearFocus(); removing = true }
        }
    }
    picker?.let { GroupPicker(it) { picker = null } }
    if (removing) OptionMenu("移出${catalog.name(id)}？", "移除该成员和相关设置，已发送的消息会保留。",
        listOf(MenuItem("确认移出", danger = true) { update(draft.remove(id)) }, MenuItem("取消") {}),
        onDismiss = { removing = false })
}

/** A drag previews continuously. Only a committed gesture snaps to the desktop's 20 steps. */
@Composable
private fun ChanceSlider(value: Double, onChange: (Double) -> Unit) {
    val color = Ledger.accent
    val track = Ledger.rule
    val emit by rememberUpdatedState(onChange)
    var preview by remember { mutableStateOf<Float?>(null) }
    val amount = preview ?: value.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0)?.toFloat() ?: 1f
    fun snap(fraction: Float) { emit((fraction.coerceIn(0f, 1f) * 20).roundToInt() / 20.0) }
    Canvas(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 10.dp)
        .semantics {
            contentDescription = "调整发言概率"
            progressBarRangeInfo = ProgressBarRangeInfo(amount, 0f..1f, 19)
            setProgress { snap(it); true }
        }
        .pointerInput(Unit) { detectTapGestures { snap(it.x / size.width.coerceAtLeast(1)) } }
        .pointerInput(Unit) {
            detectHorizontalDragGestures(
                onDragCancel = { preview = null },
                onDragEnd = { preview?.let { snap(it) }; preview = null },
                onHorizontalDrag = { change, _ ->
                    change.consume()
                    preview = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                },
            )
        }) {
        val start = Offset(0f, center.y)
        val thumb = Offset(size.width * amount, center.y)
        drawLine(track, start, Offset(size.width, center.y), 4.dp.toPx(), cap = StrokeCap.Round)
        drawLine(color, start, thumb, 4.dp.toPx(), cap = StrokeCap.Round)
        drawCircle(color, 8.dp.toPx(), thumb)
    }
}
