package com.artemis.ebookreader.data.library

import java.io.File
import java.io.FileInputStream
import java.io.IOException

/**
 * Single exporter, immutable published inodes. The monitor serializes descriptor acquisition
 * with path changes. No ZIP, provider or Room call runs under it. A checked-out stream owns
 * its inode through all probe/CRC/payload passes even if a writer unlinks it immediately.
 */
internal class PublicationLeases(private val retired: File, private val rename: (File, File) -> Unit) {
    private val waiting = mutableMapOf<File, File>() // current location -> captured path
    private val locations = mutableMapOf<File, File>()
    private val ready = mutableMapOf<File, FileInputStream>()

    @Synchronized fun capture(file: File) {
        // Prime at most one converted source/publication pair.
        if (ready.size < 2) ready[file] = file.inputStream()
        else track(file, file)
    }

    private fun track(key: File, path: File) {
        locations[key] = path
        waiting[path] = key
    }

    @Synchronized fun open(key: File): FileInputStream {
        ready.remove(key)?.let { return it }
        val path = locations.getValue(key)
        val input = path.inputStream()
        locations.remove(key)
        waiting.remove(path)
        return input
    }

    @Synchronized fun move(from: File, to: File) {
        // Same-path repair must retain atomic replacement for crash safety. Only this
        // exceptional case copies the outgoing generation, before changing the live name.
        waiting[to]?.let { key ->
            val saved = File(retired, key.name)
            to.copyTo(saved, bufferSize = 65536)
            waiting.remove(to)
            track(key, saved)
        }
        rename(from, to)
        waiting.remove(from)?.let { track(it, to) }
    }

    @Synchronized fun delete(file: File): Boolean {
        val key = waiting[file] ?: return file.delete()
        move(file, File(retired, key.name))
        return true
    }

    @Synchronized fun release() {
        waiting.clear()
        locations.clear()
        var failure: IOException? = null
        for (input in ready.values) try { input.close() } catch (e: IOException) { failure = e }
        ready.clear()
        failure?.let { throw it }
    }
}
