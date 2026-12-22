package nl.diments.requestify.core.update

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import nl.diments.requestify.core.storage.AppJson

/**
 * A downloaded, verified update waiting to be installed. [attempts]: installs tried so far; [from]: the version that
 * started the last attempt (so the next start can say "updated from … to …"). Names are stable.
 */
@Serializable
data class PendingUpdate(
    val version: String,
    val msiFile: String,
    val sha256: String,
    val notes: String,
    val pageUrl: String,
    val attempts: Int = 0,
    val from: String? = null,
)

/**
 * A download of [version] that failed at [atEpochMs] (F-5): it is tried again a day later, or at once for a newer
 * release, and logged once per version, also across runs. Names are stable.
 */
@Serializable
data class FailedDownload(val version: String, val atEpochMs: Long)

/** Requestify was just updated: the "Bijgewerkt" card shows this until the streamer closes it. Names are stable. */
@Serializable
data class JustUpdated(val from: String, val to: String, val notes: String)

/**
 * The updater's notes in its own folder ([dir], `%LOCALAPPDATA%\Requestify-updates`): the pending update with its
 * MSI, the install helper's exit code (`install-exit-code.txt`) and the "just updated" note. Nothing here throws: a
 * file that cannot be read reads as nothing, and a failed write is the same as no note (the next check tries again).
 */
class UpdateStore(val dir: Path) {
    private val pendingFile get() = dir.resolve("pending.json")
    private val justUpdatedFile get() = dir.resolve("just-updated.json")
    private val failedDownloadFile get() = dir.resolve("failed-download.json")

    /** Written by the install helper (`desktop/UpdateLauncher`) once `msiexec` ends. */
    val exitCodeFile: Path get() = dir.resolve("install-exit-code.txt")

    fun pending(): PendingUpdate? = read(pendingFile, PendingUpdate.serializer())

    fun savePending(p: PendingUpdate) = write(pendingFile, PendingUpdate.serializer(), p)

    /**
     * Forgets the pending update and deletes every downloaded installer (whole or partial). One that was just verified
     * and is about to take its place stays ([clearVerified]).
     */
    fun clearPending() {
        delete(pendingFile)
        deleteEndingIn(".msi", ".msi.part")
    }

    /** Where a verified download waits for a moment, while the update it replaces goes ([clearPending]). */
    fun verifiedFile(msiFile: String): Path = dir.resolve("$msiFile.verified")

    /** Deletes verified downloads that never took their place: the app ended just then, or the move failed. */
    fun clearVerified() = deleteEndingIn(".msi.verified")

    private fun deleteEndingIn(vararg suffixes: String) {
        try {
            Files.newDirectoryStream(dir).use { files ->
                files.filter { file -> suffixes.any(file.fileName.toString()::endsWith) }.forEach(::delete)
            }
        } catch (_: Exception) {
        }
    }

    /**
     * Counts one more install attempt of the pending update, started by version [from], and returns it; null when
     * nothing is pending, and when the count could not be saved: an install whose attempt is not on disk would be
     * tried again at every start, without end.
     */
    fun markAttempt(from: String? = null): PendingUpdate? {
        val next = pending()?.let { it.copy(attempts = it.attempts + 1, from = from ?: it.from) } ?: return null
        savePending(next)
        return next.takeIf { pending() == it }
    }

    fun lastExitCode(): Int? = try {
        if (Files.exists(exitCodeFile)) Files.readString(exitCodeFile).trim().toIntOrNull() else null
    } catch (_: Exception) {
        null
    }

    fun clearExitCode() = delete(exitCodeFile)

    fun failedDownload(): FailedDownload? = read(failedDownloadFile, FailedDownload.serializer())

    fun saveFailedDownload(f: FailedDownload) = write(failedDownloadFile, FailedDownload.serializer(), f)

    fun clearFailedDownload() = delete(failedDownloadFile)

    fun justUpdated(): JustUpdated? = read(justUpdatedFile, JustUpdated.serializer())

    fun saveJustUpdated(j: JustUpdated) = write(justUpdatedFile, JustUpdated.serializer(), j)

    fun clearJustUpdated() = delete(justUpdatedFile)

    private fun <T> read(file: Path, serializer: KSerializer<T>): T? = try {
        if (Files.exists(file)) AppJson.instance.decodeFromString(serializer, Files.readString(file)) else null
    } catch (_: Exception) {
        null
    }

    private fun <T> write(file: Path, serializer: KSerializer<T>, value: T) {
        try {
            Files.createDirectories(dir)
            val tmp = file.resolveSibling("${file.fileName}.tmp")
            Files.writeString(tmp, AppJson.instance.encodeToString(serializer, value))
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
        }
    }

    private fun delete(file: Path) {
        try {
            Files.deleteIfExists(file)
        } catch (_: Exception) {
        }
    }
}
