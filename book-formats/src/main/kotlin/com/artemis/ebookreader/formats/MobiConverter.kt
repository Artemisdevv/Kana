package com.artemis.ebookreader.formats

import android.content.Context
import java.io.File
import java.io.RandomAccessFile

internal class MobiConverter(private val context: Context, private val source: File) : BookConverter {
    override var extension = "mobi"
        private set
    override val version = 1

    override fun convert(output: File, sourceDigest: String, check: () -> Unit) {
        val book = extractMobi(context, source, check)
        extension = if (book.variant == 2) "azw3" else "mobi"
        check()
        EpubPackage(output).use {
            if (book.variant == 2) normalizeKf8(book, it, sourceDigest, check)
            else normalizeMobi(book, it, sourceDigest, check)
        }
    }

    companion object {
        fun matches(file: File): Boolean {
            if (file.length() < 68) return false
            val signature = RandomAccessFile(file, "r").use {
                it.seek(60)
                ByteArray(8).also(it::readFully).decodeToString()
            }
            return signature == "BOOKMOBI" || signature == "TEXtREAd"
        }

        // Phase 3A converter-level KF8 entry point; production import keeps rejecting variant 2 until Phase 3B.
        fun convertKf8(context: Context, source: File, output: File, sourceDigest: String, check: () -> Unit) {
            val book = extractMobi(context, source, check)
            if (book.variant != 2) throw ConversionFailure(ConversionProblem.UnsupportedMobi)
            check()
            EpubPackage(output).use { normalizeKf8(book, it, sourceDigest, check) }
        }
    }
}
