package com.artemis.ebookreader.formats

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.DataInputStream
import java.io.File
import java.io.RandomAccessFile
import java.io.FilterInputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal enum class CollectionId { Markup, Flow, Resource }

internal data class PartKey(val collection: CollectionId, val uid: Int) {
    init { if (uid !in 0..65535) invalid() }
    override fun toString() = if (collection == CollectionId.Flow) "flow-$uid" else uid.toString()
}

internal fun MatchResult.partKey(): PartKey {
    val collection = if (groupValues[1].equals("flow", true)) CollectionId.Flow else CollectionId.Resource
    return PartKey(collection, groupValues[2].toIntOrNull() ?: invalid())
}

internal class MobiPart(
    val kind: String, val uid: Int, val size: Int, collection: CollectionId, private val load: () -> ByteArray,
) {
    val key = PartKey(collection, uid)
    val bytes get() = load()

    constructor(
        kind: String, uid: Int, bytes: ByteArray,
        collection: CollectionId = when (kind) {
            "html" -> CollectionId.Markup
            "css" -> CollectionId.Flow
            else -> CollectionId.Resource
        },
    ) : this(kind, uid, bytes.size, collection, { bytes })
}

// Private, immediately unlinked scratch. The kernel releases all staged bytes
// on descriptor close or process death. Reap only pre-unlink crash leftovers.
internal class PartStore(context: Context, private val check: () -> Unit) : java.io.Closeable {
    private val data = synchronized(PartStore::class.java) {
        val dir = File(context.cacheDir, "kana-parts")
        if (!dir.isDirectory && !dir.mkdirs()) throw java.io.IOException("Cannot stage MOBI")
        dir.listFiles()?.filter { it.name.matches(Regex("""part-[0-9]+\.tmp""")) }?.forEach { it.delete() }
        val path = File.createTempFile("part-", ".tmp", dir)
        val file = RandomAccessFile(path, "rw")
        if (!path.delete()) {
            file.close()
            throw java.io.IOException("Cannot unlink MOBI scratch")
        }
        file
    }
    private val buffer = ByteArray(65536)

    fun append(input: DataInputStream, kind: String, id: Int, size: Int, collection: CollectionId): MobiPart {
        val offset = data.length()
        data.seek(offset)
        var left = size
        while (left > 0) {
            check()
            val n = minOf(buffer.size, left)
            input.readFully(buffer, 0, n)
            data.write(buffer, 0, n)
            left -= n
        }
        return MobiPart(kind, id, size, collection) {
            check()
            data.seek(offset)
            ByteArray(size).also { bytes ->
                var pos = 0
                while (pos < size) {
                    check()
                    val n = minOf(buffer.size, size - pos)
                    data.readFully(bytes, pos, n)
                    pos += n
                }
            }
        }
    }

    override fun close() = data.close()
}

internal class MobiData(
    val metadata: Map<String, List<String>>,
    val parts: List<MobiPart>,
    val variant: Int,
    val isolatedUid: Int,
    val peakKiB: Int,
)

private class ParserConnection : ServiceConnection {
    val ready = CountDownLatch(1)
    @Volatile var endpoint: IBinder? = null
    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        endpoint = service
        ready.countDown()
    }
    override fun onServiceDisconnected(name: ComponentName) {
        endpoint = null
        ready.countDown()
    }
    override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
    override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
}

private fun IBinder.request(code: Int, write: (Parcel) -> Unit = {}) {
    val data = Parcel.obtain()
    try {
        write(data)
        if (!transact(code, data, null, IBinder.FLAG_ONEWAY)) invalid()
    } finally {
        data.recycle()
    }
}

