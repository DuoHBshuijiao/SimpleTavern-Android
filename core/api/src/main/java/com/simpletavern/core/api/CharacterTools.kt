package com.simpletavern.core.api

import android.content.Context
import com.simpletavern.core.data.ChatRepository
import com.simpletavern.core.data.ContentRepository
import com.simpletavern.core.data.DataOperationGate
import com.simpletavern.core.model.*
import com.simpletavern.core.tools.AssistantToolSession
import java.time.Instant
import java.util.UUID
import kotlinx.serialization.json.*

/**
 * Tools a character turns on for itself (features X11, X14): the portable local tools, and file and shell
 * tools in the session's workspace. A character with tools and a workspace is an agent; ask_user is one of the
 * local tools. The workspace tools are run by ToolRuntime itself, so only their definitions are offered here.
 */
internal class CharacterTools(
    private val content: ContentRepository,
    private val chats: ChatRepository,
    private val gate: DataOperationGate,
    private val appContext: Context,
    private val deviceTools: AssistantDeviceTools,
    private val speech: AssistantSpeechService,
) {
    suspend fun prepare(session: ChatSession, actorId: String, member: String?): AssistantToolSession? {
        val settings = content.characterSettings(actorId)
        val workspace = settings.workspaceTools && session.sandboxId != null
        if (settings.localTools.isEmpty() && !workspace) return null
        val local = AssistantLocalTools(content, gate, config(actorId, settings), appContext, deviceTools, speech, session.id,
            reload = { config(actorId, content.characterSettings(actorId)) })
        val definitions = local.definitions + if (workspace) workspaceDefinitions(settings.destructiveTools) else emptyList()
        return AssistantToolSession(UUID.randomUUID().toString(), JsonArray(definitions), local.categories,
            beforeCall = {
                val current = chats.getSession(session.id) ?: throw StError.NotFound("chat")
                if (current.sandboxId != session.sandboxId || (member == null && current.characterId != actorId) ||
                    (member != null && actorId !in current.memberIds))
                    throw StError.Conflict("character tool chat role or workspace changed")
                if (content.characterSettings(actorId) != settings) throw StError.Conflict("character tool switches changed")
            },
            forceApprovalTools = local.forceApprovalTools, beforeUserQuestion = local.beforeUserQuestion,
            categoryResolver = { name, args -> local.category(name, args) }) { name, args -> local.dispatch(name, args) }
    }

    /** The settings shape AssistantLocalTools reads, for a character that is not an imported assistant. */
    private fun config(characterId: String, settings: CharacterSettings) = AssistantConfig(
        "character-tools:$characterId",
        buildJsonObject { put("localTools", JsonArray(settings.localTools.map { buildJsonObject { put("type", it) } })) }.toString(),
        Instant.now().toString(),
    )

    companion object {
        fun workspaceDefinitions(destructive: Boolean): List<JsonObject> {
            fun tool(name: String, description: String, required: List<String>, vararg fields: Pair<String, String>) = buildJsonObject {
                put("type", "function"); put("function", buildJsonObject {
                    put("name", name); put("description", description)
                    put("parameters", buildJsonObject {
                        put("type", "object")
                        put("properties", JsonObject(fields.associate { (field, type) -> field to buildJsonObject { put("type", type) } }))
                        put("required", JsonArray(required.map(::JsonPrimitive))); put("additionalProperties", false)
                    })
                })
            }
            return listOfNotNull(
                tool("shell", "在这一局的工作区（Linux 沙箱）里运行命令。", listOf("command"), "command" to "string", "timeoutSec" to "integer"),
                tool("read_file", "读取工作区里的 UTF-8 文件。", listOf("path"), "path" to "string"),
                tool("list_dir", "列出工作区里的目录。", emptyList(), "path" to "string"),
                tool("create_file", "在工作区新建文件，已存在时失败，不覆盖。", listOf("path", "content"), "path" to "string", "content" to "string"),
                tool("edit_file", "修改工作区里的文件，expected 必须是读到的原文。", listOf("path", "content", "expected"),
                    "path" to "string", "content" to "string", "expected" to "string"),
                if (destructive) tool("delete_file", "删除工作区里的普通文件或符号链接，不删除目录。", listOf("path"), "path" to "string") else null,
                if (destructive) tool("rename_file", "重命名工作区里的文件或目录，目标已存在时失败。", listOf("from", "to"), "from" to "string", "to" to "string") else null,
            )
        }
    }
}
