package com.artemis.ebookreader.data.backup

import com.artemis.ebookreader.data.library.*
import java.io.*
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExternalPdfIdentityTest {
    @get:Rule val temp = TemporaryFolder()
    private val text = "%PDF-1.7\n" + "private content".repeat(12000)
    private val digest = text.fingerprint()
    private val row = ExternalPdfReading("content://private/a.pdf", "A", 1234, "pdf:2:1:0.20:0.30:1.1:2", 4, true)
    private val detached = row.copy(uri = "kana-detached:${"row".fingerprint()}:$digest", ownsReadGrant = false)
    private val linked = row.copy(uri = "kana-linked:$digest:${row.uri}")
    private val history = setOf(Category.HISTORY)
    private val target = object : BackupDestination {
        val file by lazy { temp.newFile() }
        override fun open() = file.outputStream()
        override fun remove() = file.delete()
    }

    private fun operation(rows: List<ExternalPdfReading>, open: (String) -> InputStream) =
        BackupOperation({ _, _, write -> write(Snapshot(BackupRows(external = rows), emptyMap(), openExternal = open)) }, "test")

    @Test fun ordinaryReadKeysRoundTripExactLocationsAndRejectOtherSessions() {
        for (location in listOf(row.uri, "content://books/a%25:b", "file:///storage/Download/doc.pdf")) {
            val saved = row.copy(uri = externalReadingKey(location, digest))
            assertEquals(location, saved.localDocument)
            assertEquals(digest, saved.contentIdentity)
            assertTrue(saved.acceptsSession(digest))
            assertFalse(saved.acceptsSession(null))
            assertFalse(saved.acceptsSession("replacement".fingerprint()))
        }
        assertTrue(runCatching { externalReadingKey(row.uri, "") }.isFailure)
    }

    @Test fun matchingAndSameSizeMismatch() {
        assertTrue(detached.matchesDocument({ text.byteInputStream() }) {})
        assertFalse(detached.matchesDocument({ text.replace('p', 'q').byteInputStream() }) {})
        assertFalse(detached.matchesDocument({ throw SecurityException() }) {})
        assertTrue(linked.matchesDocument({ text.byteInputStream() }) {})
        assertEquals(row.uri, linked.localDocument)
        assertNull(detached.localDocument)
    }

    @Test fun unverifiedSessionCannotOverwriteLinkedCheckpoint() {
        assertTrue(row.acceptsSession(null))
        assertFalse(linked.acceptsSession(null))
        assertFalse(linked.acceptsSession("other".fingerprint()))
        assertTrue(linked.acceptsSession(digest))
        assertFalse(detached.acceptsSession(digest))
    }

    @Test fun legacyMetadataHashNeverCountsAsContent() {
        val legacy = detached.copy(uri = "kana-detached:$digest")
        assertNull(legacy.contentIdentity)
        assertFalse(legacy.matchesDocument({ error("no read expected") }) {})
    }

    @Test fun boundedProgressAndNoBytesOrGrants() = runBlocking {
        val events = mutableListOf<BackupProgress>()
        val result = operation(listOf(linked)) { text.byteInputStream() }.run(target, history) { events += it }
        assertEquals(BackupResult.Success(0, 1), result)
        val bytes = events.filter { it.stage == Stage.EXTERNAL_PDFS }.map { it.bytes }
        assertEquals(text.length.toLong(), bytes.last())
        assertTrue(bytes.zipWithNext().all { (a, b) -> b - a in 1..65536 })
        ZipFile(target.file).use { file ->
            assertEquals(3, file.size())
            val payload = file.entries().asSequence().joinToString { file.getInputStream(it).bufferedReader().use { it.readText() } }
            assertTrue(digest in payload && row.checkpoint in payload)
            assertFalse("content://" in payload || "private content" in payload || "ownsReadGrant" in payload)
        }
    }

    @Test fun unavailableAndRevokedStillKeepAllCheckpoints() = runBlocking {
        val rows = (0..3).map { linked.copy(uri = "kana-linked:$digest:content://private/$it") }
        val result = operation(rows) {
            when (it.last()) {
                '0' -> throw SecurityException("revoked")
                '1' -> throw FileNotFoundException()
                '2' -> object : ByteArrayInputStream(text.toByteArray()) {
                    override fun close() = throw IOException("provider")
                }
                else -> text.byteInputStream()
            }
        }.run(target, history)
        assertEquals(BackupResult.Success(0, 4, 3), result)
        ZipFile(target.file).use { zip ->
            fun read(path: String) = zip.getInputStream(zip.getEntry(path)).bufferedReader().use { it.readText() }
            assertEquals((0..3).associateWith { digest }, strictJson(read("manifest.json")).jsonObject.externalIdentities(true, 4))
            assertEquals(4, read("data/history.ndjson").lineSequence().count { row.checkpoint in it })
        }
    }

    @Test fun cancellationClosesSourceAndRemovesDestination() = runBlocking {
        var closed = false
        val op = operation(listOf(linked)) {
            object : ByteArrayInputStream(text.toByteArray()) {
                override fun close() { closed = true }
            }
        }
        val result = op.run(target, history) { if (it.stage == Stage.EXTERNAL_PDFS && it.bytes > 0) op.cancel() }
        assertEquals(BackupResult.Cancelled(true), result)
        assertTrue(closed)
        assertFalse(target.file.exists())
    }

    @Test fun detachedIdentitySurvivesReexportAndLinkedChangesCannotRebind() = runBlocking {
        var reads = 0
        val result = operation(listOf(detached, linked)) {
            reads++
            assertEquals(row.uri, it)
            "different".byteInputStream()
        }.run(target, history)
        assertEquals(1, reads)
        assertEquals(BackupResult.Success(0, 2, 1), result)
        ZipFile(target.file).use { zip ->
            val manifest = zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().use { it.readText() }
            assertEquals(mapOf(0 to digest, 1 to digest), strictJson(manifest).jsonObject.externalIdentities(true, 4))
        }
    }

    @Test fun readableLegacyUriCannotSupplyHistoricalIdentity() = runBlocking {
        var reads = 0
        val result = operation(listOf(row)) { reads++; text.byteInputStream() }.run(target, history)
        assertEquals(0, reads)
        assertEquals(BackupResult.Success(0, 1, 1), result)
        ZipFile(target.file).use { zip ->
            fun read(path: String) = zip.getInputStream(zip.getEntry(path)).bufferedReader().use { it.readText() }
            assertFalse("externalPdfSha256" in read("manifest.json"))
            assertTrue(row.checkpoint in read("data/history.ndjson"))
        }
    }

    @Test fun noHistoryNoSourceRead() = runBlocking {
        val result = operation(listOf(row)) { error("history not selected") }.run(target, setOf(Category.SETTINGS))
        assertEquals(BackupResult.Success(0, 0), result)
    }

    @Test fun invalidMappingRejected() {
        fun mapping(key: String, value: String) = record("externalPdfSha256" to record(key to value))
        assertTrue(record().externalIdentities(false, 0).isEmpty())
        assertTrue(runCatching { mapping("0", digest).externalIdentities(false, 0) }.isFailure)
        for (bad in listOf("-1", "4", "00", "+1", "2147483648", "abc"))
            assertTrue(runCatching { mapping(bad, digest).externalIdentities(true, 4) }.isFailure)
        for (bad in listOf("", digest.uppercase(), digest.dropLast(1), "content://private"))
            assertTrue(runCatching { mapping("0", bad).externalIdentities(true, 4) }.isFailure)
    }
}
