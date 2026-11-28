package com.artemis.ebookreader.publication

import java.io.IOException
import org.readium.r2.shared.ExperimentalReadiumApi
import org.readium.r2.shared.util.Try
import org.readium.r2.shared.util.Url
import org.readium.r2.shared.util.data.Container
import org.readium.r2.shared.util.data.ReadError
import org.readium.r2.shared.util.file.FileSystemError
import org.readium.r2.shared.util.resource.Resource

/** A detached Readium navigator can still have WebView resource requests in flight. */
@OptIn(ExperimentalReadiumApi::class)
internal class ReaderResourceContainer(
    private val delegate: Container<Resource>,
) : Container<Resource> by delegate {
    private val lock = Any()
    private var active = 0
    private var closed = false

    override fun get(url: Url): Resource? {
        if (!acquire()) return null
        return try {
            delegate[url]?.let { resource -> GuardedResource(resource) }
        } finally {
            release()
        }
    }

    override fun close() {
        val closeNow = synchronized(lock) {
            if (closed) return
            closed = true
            active == 0
        }
        if (closeNow) delegate.close()
    }

    private fun acquire(): Boolean = synchronized(lock) {
        if (closed) return false
        active++
        true
    }

    private fun release() {
        val closeNow = synchronized(lock) {
            active--
            closed && active == 0
        }
        if (closeNow) delegate.close()
    }

    private suspend fun <T> access(action: suspend () -> Try<T, ReadError>): Try<T, ReadError> {
        if (!acquire()) return Try.failure(ReadError.Access(FileSystemError.IO(IOException("Publication closed"))))
        return try {
            action()
        } finally {
            release()
        }
    }

    private inner class GuardedResource(private val resource: Resource) : Resource by resource {
        override suspend fun read(range: LongRange?) = access { resource.read(range) }
        override suspend fun length() = access { resource.length() }
        override suspend fun properties() = access { resource.properties() }
    }
}
