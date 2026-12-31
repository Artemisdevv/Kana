package com.artemis.ebookreader.pdf

import android.content.ContentResolver
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.CancellationSignal
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

/** Gives PDFium a complete, seekable file without adding a document to the library. */
internal object PdfInput {
    private const val HEADER_BYTES = 1024
    private const val MAX_STREAM_BYTES = 256L * 1024 * 1024
    private val signature = "%PDF-".toByteArray(Charsets.US_ASCII)

    // The adapter opens synchronously on the render worker. Scope observation
    // to this request only, including the anonymous file used for pipe inputs.
    private class Observation(val signal: CancellationSignal, var digest: String? = null)
    private val observing = ThreadLocal<Observation>()

    fun <T> observeDigest(signal: CancellationSignal, open: () -> T): Pair<T, String?> {
        check(observing.get() == null)
        val observation = Observation(signal)
        observing.set(observation)
        return try { open() to observation.digest } finally { observing.remove() }
    }

    fun open(context: Context, uri: Uri, external: Boolean, signal: CancellationSignal): ParcelFileDescriptor {
        PdfCapability.requireAvailable()
        val descriptor = acquire(context, uri, external, signal)
        val observation = observing.get()
        if (observation?.signal === signal) {
            try {
                observation.digest = fingerprint(descriptor, signal)
            } catch (failure: Throwable) {
                runCatching { descriptor.close() }
                throw failure
            }
        }
        return descriptor
    }

    private fun fingerprint(descriptor: ParcelFileDescriptor, signal: CancellationSignal): String? {
        val fd = descriptor.fileDescriptor
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        var offset = 0L
        return try {
            val before = Os.fstat(fd)
            if (!OsConstants.S_ISREG(before.st_mode) || before.st_size <= 0) return null
            while (offset < before.st_size) {
                signal.throwIfCanceled()
                val n = Os.pread(fd, buffer, 0, minOf(buffer.size.toLong(), before.st_size - offset).toInt(), offset)
                if (n <= 0) return null
                digest.update(buffer, 0, n)
                offset += n
            }
            val after = Os.fstat(fd)
            if (after.st_size != offset || after.st_mtime != before.st_mtime || after.st_ctime != before.st_ctime)
                null else digest.digest().toHexString()
        } catch (_: ErrnoException) {
            null
        } catch (_: java.io.InterruptedIOException) {
            signal.throwIfCanceled()
            null
        }
    }

    private fun acquire(context: Context, uri: Uri, external: Boolean, signal: CancellationSignal): ParcelFileDescriptor {
        signal.throwIfCanceled()
        if (external && uri.scheme == ContentResolver.SCHEME_FILE) return openPublicFile(uri)

        val asset = context.contentResolver.openAssetFileDescriptor(uri, "r", signal)
            ?: throw FileNotFoundException("Document is unavailable")
        try {
            val descriptor = asset.parcelFileDescriptor
            val wholeFile = asset.startOffset == 0L &&
                (asset.declaredLength == AssetFileDescriptor.UNKNOWN_LENGTH || asset.declaredLength == descriptor.statSize)
            if (wholeFile && isSeekable(descriptor)) {
                checkHeader(descriptor)
                return descriptor
            }
            // createInputStream honors provider-defined offsets and lengths.
            return stage(context.cacheDir, asset.createInputStream(), signal)
        } catch (error: Throwable) {
            runCatching { asset.close() }
            throw error
        }
    }

    @Suppress("DEPRECATION") // Legacy file URIs are limited to public document locations.
    private fun openPublicFile(uri: Uri): ParcelFileDescriptor {
        val file = File(uri.path ?: throw FileNotFoundException()).canonicalFile
        val publicRoots = listOf(Environment.DIRECTORY_DOWNLOADS, Environment.DIRECTORY_DOCUMENTS)
        if (publicRoots.none {
                val root = Environment.getExternalStoragePublicDirectory(it).canonicalFile
                file.path.startsWith(root.path + File.separator)
            }
        ) throw SecurityException("File URI is outside public document storage")

        val raw = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK, 0)
        try {
            if (!OsConstants.S_ISREG(Os.fstat(raw).st_mode)) throw FileNotFoundException()
            return ParcelFileDescriptor.dup(raw).also { descriptor ->
                try {
                    checkHeader(descriptor)
                } catch (error: Throwable) {
                    descriptor.close()
                    throw error
                }
            }
        } finally {
            Os.close(raw)
        }
    }

    private fun isSeekable(file: ParcelFileDescriptor): Boolean = try {
        Os.lseek(file.fileDescriptor, 0, OsConstants.SEEK_CUR)
        true
    } catch (_: ErrnoException) {
        false
    }

    private fun checkHeader(descriptor: ParcelFileDescriptor) {
        val bytes = ByteArray(HEADER_BYTES)
        val size = Os.pread(descriptor.fileDescriptor, bytes, 0, bytes.size, 0)
        requirePdfHeader(bytes, size)
    }

    private fun stage(cache: File, stream: FileInputStream, signal: CancellationSignal): ParcelFileDescriptor {
        stream.use {
            signal.setOnCancelListener { runCatching { stream.close() } }
            try {
                signal.throwIfCanceled()
                val input = BufferedInputStream(stream)
                input.mark(HEADER_BYTES)
                val header = ByteArray(HEADER_BYTES)
                var length = 0
                while (length < header.size) {
                    val read = input.read(header, length, header.size - length)
                    if (read < 0) break
                    length += read
                }
                requirePdfHeader(header, length)
                input.reset()
                return copyToAnonymousFile(cache, input, signal)
            } finally {
                signal.setOnCancelListener(null)
            }
        }
    }

    private fun copyToAnonymousFile(cache: File, input: InputStream, signal: CancellationSignal): ParcelFileDescriptor {
        val scratch = File.createTempFile("pdf-stream-", ".tmp", cache)
        try {
            scratch.outputStream().use { output ->
                val descriptor = ParcelFileDescriptor.open(scratch, ParcelFileDescriptor.MODE_READ_ONLY)
                try {
                    // The two descriptors keep the data alive without a named cache entry.
                    if (!scratch.delete()) throw IOException("Could not prepare temporary storage")
                    val buffer = ByteArray(64 * 1024)
                    var size = 0L
                    while (true) {
                        signal.throwIfCanceled()
                        val count = input.read(buffer)
                        if (count < 0) break
                        size += count
                        if (size > MAX_STREAM_BYTES) throw IOException("Streamed PDF exceeds the temporary size limit")
                        output.write(buffer, 0, count)
                    }
                    return descriptor
                } catch (error: Throwable) {
                    descriptor.close()
                    throw error
                }
            }
        } finally {
            if (scratch.exists()) scratch.delete()
        }
    }

    private fun requirePdfHeader(bytes: ByteArray, size: Int) {
        for (offset in 0..(size - signature.size)) {
            if (signature.indices.all { bytes[offset + it] == signature[it] }) return
        }
        throw IllegalArgumentException("No PDF header")
    }
}
