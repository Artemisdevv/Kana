package com.artemis.ebookreader.formats

import android.content.Context
import java.io.File
import java.io.RandomAccessFile

internal class MobiConverter(private val context: Context, private val source: File) : BookConverter {
    override var extension = "mobi"
        private set
    override val version = ConversionVersion

    override fun convert(output: File, sourceDigest: String, check: () -> Unit) {
        PartStore(context, check).use { store ->
            val book = extractMobi(context, source, store, check)
            extension = if (book.variant == 2) "azw3" else "mobi"
            check()
            EpubPackage(output).use {
                if (book.variant == 2) normalizeKf8(book, it, sourceDigest, check)
                else normalizeMobi(book, it, sourceDigest, check)
            }
        }
    }

    companion object {
        fun matches(file: File): Boolean {
            if (file.length() < 68) return false
            return RandomAccessFile(file, "r").use { input ->
                input.seek(60)
                val signature = ByteArray(8).also(input::readFully).decodeToString()
                if (signature != "BOOKMOBI" && signature != "TEXtREAd") return@use false
                if (input.length() < 94) invalid()
                input.seek(76)
                val count = input.readUnsignedShort()
                limit(count <= 32768)
                val first = input.readInt()
                input.skipBytes(4)
                val second = input.readInt()
                if (count < 2 || first < 78 + 8 * count || second > input.length() ||
                    second.toLong() - first < 16) invalid()
                input.seek(first.toLong())
                val compression = input.readUnsignedShort()
                input.seek(first + 8L)
                if (input.readUnsignedShort() !in 1 until count) invalid()
                if (signature == "BOOKMOBI") {
                    input.seek(first + 16L)
                    if (second - first < 40 || input.readInt() != 0x4d4f4249 ||
                        input.readInt() !in 24..(second - first - 16)) invalid()
                } else if (compression !in 1..2) invalid()
                true
            }
        }

        fun convertKf8(context: Context, source: File, output: File, sourceDigest: String, check: () -> Unit) {
            PartStore(context, check).use { store ->
                val book = extractMobi(context, source, store, check)
                if (book.variant != 2) throw ConversionFailure(ConversionProblem.UnsupportedMobi)
                check()
                EpubPackage(output).use { normalizeKf8(book, it, sourceDigest, check) }
            }
        }
    }
}
