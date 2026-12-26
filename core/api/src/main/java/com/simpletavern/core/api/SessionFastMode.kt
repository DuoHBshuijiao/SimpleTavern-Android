package com.simpletavern.core.api

import com.simpletavern.core.data.ChatRepository
import com.simpletavern.core.data.NativeJsonInput
import com.simpletavern.core.model.ChatSession
import com.simpletavern.core.model.GenerationParameters
import com.simpletavern.core.model.StError
import kotlinx.serialization.json.*

/** Explicitly off is different from following a preset, especially when the preset requests Fast. */
enum class FastChoice { INHERIT, ON, OFF }

/** Public projection. Keep connection and credential references out of labels, saved state and logs. */
class SessionFastMode internal constructor(
    val chatId: String,
    val choice: FastChoice,
    val enabled: Boolean?,
    val inherited: Boolean?,
    val canEnable: Boolean,
    val canDisable: Boolean,
    val needsCredential: Boolean,
    val inheritedRequestsFast: Boolean,
    val models: List<String>,
    val overriddenMembers: Int,
    val followingMembers: Int,
    internal val stamp: FastStamp,
)

internal data class FastStamp(
    val local: JsonObject,
    val actors: Map<String?, Boolean?>,
    val selections: Map<FastChoice, List<ProviderSelection?>>,
)

private val modes = setOf("fastMode", "fast_mode", "serviceTier", "service_tier", "speed")
private val priority = setOf("fast", "priority")

private fun params(raw: String?): JsonObject = if (raw.isNullOrBlank()) JsonObject(emptyMap()) else
    NativeJsonInput.parse(raw) as? JsonObject ?: throw StError.Validation("会话模型参数无法读取。")

private fun JsonObject.modeFields(): JsonObject {
    val top = filterKeys { it in modes }.toMutableMap()
    (get("generationConfig") as? JsonObject)?.filterKeys { it in modes }?.takeIf { it.isNotEmpty() }?.let {
        top["generationConfig"] = JsonObject(it)
    }
    return JsonObject(top)
}

private fun JsonObject.choice(): FastChoice {
    val effective = GenerationParameters.normalize(modeFields())
    return when {
        effective["fast_mode"] == JsonPrimitive(false) -> FastChoice.OFF
        effective["fast_mode"] == JsonPrimitive(true) ||
            (effective["service_tier"] as? JsonPrimitive)?.content in priority ||
            effective["speed"] == JsonPrimitive("fast") -> FastChoice.ON
        else -> FastChoice.INHERIT
    }
}

/** Touch only the Fast flags and paid native equivalents. Retain unrelated fields and standard/flex tier. */
private fun JsonObject.withoutFast(keepOff: Boolean): JsonObject {
    val next = filterNot { (key, value) ->
        when (key) {
            "fast_mode", "fastMode" -> !keepOff || value == JsonPrimitive(true)
            "service_tier", "serviceTier" -> (value as? JsonPrimitive)?.content in priority
            "speed" -> value == JsonPrimitive("fast")
            else -> false
        }
    }.toMutableMap()
    (get("generationConfig") as? JsonObject)?.let { nested ->
        val filtered = nested.withoutFast(keepOff)
        if (filtered != nested) {
            if (filtered.isEmpty()) next.remove("generationConfig") else next["generationConfig"] = filtered
        }
    }
    return JsonObject(next)
}

/** A new conversation or model must not silently opt into a paid tier selected on a previous one. */
internal fun withoutSessionFast(raw: String?): String? {
    if (raw.isNullOrBlank()) return raw
    val before = params(raw)
    val next = before.withoutFast(keepOff = true)
    return if (before == next) raw else next.takeIf { it.isNotEmpty() }?.toString()
}

private fun ChatSession.withFast(choice: FastChoice, local: JsonObject = params(overrides.paramsJson)): ChatSession {
    val next = local.withoutFast(keepOff = false).toMutableMap()
    if (choice != FastChoice.INHERIT) next["fastMode"] = JsonPrimitive(choice == FastChoice.ON)
    return copy(overrides = overrides.copy(paramsJson = next.takeIf { it.isNotEmpty() }?.let { JsonObject(it).toString() }))
}

private fun List<ProviderSelection?>.effective(): Boolean? = when {
    any { it == null } || isEmpty() -> null
    else -> any { it?.fastRequested == true }
}

/** Resolve with the real adapter and catalog. No test connection, model request or credential refresh. */
internal suspend fun sessionFastMode(chat: ChatSession, providers: ProviderResolver): SessionFastMode {
    val local = params(chat.overrides.paramsJson)
    val choice = local.choice()
    val actors: Map<String?, Boolean?> = if (chat.isGroup)
        chat.memberIds.associateWith<String?, Boolean?> { chat.memberSettings[it]?.fastMode }
    else mapOf(null to null)
    val following = actors.filterValues { it == null }.keys
    // Members with their own Fast setting do not consume this setting. A shared target needs one probe.
    val targets = following.distinctBy { member ->
        val settings = chat.memberSettings[member]
        (settings?.presetId ?: chat.overrides.presetId) to settings?.model
    }
    val results = mutableMapOf<String?, List<ProviderSelection?>>()
    suspend fun check(candidate: ChatSession): List<ProviderSelection?> = results.getOrPut(candidate.overrides.paramsJson) {
        targets.map { member ->
            try { providers.preview(candidate, member) }
            catch (_: StError) { null }
        }
    }
    val states = FastChoice.entries.associateWith { check(chat.withFast(it, local)) }
    return FastStamp(local.modeFields(), actors, states).project(chat, choice, check(chat))
}

// Every candidate was checked before the write. Project the selected one without rereading the
// catalog, secrets and settings a second time while holding the Room transaction.
private fun FastStamp.project(chat: ChatSession, choice: FastChoice, current: List<ProviderSelection?>): SessionFastMode {
    val following = actors.count { it.value == null }
    val states = selections
    val inherited = states.getValue(FastChoice.INHERIT)
    val enabled = states.getValue(FastChoice.ON)
    val disabled = states.getValue(FastChoice.OFF)
    val models = (current + inherited + disabled).mapNotNull { it?.model }.distinct()
    return SessionFastMode(
        chat.id, choice, current.effective(), inherited.effective(),
        enabled.isNotEmpty() && enabled.all { it?.fastRequested == true && it.hasCredential },
        disabled.isNotEmpty() && disabled.all { it != null && it.fastRequested != true },
        enabled.any { it?.fastRequested == true && !it.hasCredential },
        inherited.any { it?.fastRequested == true },
        models, actors.size - following, if (chat.isGroup) following else 0,
        this,
    )
}

internal suspend fun saveSessionFastMode(
    expected: SessionFastMode, choice: FastChoice, providers: ProviderResolver, chats: ChatRepository,
): SessionFastMode = chats.transaction {
    val latest = chats.getSession(expected.chatId) ?: throw StError.NotFound("会话已移除。")
    val state = sessionFastMode(latest, providers)
    if (expected.stamp != state.stamp)
        throw StError.Conflict("连接、成员或 Fast 设置已变化，请重新读取。")
    if (choice == state.choice) return@transaction state
    if (choice == FastChoice.ON && !state.canEnable || choice == FastChoice.OFF && !state.canDisable)
        throw StError.Unsupported("当前模型或连接不支持此档位。")
    val updated = latest.withFast(choice)
    chats.saveSession(updated)
    state.stamp.copy(local = params(updated.overrides.paramsJson).modeFields())
        .project(updated, choice, state.stamp.selections.getValue(choice))
}
