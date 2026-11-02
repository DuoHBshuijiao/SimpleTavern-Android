package com.simpletavern.core.data

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.simpletavern.core.model.StError
import java.io.File

/**
 * All user files live under app-managed internal storage.
 * Absolute source paths from imports are never used as live handles.
 */
class StoragePaths(context: Context) {
    // Resolve only the framework-provided app data prefix (e.g. Android's /data/user/0 alias).
    // Never canonicalize an existing user-controlled managed root and thereby bless a redirected link.
    private val appData = context.dataDir.canonicalFile
    private val appFiles = context.filesDir.let { declared ->
        if (declared.parentFile?.canonicalFile != appData) throw StError.Validation("framework files directory is outside app data")
        val file = appData.resolve(declared.name)
        if (!isPlainDirectory(file, Os.lstat(file.path).st_mode)) throw StError.Validation("framework files directory is linked or unavailable")
        file
    }
    val root: File = directory(appFiles, "st")
    val attachments: File = directory(root, "attachments")
    val sandboxes: File = directory(root, "sandboxes")
    val importStaging: File = directory(root, "import_staging")
    val importInputs: File = directory(root, "import_inputs")
    val copyInputs: File = directory(root, "copy_inputs")
    val speechStaging: File = directory(root, "speech_staging")
    val backups: File = directory(root, "backups")
    val logs: File = directory(root, "logs")
    val credentials: File = directory(root, "credentials")

    private fun directory(parent: File, name: String): File {
        val file = parent.resolve(name)
        // JVM tests (Robolectric) answer a missing path with an empty mode instead of ENOENT.
        val existing = try { Os.lstat(file.path).takeUnless { it.st_mode and OsConstants.S_IFMT == 0 && !file.exists() } }
            catch (error: ErrnoException) { if (error.errno == OsConstants.ENOENT) null else throw StError.Validation("managed storage unavailable") }
        if (existing == null) {
            if (!file.mkdir()) throw StError.Validation("cannot create managed storage")
        } else if (!isPlainDirectory(file, existing.st_mode)) throw StError.Validation("managed storage root is linked or not a directory")
        if (file.canonicalFile != file.absoluteFile) throw StError.Validation("managed storage root is redirected")
        return file
    }

    /** A directory that is not a link. A device always reports the file type in [mode]; if a JVM test (Robolectric)
     *  reports none, java.nio answers instead, without following links. */
    private fun isPlainDirectory(file: File, mode: Int): Boolean =
        if (mode and OsConstants.S_IFMT != 0) OsConstants.S_ISDIR(mode)
        else java.nio.file.Files.isDirectory(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)

    fun attachmentFile(relativePath: String): File = attachments.resolve(relativePath)
    fun sandboxRoot(sandboxId: String): File {
        require(sandboxId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "invalid sandbox id" }
        return sandboxes.resolve(sandboxId)
    }
}
