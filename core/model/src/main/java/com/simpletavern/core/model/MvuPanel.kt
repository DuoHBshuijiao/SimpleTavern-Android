package com.simpletavern.core.model

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** A chat owns its current state. The template contributes defaults, never another chat's state. */
data class MvuPanelSnapshot(
    val chatId: String,
    val enabled: Boolean,
    val state: MvuState?,
    val mode: String,
    val directive: String?,
    val modeOverride: String?,
    val directiveOverride: String?,
    val inheritedMode: String,
    val inheritedDirective: String?,
    val ownerId: String,
    val ownerName: String,
    val templateId: String,
    val templateName: String,
    val anchorId: String?,
    val anchorName: String?,
    val isGroup: Boolean,
    val sourceNamespace: String?,
    val presetName: String?,
    val model: String?,
    val running: Boolean,
    val revision: String,
    val presetId: String? = null,
    val modelOverride: String? = null,
    val readOnly: Boolean = false,
    val branched: Boolean = false,
) {
    val tables get() = state?.tables.orEmpty()
    val version get() = state?.version ?: 0
    override fun toString() = "MvuPanelSnapshot(enabled=$enabled, version=$version, running=$running)"
}

/** Compact view for the transcript. Only the first table supplies status chips. */
data class MvuStripSnapshot(
    val chatId: String,
    val version: Int,
    val tables: List<StatusTableDef>,
    val running: Boolean,
) {
    val enabled: Boolean get() = true
}

/** Shared editor and persistence checks. Imported fields not edited by the user are left alone. */
object MvuValidation {
    private val json = Json { ignoreUnknownKeys = true }
    private const val MAX_BYTES = 256 * 1024

    fun config(mode: String?, directive: String?) {
        if (mode != null && mode != "regex" && mode != "directive")
            throw StError.Validation("状态更新模式需为正则提取或指令")
        if ((directive?.length ?: 0) > 20_000) throw StError.Validation("状态更新指令最多 20000 个字符")
    }

    private fun unique(label: String, values: List<String>) {
        if (values.any { it.isBlank() || it.length > 200 })
            throw StError.Validation("${label}不能为空或超过 200 个字符")
        if (values.distinctBy(String::trim).size != values.size)
            throw StError.Validation("${label}不能重复")
    }

    fun tables(tables: List<StatusTableDef>) {
        if (tables.size > 32) throw StError.Validation("最多 32 张状态表")
        unique("表名", tables.map { it.name })
        var cells = 0
        var chars = 0
        tables.forEachIndexed { index, table ->
            val label = "第 ${index + 1} 张表"
            if (table.columns.size !in 1..32) throw StError.Validation("${label}须有 1 至 32 列")
            if (table.rows.size > 500) throw StError.Validation("${label}最多 500 行")
            cells += table.columns.size * table.rows.size
            if (cells > 5_000) throw StError.Validation("状态表合计最多 5000 个单元格")
            unique("${label}的列名", table.columns)
            unique("${label}的行名", table.rows.map { it.field })
            for (row in table.rows) {
                if (!table.columns.containsAll(row.cells.keys)) throw StError.Validation("${label}有未定义的列")
                for (value in row.cells.values) {
                    if (value.length > 12_000) throw StError.Validation("${label}中单个值最多 12000 个字符")
                    chars += value.length
                    if (chars > MAX_BYTES) throw StError.Validation("状态表合计不能超过 256 KiB")
                }
            }
        }
        bounded(json.encodeToString(tables))
    }

    private fun bounded(raw: String) {
        if (raw.length > MAX_BYTES || raw.toByteArray().size > MAX_BYTES)
            throw StError.Validation("状态表合计不能超过 256 KiB")
    }

    fun initial(raw: String?): List<StatusTableDef> {
        if (raw == null || raw.trim() == "null") return emptyList()
        bounded(raw)
        val tables = try { json.decodeFromString<List<StatusTableDef>>(raw) }
        catch (_: IllegalArgumentException) { throw StError.Validation("初始状态表格式无效，请检查表格结构") }
        MvuValidation.tables(tables)
        return tables
    }

    fun character(previous: CharacterCard?, next: CharacterCard) {
        val enabling = next.mvuEnabled && previous?.mvuEnabled != true
        if (enabling || previous?.mvuMode != next.mvuMode || previous?.mvuDirective != next.mvuDirective)
            config(next.mvuMode, next.mvuDirective)
        if (enabling || previous?.initialStateTablesJson != next.initialStateTablesJson)
            initial(next.initialStateTablesJson)
    }
}

fun ChatSession.mvuEnabledFor(ownerEnabled: Boolean): Boolean =
    overrides.assistant == null && (if (isGroup) overrides.groupMvuEnabled ?: ownerEnabled else ownerEnabled)

fun ChatSession.mvuProfileId(): String {
    if (!isGroup) return characterId
    val anchor = overrides.groupMvuAnchorCharacterId
    val template = overrides.groupMvuTemplateCharacterId
    if (listOfNotNull(anchor, template).any { it != characterId && it !in memberIds })
        throw StError.Conflict("状态锚点或模板已不属于本群聊")
    return template ?: anchor ?: characterId
}