// Run on the repository's IO dispatcher. Polling bounds cancellation latency even
// when the isolated native decoder has not yet produced a single output record.
internal fun extractMobi(context: Context, file: File, store: PartStore? = null, check: () -> Unit): MobiData {
    check(Looper.myLooper() != Looper.getMainLooper())
    limit(file.length() in 78L..96L * 1024 * 1024)
    check()
    val token = android.os.Binder()
    val connection = ParserConnection()
    val intent = Intent(context, MobiExtractionService::class.java)
    val bound = if (Build.VERSION.SDK_INT >= 29) {
        context.bindIsolatedService(intent, Context.BIND_AUTO_CREATE,
            UUID.randomUUID().toString().replace("-", ""), context.mainExecutor, connection)
    } else context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
    if (!bound) throw ConversionFailure(ConversionProblem.Parser)
    var complete = false
    try {
        val deadline = SystemClock.elapsedRealtime() + 90000
        fun active() {
            check()
            if (SystemClock.elapsedRealtime() >= deadline) throw ConversionFailure(ConversionProblem.Parser)
        }
        while (!connection.ready.await(100, TimeUnit.MILLISECONDS)) active()
        val endpoint = connection.endpoint ?: throw ConversionFailure(ConversionProblem.Parser)
        val (read, write) = ParcelFileDescriptor.createPipe()
        read.use {
            write.use {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { source ->
                    endpoint.request(EXTRACT) { parcel ->
                        parcel.writeStrongBinder(token)
                        parcel.writeFileDescriptor(source.fileDescriptor)
                        parcel.writeFileDescriptor(write.fileDescriptor)
                    }
                }
            }
            val poll = arrayOf(StructPollfd().apply {
                fd = read.fileDescriptor
                events = OsConstants.POLLIN.toShort()
            })
            val stream = object : FilterInputStream(ParcelFileDescriptor.AutoCloseInputStream(read)) {
                override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                    if (len == 0) return 0
                    do { active() } while (Os.poll(poll, 100) == 0)
                    return super.read(bytes, off, minOf(len, 65536))
                }
            }
            return DataInputStream(stream.buffered(65536)).use { input ->
                readExtraction(input, store) { complete = true }
            }
        }
    } catch (error: ConversionFailure) {
        throw error
    } catch (error: java.util.concurrent.CancellationException) {
        throw error
    } catch (error: Exception) {
        throw ConversionFailure(ConversionProblem.Parser, error)
    } finally {
        if (!complete) runCatching { connection.endpoint?.request(ABORT) { it.writeStrongBinder(token) } }
        context.unbindService(connection)
    }
}

// An isolated decoder is untrusted too. Validate lengths before allocating and
// never accept its filenames, URLs or serialized objects.
internal fun readExtraction(input: DataInputStream, store: PartStore?, completed: () -> Unit = {}): MobiData {
    val uid = input.readInt()
    safe(uid > 0 && uid != Process.myUid())
    val metadata = mutableMapOf<String, MutableList<String>>()
    val parts = mutableListOf<MobiPart>()
    var remaining = 64 * 1024 * 1024
    var markup = 16 * 1024 * 1024
    var fields = 0
    var metaBytes = 0
    val seen = mutableSetOf<PartKey>()
    while (true) {
        // Native wire names are ASCII. Check the writeUTF length before allocating.
        val nameSize = input.readUnsignedShort()
        if (nameSize == 0) break
        limit(nameSize <= 32)
        val kind = ByteArray(nameSize).also(input::readFully).toString(Charsets.US_ASCII)
        val index = input.readInt()
        val length = input.readInt()
        limit(length in 0..remaining && kind.length <= 32)
        remaining -= length
        if (index == -1) {
            if (kind !in setOf("title", "author", "language", "publisher", "identifier", "description",
                    "subject", "date", "rights", "asin", "cover", "palmdoc")) invalid()
            metaBytes += length
            limit(++fields <= 512 && length <= 65536 && metaBytes <= 1024 * 1024)
            val value = ByteArray(length).also(input::readFully).decodeToString(throwOnInvalidSequence = true)
            metadata.getOrPut(kind) { mutableListOf() }.add(value)
        } else {
            limit(index in 0..65535 && parts.size < 2048)
            if (kind.length < 3 || kind[1] != ':' || length == 0) invalid()
            val collection = when (kind[0]) {
                'm' -> CollectionId.Markup
                'f' -> CollectionId.Flow
                'r' -> CollectionId.Resource
                else -> invalid()
            }
            val type = kind.substring(2)
            if (type !in setOf("html", "css", "jpg", "png", "gif", "ncx", "ttf", "otf", "svg")) invalid()
            if (collection == CollectionId.Markup && type != "html") invalid()
            if (type == "html" && collection == CollectionId.Resource) invalid()
            if (!seen.add(PartKey(collection, index))) invalid()
            if (type == "html") {
                limit(length <= markup)
                markup -= length
            } else limit(length <= 8 * 1024 * 1024)
            parts += store?.append(input, type, index, length, collection)
                ?: MobiPart(type, index, ByteArray(length).also(input::readFully), collection)
        }
    }
    val status = input.readInt()
    val peak = input.readInt()
    // Wait for cleanup on negative status too. Otherwise an ordinary invalid
    // book can race a rebind by causing an unnecessary process abort.
    if (input.read() != -1) invalid()
    completed()
    return when (status) {
        0, 1, 2 -> MobiData(metadata, parts, status, uid, peak)
        -2 -> throw ConversionFailure(ConversionProblem.Protected)
        -3 -> throw ConversionFailure(ConversionProblem.UnsupportedMobi)
        -4 -> throw ConversionFailure(ConversionProblem.Limit)
        else -> throw ConversionFailure(ConversionProblem.Invalid)
    }
}
