package com.artemis.ebookreader.pdf.debug

import android.content.Context
import java.io.File
import java.io.RandomAccessFile

// Debug instrumentation only. Uncompressed native mappings often name base.apk
// instead of the .so. Resolve ELF mapping offsets back to ZIP local headers.
object PdfMappingCheck {
    fun loaded(context: Context): Set<String> {
        val apk = context.applicationInfo.sourceDir
        val names = mutableSetOf<String>()
        val paths = File("/proc/self/maps").readLines()
        check(paths.isNotEmpty())
        RandomAccessFile(apk, "r").use { file ->
            for (line in paths) {
                val columns = line.trim().split(Regex("\\s+"), limit = 6)
                val path = columns.getOrNull(5) ?: continue
                if ("libpdfium" in path) {
                    names.add(path)
                } else if (path == apk) {
                    val offset = columns[2].toLong(16)
                    file.seek(offset)
                    if (file.readInt() != 0x7f454c46) continue
                    val prefix = ByteArray(minOf(offset, 66000).toInt())
                    file.seek(offset - prefix.size)
                    file.readFully(prefix)
                    fun u16(n: Int) = (prefix[n].toInt() and 255) or ((prefix[n + 1].toInt() and 255) shl 8)
                    for (start in prefix.size - 30 downTo 0) {
                        if (u16(start) != 0x4b50 || u16(start + 2) != 0x0403) continue
                        val length = u16(start + 26)
                        if (start + 30 + length + u16(start + 28) != prefix.size) continue
                        val name = String(prefix, start + 30, length, Charsets.UTF_8)
                        if ("libpdfium" in name) names.add(name)
                        break
                    }
                }
            }
        }
        return names
    }
}
