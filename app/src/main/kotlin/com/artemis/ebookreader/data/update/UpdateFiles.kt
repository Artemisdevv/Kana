package com.artemis.ebookreader.data.update

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Properties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class ApkIdentity(
    val packageName: String,
    val versionCode: Long,
    val versionName: String?,
    val minSdk: Int,
    val signers: Set<String>,
)

internal interface UpdatePackageInfo {
    val sdk: Int
    val installed: ApkIdentity
    fun currentInstalledVersionCode(): Long = installed.versionCode
    fun inspect(file: File): ApkIdentity?
}

internal fun interface UpdateFileMover {
    fun move(source: File, destination: File): Boolean
}

internal fun verifyApkIdentity(candidate: ApkIdentity?, installed: ApkIdentity, release: KanaRelease, sdk: Int) {
    if (candidate == null || candidate.packageName != installed.packageName ||
        candidate.versionCode != release.code || candidate.versionCode <= installed.versionCode ||
        candidate.versionName != release.version || candidate.minSdk != release.minSdk || candidate.minSdk > sdk
    ) throw UpdateException(UpdateProblem.InvalidApk)
    if (installed.signers.isEmpty() || candidate.signers != installed.signers) throw UpdateException(UpdateProblem.Signing)
}

internal class UpdateFiles(
    private val directory: File,
    private val packages: UpdatePackageInfo,
    private val http: UpdateHttp,
    private val mover: UpdateFileMover = UpdateFileMover { source, destination -> source.renameTo(destination) },
) {
    private val readyDirectory = File(directory, "ready")
    private val apk = File(readyDirectory, "kana-update.apk")
    private val partial = File(directory, "download.part.apk")
    private val metadata = File(directory, "ready.properties")
    private val partialMetadata = File(directory, "ready.part")
    private val backupApk = File(readyDirectory, "kana-update.previous.apk")
    private val backupMetadata = File(readyDirectory, "ready.previous.properties")

    suspend fun cachedNotes(version: String): String? = withContext(Dispatchers.IO) {
        notesFile(version)?.takeIf { it.isFile && it.length() <= 20_000 }?.readText(Charsets.UTF_8)
    }

    suspend fun cacheNotes(version: String, notes: String) = withContext(Dispatchers.IO) {
        writeNotes(version, notes)
    }

    suspend fun recover(): KanaRelease? = withContext(Dispatchers.IO) {
        deleteIfPresent(partial)
        deleteIfPresent(partialMetadata)
        restoreInterruptedPromotion()
        try {
            val saved = readMetadata()
            if (saved != null) {
                verifyFile(apk, saved.release, saved.sha256, currentCoroutineContext()::ensureActive)
                deleteBestEffort(backupApk)
                deleteBestEffort(backupMetadata)
                return@withContext saved.release
            }
        } catch (error: UpdateException) {
            if (error.problem == UpdateProblem.Storage) throw error
            // An incomplete promotion, modified file, or already-installed version is stale.
        } catch (_: IllegalArgumentException) {
            // Invalid local metadata is stale as well.
        } catch (_: IOException) {
            throw UpdateException(UpdateProblem.Storage)
        }
        removeReadyFiles()
        null
    }

    suspend fun download(release: KanaRelease, progress: (Long) -> Unit): File = withContext(Dispatchers.IO) {
        if (!validRelease(release)) throw UpdateException(UpdateProblem.ReleaseMetadata)
        if (!readyDirectory.isDirectory && !readyDirectory.mkdirs()) throw UpdateException(UpdateProblem.Storage)
        partial.delete()
        if (directory.usableSpace < release.size + 16L * 1024 * 1024) throw UpdateException(UpdateProblem.Storage)
        try {
            val digest = withTimeoutOrNull(30 * 60_000L) {
                http.get(release.url, api = false) { input, length, checkActive ->
                    if (length >= 0 && length != release.size) throw UpdateException(UpdateProblem.Incomplete)
                    val saved = openPartial().use { stream ->
                        val hash = copyUpdate(input, stream, release.size, progress, checkActive)
                        diskWrite { stream.fd.sync() }
                        hash
                    }
                    verifyDigest(saved, release.digest)
                    saved
                }
            } ?: throw UpdateException(UpdateProblem.Network)
            currentCoroutineContext().ensureActive()
            verifyApkIdentity(packages.inspect(partial), packages.installed, release, packages.sdk)
            currentCoroutineContext().ensureActive()
            promote(release, digest)
            apk
        } finally {
            partial.delete()
            partialMetadata.delete()
        }
    }

    suspend fun installable(release: KanaRelease): File = withContext(Dispatchers.IO) {
        try {
            val saved = readMetadata()?.takeIf { it.release == release } ?: throw UpdateException(UpdateProblem.InvalidApk)
            verifyFile(apk, release, saved.sha256, currentCoroutineContext()::ensureActive)
            apk
        } catch (error: IOException) {
            removeReadyFiles()
            throw error
        } catch (_: IllegalArgumentException) {
            removeReadyFiles()
            throw UpdateException(UpdateProblem.InvalidApk)
        }
    }

    private fun verifyFile(file: File, release: KanaRelease, savedDigest: String, checkActive: () -> Unit) {
        if (!file.isFile || file.length() != release.size) throw UpdateException(UpdateProblem.Incomplete)
        val digest = file.inputStream().use { copyUpdate(it, null, release.size, {}, checkActive) }
        verifyDigest(digest, savedDigest)
        verifyDigest(digest, release.digest)
        checkActive()
        verifyApkIdentity(packages.inspect(file), packages.installed, release, packages.sdk)
    }

    private fun openPartial(): FileOutputStream = diskWrite { FileOutputStream(partial) }

    private fun promote(release: KanaRelease, digest: String) {
        diskWrite {
            val properties = Properties().apply {
                setProperty("tag", release.tag)
                setProperty("code", release.code.toString())
                setProperty("minSdk", release.minSdk.toString())
                setProperty("size", release.size.toString())
                setProperty("notes", release.notes)
                release.digest?.let { setProperty("digest", it) }
                setProperty("sha256", digest)
            }
            FileOutputStream(partialMetadata).use { stream ->
                properties.store(stream, null)
                stream.fd.sync()
            }
            restoreInterruptedPromotion()
            if (backupApk.exists() || backupMetadata.exists()) throw UpdateException(UpdateProblem.Storage)
            if (apk.exists() != metadata.exists()) throw UpdateException(UpdateProblem.Storage)
            val hadApk = apk.isFile
            val hadMetadata = metadata.isFile
            if (hadApk && (!moveFile(apk, backupApk))) throw UpdateException(UpdateProblem.Storage)
            if (hadMetadata && !moveFile(metadata, backupMetadata)) {
                restoreInterruptedPromotion()
                throw UpdateException(UpdateProblem.Storage)
            }
            if (!moveFile(partial, apk) || !moveFile(partialMetadata, metadata)) {
                rollbackPromotion()
                throw UpdateException(UpdateProblem.Storage)
            }
            try {
                val saved = readMetadata()?.takeIf { it.release == release && it.sha256 == digest }
                    ?: throw UpdateException(UpdateProblem.InvalidApk)
                verifyFile(apk, release, saved.sha256) {}
                runCatching { writeNotes(release.version, release.notes) }
            } catch (error: IOException) {
                rollbackPromotion()
                if (error is UpdateException) throw error
                throw UpdateException(UpdateProblem.Storage)
            }
            deleteBestEffort(backupApk)
            deleteBestEffort(backupMetadata)
        }
    }

    private fun restoreInterruptedPromotion() {
        val hasBackupApk = backupApk.isFile
        val hasBackupMetadata = backupMetadata.isFile
        if (hasBackupApk && hasBackupMetadata) {
            if (isVerifiedReadyPair()) return
            deleteIfPresent(apk)
            deleteIfPresent(metadata)
            if (!moveFile(backupApk, apk)) throw UpdateException(UpdateProblem.Storage)
            if (!moveFile(backupMetadata, metadata)) {
                // Keep the old APK in place and its matching metadata in backup for the next recovery.
                throw UpdateException(UpdateProblem.Storage)
            }
        } else if (hasBackupApk && !apk.exists()) {
            if (!moveFile(backupApk, apk)) throw UpdateException(UpdateProblem.Storage)
        } else if (hasBackupMetadata && !metadata.exists()) {
            if (!moveFile(backupMetadata, metadata)) throw UpdateException(UpdateProblem.Storage)
        }
    }

    private fun rollbackPromotion() {
        if (backupApk.exists() || backupMetadata.exists()) {
            restoreInterruptedPromotion()
        } else {
            deleteIfPresent(apk)
            deleteIfPresent(metadata)
        }
    }

    private fun isVerifiedReadyPair(): Boolean {
        return try {
            val saved = readMetadata() ?: return false
            verifyFile(apk, saved.release, saved.sha256) {}
            true
        } catch (_: IOException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private data class SavedUpdate(val release: KanaRelease, val sha256: String)

    private fun readMetadata(): SavedUpdate? {
        if (!metadata.isFile || metadata.length() > 200_000) return null
        val properties = Properties().apply { metadata.inputStream().use(::load) }
        val release = KanaRelease(
            properties.getProperty("tag") ?: return null,
            properties.getProperty("code")?.toLongOrNull() ?: return null,
            properties.getProperty("minSdk")?.toIntOrNull() ?: return null,
            properties.getProperty("size")?.toLongOrNull() ?: return null,
            properties.getProperty("digest"),
            properties.getProperty("notes", "").take(20_000),
        )
        val hash = properties.getProperty("sha256")?.takeIf(sha256Pattern::matches) ?: return null
        return SavedUpdate(release, hash).takeIf { validRelease(release) }
    }

    suspend fun removeReady() = withContext(Dispatchers.IO) { removeReadyFiles() }

    private fun removeReadyFiles() {
        deleteIfPresent(metadata)
        deleteIfPresent(apk)
        deleteIfPresent(backupMetadata)
        deleteIfPresent(backupApk)
    }

    private fun moveFile(source: File, destination: File): Boolean = mover.move(source, destination)

    private fun notesFile(version: String): File? = version.takeIf { Regex("[0-9]+\\.[0-9]+\\.[0-9]+").matches(it) }
        ?.let { File(directory, "release-notes-$it.txt") }

    private fun writeNotes(version: String, notes: String) {
        val destination = notesFile(version) ?: return
        if (!directory.isDirectory && !directory.mkdirs()) throw UpdateException(UpdateProblem.Storage)
        val temporary = File(directory, "${destination.name}.part")
        FileOutputStream(temporary).use { stream ->
            stream.write(notes.take(20_000).toByteArray(Charsets.UTF_8))
            stream.fd.sync()
        }
        if (destination.exists() && !destination.delete()) throw UpdateException(UpdateProblem.Storage)
        if (!temporary.renameTo(destination)) throw UpdateException(UpdateProblem.Storage)
    }

    private fun deleteIfPresent(file: File) {
        if (file.exists() && !file.delete()) throw UpdateException(UpdateProblem.Storage)
    }

    private fun deleteBestEffort(file: File) {
        if (file.exists()) file.delete()
    }

    companion object {
        const val directoryName = "kana-updates"
    }
}

internal fun copyUpdate(
    input: InputStream,
    output: OutputStream?,
    expectedBytes: Long,
    progress: (Long) -> Unit,
    checkActive: () -> Unit,
): String {
    val sha256 = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    var lastProgress = 0L
    while (true) {
        checkActive()
        val count = input.read(buffer)
        if (count == -1) break
        total += count
        if (total > expectedBytes) throw UpdateException(UpdateProblem.Incomplete)
        if (output != null) diskWrite { output.write(buffer, 0, count) }
        sha256.update(buffer, 0, count)
        if (total - lastProgress >= 256 * 1024 || total == expectedBytes) {
            progress(total)
            lastProgress = total
        }
    }
    if (total != expectedBytes) throw UpdateException(UpdateProblem.Incomplete)
    return sha256.digest().hex()
}

private fun <T> diskWrite(write: () -> T): T = try {
    write()
} catch (_: IOException) {
    throw UpdateException(UpdateProblem.Storage)
}

internal fun verifyDigest(actual: String, expected: String?) {
    if (expected != null && actual != expected) throw UpdateException(UpdateProblem.Digest)
}

internal fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }
