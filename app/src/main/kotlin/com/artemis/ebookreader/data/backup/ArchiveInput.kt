package com.artemis.ebookreader.data.backup

import android.content.ContentResolver
import android.net.Uri
import java.io.*
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.Inflater

internal fun interface BackupInput {
    fun open(): InputStream
}

internal class BackupDocument(private val resolver: ContentResolver, private val uri: Uri) : BackupInput {
    init { require(uri.scheme == ContentResolver.SCHEME_CONTENT) }
    override fun open() = resolver.openInputStream(uri) ?: throw IOException("Backup provider unavailable")
}

internal data class ReadLimits(
    val expanded: Long = 256L shl 30,
    val compressed: Long = 260L shl 30,
    val metadata: Long = 32L shl 20,
    val entries: Int = 100_000,
    val records: Int = 200_000,
    val line: Int = 2 shl 20,
    val manifest: Int = 12 shl 20,
    val depth: Int = 32,
    val tokens: Int = 500_000,
    val ratioThreshold: Long = 128L shl 20,
)

internal data class Directory(val entries: Map<String, Payload>, val bytes: Long, val expanded: Long)

// Strict inverse of StreamingZip. No seeking, extraction by filename, or trust in declared sizes.
// Raw inflater lookahead is pushed back before consuming the signed ZIP64 descriptor.
internal class ArchiveInput(
    stream: InputStream, private val limits: ReadLimits, private val progress: (Long) -> Unit,
) {
    private val input = PushbackInputStream(stream.buffered(65536), 65536)
    private val packed = ByteArray(65536)
    private val plain = ByteArray(65536)
    private var offset = 0L
    private var expanded = 0L
    private var metadata = 0L
    private data class Entry(val payload: Payload, val offset: Long, val crc: Long, val packed: Long)

    private fun number(n: Int = 4): Long {
        var result = 0L
        repeat(n) { index ->
            val b = input.read()
            if (b < 0) throw EOFException("Truncated backup")
            result = result or (b.toLong() shl (8 * index))
        }
        offset += n
        require(result >= 0 && offset <= limits.compressed) { "Invalid ZIP64 value" }
        return result
    }

    private fun expect(value: Long, width: Int = 4) {
        require(number(width) == value) { "Invalid ZIP structure at $offset" }
    }

    private fun name(central: Boolean): String {
        val length = number(2).toInt()
        require(length in 1..80)
        expect(if (central) 28 else 20, 2)
        if (central) {
            expect(0, 6)
            expect(0)
            expect(0xffffffff)
        }
        val path = buildString { repeat(length) { append(number(1).toInt().toChar()) } }
        require(path.matches(PATH)) { "Unexpected backup path" }
        expect(1, 2)
        expect(if (central) 24 else 16, 2)
        return path
    }

    private fun flags(): Boolean {
        expect(45, 2)
        val method = number(2)
        require(method == 0L || method == 8L) { "Unsupported ZIP flags" }
        expect(method, 2)
        expect(0x00210000)
        return method == 0L
    }

    private fun sizes() {
        expect(0xffffffff)
        expect(0xffffffff)
    }

    private fun body(stored: Boolean, length: Long, consume: (Int) -> Unit) {
        if (stored) {
            var remaining = length
            while (remaining > 0) {
                val n = input.read(plain, 0, minOf(remaining, plain.size.toLong()).toInt())
                if (n <= 0) throw EOFException()
                offset += n
                consume(n)
                remaining -= n
            }
            return
        }
        val inflater = Inflater(true)
        var last = 0
        try {
            while (!inflater.finished()) {
                if (inflater.needsInput()) {
                    last = input.read(packed)
                    if (last <= 0) throw EOFException()
                    inflater.setInput(packed, 0, last)
                }
                val before = inflater.remaining
                val n = inflater.inflate(plain)
                offset += before - inflater.remaining
                require(n > 0 || inflater.finished() || before > inflater.remaining)
                consume(n)
            }
            input.unread(packed, last - inflater.remaining, inflater.remaining)
        } finally {
            inflater.end()
        }
    }

    fun read(preliminary: (Directory) -> Unit = {}, destination: (String) -> OutputStream): Directory {
        val entries = linkedMapOf<String, Entry>()
        while (true) {
            progress(offset)
            val start = offset
            expect(0x04034b50)
            require(entries.size < limits.entries)
            val stored = flags()
            val declared = number()
            sizes()
            val path = name(false)
            require(path !in entries) { "Duplicate entry" }
            val length = number(8)
            expect(length, 8)
            if (!stored) require(length == 0L && declared == 0L)
            val binary = path.startsWith("objects/")
            val bound = when (path) {
                "complete.sha256" -> 65L
                "manifest.json" -> limits.manifest.toLong()
                else -> if (binary) limits.expanded else limits.metadata
            }
            require(length <= minOf(bound, limits.expanded - expanded))
            val crc = CRC32()
            val digest = MessageDigest.getInstance("SHA-256")
            val data = offset
            var size = 0L
            destination(path).use { sink ->
                body(stored, length) { n ->
                    size += n
                    expanded += n
                    if (!binary) metadata += n
                    require(size <= bound && expanded <= limits.expanded && metadata <= limits.metadata &&
                        offset <= limits.compressed) { "Backup exceeds streaming limits" }
                    if (binary && size > limits.ratioThreshold) require(size <= (offset - data) * 1000) {
                        "Suspicious object expansion"
                    }
                    progress(offset)
                    crc.update(plain, 0, n)
                    digest.update(plain, 0, n)
                    sink.write(plain, 0, n)
                }
            }
            val compressed = offset - data
            if (stored) require(declared == crc.value) else {
                expect(0x08074b50)
                expect(crc.value)
                expect(compressed, 8)
                expect(size, 8)
            }
            val sha = digest.digest().toHexString()
            if (binary) require(path == "objects/$sha" && size > 0) { "Invalid book digest" }
            val payload = Payload(path, size, sha, if (stored) "store" else "deflate")
            if (path == "complete.sha256") require(entries.keys.lastOrNull() == "manifest.json")
            entries[path] = Entry(payload, start, crc.value, compressed)
            if (path == "complete.sha256") break
        }
        val directory = offset
        val payloads = entries.mapValues { it.value.payload }
        preliminary(Directory(payloads, offset + entries.keys.sumOf { 74L + it.length } + 98, expanded))
        for ((path, entry) in entries) {
            progress(offset)
            expect(0x02014b50)
            expect(45, 2)
            require(flags() == (entry.payload.method == "store"))
            expect(entry.crc)
            sizes()
            require(name(true) == path)
            expect(entry.payload.size, 8)
            expect(entry.packed, 8)
            expect(entry.offset, 8)
        }
        val end = offset
        expect(0x06064b50)
        expect(44, 8)
        expect(45, 2)
        expect(45, 2)
        expect(0, 8)
        repeat(2) { expect(entries.size.toLong(), 8) }
        expect(end - directory, 8)
        expect(directory, 8)
        expect(0x07064b50)
        expect(0)
        expect(end, 8)
        expect(1)
        expect(0x06054b50)
        expect(0)
        repeat(3) { expect(0xffffffff) }
        expect(0, 2)
        require(input.read() == -1) { "Trailing backup bytes" }
        return Directory(payloads, offset, expanded)
    }

    private companion object {
        val PATH = Regex("objects/[0-9a-f]{64}|data/(catalog|history|progress|bookmarks|highlights|reader|settings)[.]ndjson|manifest[.]json|complete[.]sha256")
    }
}
