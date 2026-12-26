package com.simpletavern.core.conversation

import com.simpletavern.core.model.*

/** Fields owned by the group editor. No arbitrary session overrides, IDs or task state. */
data class GroupSetup(
    val title: String,
    val memberIds: List<String>,
    val memberSettings: Map<String, GroupMemberSettings> = emptyMap(),
    val delayMs: Int = 1500,
    val systemDepth: Int = 5,
    val systemAtBottom: Boolean = true,
    val personaId: String? = null,
    val pureAi: Boolean = false,
    val presetId: String? = null,
    val opening: Opening? = null,
    val mvu: Boolean = false,
    val anchorId: String? = null,
    val templateId: String? = null,
    val copyWorkspace: Boolean = false,
) {
    /** Store the selected text as well as its source index to catch an edited list of greetings. */
    data class Opening(val characterId: String, val index: Int, val text: String)

    internal fun validate(source: ChatSession?) {
        if (title.isBlank()) throw StError.Validation("请填写群聊名称。")
        if (memberIds.size < 2 || memberIds.distinct().size != memberIds.size)
            throw StError.Validation("请至少选择两位不同的成员。")
        if (source != null) {
            if (source.overrides.assistant != null) throw StError.Validation("助手会话不能转为群聊。")
            if (source.characterId !in memberIds || !source.isGroup && memberIds.first() != source.characterId)
                throw StError.Validation("请保留会话所属角色，复制时原角色排在首位。")
            if (opening != null) throw StError.Validation("仅新建群聊可选择开场白。")
        }
        if (delayMs !in 0..60_000) throw StError.Validation("发言间隔应为 0 到 60000 毫秒。")
        if (systemDepth < 0) throw StError.Validation("注入深度不能小于 0。")
        if (memberSettings.keys.any { it !in memberIds } ||
            listOfNotNull(opening?.characterId, anchorId, templateId).any { it !in memberIds })
            throw StError.Validation("请从当前群成员中选择开场角色、锚点和模板。")
        for (member in memberSettings.values) {
            if (member.probability !in 0.0..1.0) throw StError.Validation("发言概率应为 0 到 1。")
            if (member.temperature?.let { it !in 0.0..2.0 } == true) throw StError.Validation("温度应为 0 到 2。")
            if (member.topP?.let { it !in 0.0..1.0 } == true) throw StError.Validation("Top P 应为 0 到 1。")
        }
    }
}
