package com.simpletavern.core.api

import com.simpletavern.core.model.StError
import com.simpletavern.runtime.sandbox.SandboxManager
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A guest name and metadata only. The picker never receives a host workspace path. */
data class WorkspaceFileEntry(val name: String, val isDirectory: Boolean, val size: Long?)

internal fun File.fileAttributesNoFollow(): BasicFileAttributes =
    Files.readAttributes(toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

internal suspend fun SandboxManager.workspaceEntries(id: String, path: String): List<WorkspaceFileEntry> =
    withContext(Dispatchers.IO) {
        reserveOperation(id).use {
            val parts = path.split('/').filter(String::isNotEmpty)
            if (parts.any { it == "." || it == ".." || '\\' in it || it.any(Char::isISOControl) })
                throw StError.Validation("无效的工作区目录。")
            val dir = resolveInSandbox(id, path, followFinalLink = false)
            var current = resolveInSandbox(id, "/")
            for (part in parts) {
                current = current.resolve(part)
                if (!current.fileAttributesNoFollow().isDirectory) throw StError.Validation("该目录不可访问。")
            }
            if (dir != current || !dir.canRead()) throw StError.Validation("没有权限读取该目录。")
            val entries = mutableListOf<WorkspaceFileEntry>()
            Files.newDirectoryStream(dir.toPath()).use { children ->
                for (child in children) {
                    ensureActive()
                    val name = child.fileName.toString()
                    if ('\\' in name || name.any(Char::isISOControl)) continue
                    val info = try {
                        child.toFile().fileAttributesNoFollow()
                    } catch (_: NoSuchFileException) {
                        continue // A concurrent write removed an entry during enumeration.
                    }
                    if (info.isDirectory || info.isRegularFile) {
                        entries += WorkspaceFileEntry(name, info.isDirectory, info.size().takeIf { info.isRegularFile })
                    }
                }
            }
            entries.sortedWith(compareByDescending<WorkspaceFileEntry> { it.isDirectory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        }
    }
