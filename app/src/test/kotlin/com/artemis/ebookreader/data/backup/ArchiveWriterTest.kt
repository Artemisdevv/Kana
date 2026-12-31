package com.artemis.ebookreader.data.backup

import com.artemis.ebookreader.data.library.*
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArchiveWriterTest {
    @get:Rule val temp = TemporaryFolder()
    private val formats = listOf("epub", "pdf", "fb2", "fb2.zip", "mobi", "azw3")
    private fun ByteArray.hash() = MessageDigest.getInstance("SHA-256").digest(this).toHexString()

    private fun fixture(): Snapshot {
        val pins = mutableMapOf<String, File>()
        fun pin(text: String, ext: String): String {
            val data = text.repeat(4096).toByteArray()
            val hash = data.hash()
            pins["$hash.$ext"] = temp.newFile().apply { writeBytes(data) }
            return hash
        }
        val assets = formats.mapIndexed { i, format ->
            val converted = i >= 2
            val extension = if (format == "fb2.zip") "zip" else format
            val source = pin(format, extension)
            val digest = if (converted) pin("normalized$i", "epub") else source
            ImportedFile(digest, format, pins.getValue("$digest." + if (converted) "epub" else extension).length(),
                "present", source.takeIf { converted }, pins.getValue("$source.$extension").length().takeIf { converted },
                2.takeIf { converted }, true, "spine".takeIf { converted })
        }
        val books = assets.map {
            Book(it.format, it.sha256, "Title", "[]", null, null, null, "/private/title", 1)
        }
        val state = ReadingState("fb2", 123, 111, "raw locator", "chapter", 1.0, 135)
        val rows = BackupRows(
            books + books.first().copy(bookId = "duplicate"), assets, listOf(state),
            listOf(UnresolvedPosition(42, "old", state.copy(locator = "old locator"))),
            listOf(ExternalPdfReading("content://private", "document", 56, "pdf:1:0:0:0:1", 2, true)),
            listOf(Bookmark("b", "fb2", "unresolved:old:b:key", "bookmark raw", null, "excerpt", 10, 1, null, 0.3)),
            listOf(Highlight("h", "fb2", "unresolved:old:h:key", "range raw", "quote", null, "yellow",
                "note\n🖊", 3, 4, 2, null)),
        )
        return Snapshot(rows, pins, mapOf("reader_scroll" to true, "library_file_types" to setOf("pdf", "fb2"),
            "dismissed_update_release_code" to 15L, "credential" to "private"),
            mapOf("paginated" to true, "token" to "private"))
    }

    private fun operation(data: Snapshot) = BackupOperation({ _, _, write -> write(data) }, "test")
    private open class Target(val file: File) : BackupDestination {
        override fun open(): OutputStream = file.outputStream()
        override fun remove() = file.delete()
    }

    private fun export(
        data: Snapshot = fixture(), categories: Set<Category> = Category.full,
        compression: Compression = Compression.BALANCED, observe: (BackupProgress) -> Unit = {},
    ): File {
        val file = temp.newFile()
        val result = runBlocking { operation(data).run(Target(file), categories, compression, observe) }
        if (result is BackupResult.Failure) throw result.cause
        assertTrue(result is BackupResult.Success)
        return file
    }

    private fun ZipFile.bytes(path: String) = getInputStream(getEntry(path)).use { it.readBytes() }
    private fun ZipFile.rows(name: String) = bytes("data/$name.ndjson").decodeToString().lineSequence()
        .filter { it.isNotEmpty() }.map { Json.parseToJsonElement(it).jsonObject }.toList()
    private fun ZipFile.manifest() = Json.parseToJsonElement(bytes("manifest.json").decodeToString()).jsonObject

    @Test fun fullCatalogAndIntegrity() {
        assertTrue(Regex("""Kana_Backup_\d{4}-\d\d-\d\d_\d\d-\d\d-\d\d\.kanabk""").matches(backupFilename()))
        val data = fixture()
        val events = mutableListOf<BackupProgress>()
        ZipFile(export(data, observe = { events += it })).use { zip ->
            val manifest = zip.manifest()
            assertEquals("1", manifest["formatVersion"].toString())
            assertEquals(7, manifest["categories"]!!.jsonArray.size)
            assertEquals(zip.bytes("manifest.json").hash(), zip.bytes("complete.sha256").decodeToString().trim())
            val books = manifest["books"]!!.jsonArray
            assertEquals(7, books.size)
            assertEquals(7, zip.rows("catalog").size)
            assertFalse(zip.rows("catalog").toString().contains("private"))
            for ((index, format) in formats.withIndex()) {
                val book = books[index].jsonObject
                val asset = data.rows.assets[index]
                assertEquals(format, book["format"]!!.jsonPrimitive.content)
                assertEquals(asset.sourceSha256 ?: asset.sha256, book["original"]!!.jsonObject["sha256"]!!.jsonPrimitive.content)
                if (index >= 2) {
                    assertEquals("2", book["converterVersion"].toString())
                    assertEquals(asset.sha256, book["normalized"]!!.jsonObject["sha256"]!!.jsonPrimitive.content)
                } else assertEquals(JsonNull, book["normalized"])
            }
            val entries = manifest["entries"]!!.jsonArray
            assertEquals(10, entries.count { it.jsonObject["path"]!!.jsonPrimitive.content.startsWith("objects/") })
            assertEquals(zip.size(), entries.size + 2)
            for (entry in entries.map { it.jsonObject }) {
                val bytes = zip.bytes(entry["path"]!!.jsonPrimitive.content)
                assertEquals(bytes.hash(), entry["sha256"]!!.jsonPrimitive.content)
                assertEquals(bytes.size.toString(), entry["size"].toString())
            }
            assertEquals(zip.size(), events.last().entries)
            assertEquals(7, events.last().books)
            assertEquals(events.last().totalBytes, events.last().bytes)
        }
    }

    @Test fun readingOnlyPreservesUnresolvedAndExternalWithoutGrants() {
        ZipFile(export(categories = Category.readingOnly)).use { zip ->
            assertEquals(1, zip.rows("catalog").size)
            assertTrue(zip.manifest()["books"].toString().contains("omitted"))
            assertFalse(zip.entries().asSequence().any { it.name.startsWith("objects/") })
            val positions = zip.rows("progress")
            assertEquals("1.0", positions.first()["progression"].toString())
            assertEquals("old locator", positions.last()["locator"]!!.jsonPrimitive.content)
            assertEquals("42", positions.last()["archiveId"].toString())
            assertFalse(positions.first().containsKey("lastReadAt"))
            val history = zip.rows("history")
            assertEquals("135", history.first()["historyHiddenAt"].toString())
            assertTrue(history.last().toString().contains("externalExcluded"))
            assertFalse(history.toString().contains("private"))
            assertTrue(zip.rows("bookmarks").single().toString().contains("unresolved:old:b:key"))
            val highlight = zip.rows("highlights").single()
            assertEquals("note\n🖊", highlight["note"]!!.jsonPrimitive.content)
            assertEquals("unresolved:old:h:key", highlight["rangeKey"]!!.jsonPrimitive.content)
        }
    }

    @Test fun fullBackupStoresSharedCoverOnceAndKeepsBookAssociations() {
        val data = fixture()
        val bytes = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 1, 2, 0xff.toByte(), 0xd9.toByte())
        val file = temp.newFile().apply { writeBytes(bytes) }
        val digest = bytes.hash()
        val first = data.rows.books.first()
        val duplicate = data.rows.books.last()
        val part = Part(digest, "jpg", bytes.size.toLong(), first.assetSha256)
        val snapshot = data.copy(
            pins = data.pins + (part.filename to file),
            covers = mapOf(first.bookId to part, duplicate.bookId to part.copy(coverFor = duplicate.assetSha256)),
        )
        ZipFile(export(snapshot)).use { zip ->
            val entries = zip.manifest()["entries"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content }
            assertEquals(1, entries.count { it == "objects/$digest" })
            val books = zip.manifest()["books"]!!.jsonArray.map { it.jsonObject }
            for (id in listOf(first.bookId, duplicate.bookId)) {
                val row = books.single { it["bookId"]!!.jsonPrimitive.content == id }
                assertEquals(digest, row["cover"]!!.jsonObject["sha256"]!!.jsonPrimitive.content)
            }
            assertArrayEquals(bytes, zip.bytes("objects/$digest"))
        }
    }

    @Test fun bothCreationPresetsWritePortablePreferences() {
        for (full in listOf(true, false)) {
            val choice = com.artemis.ebookreader.app.ExportChoice(full)
            ZipFile(export(categories = choice.categories)).use { zip ->
                assertEquals("""{"reader":{"reader_scroll":true},"pdf":{"paginated":true}}""", zip.rows("reader").single().toString())
                assertEquals("""{"library_file_types":["fb2","pdf"]}""", zip.rows("settings").single().toString())
                assertEquals(full, zip.entries().asSequence().any { it.name.startsWith("objects/") })
            }
        }
    }

    @Test fun preferencesAndCustomization() {
        ZipFile(export(categories = Category.readingOnly - setOf(Category.PROGRESS, Category.HISTORY,
            Category.HIGHLIGHTS, Category.BOOKMARKS))).use { zip ->
            assertEquals(4, zip.size())
            assertEquals(0, zip.manifest()["books"]!!.jsonArray.size)
            assertEquals("""{"reader":{"reader_scroll":true},"pdf":{"paginated":true}}""", zip.rows("reader").single().toString())
            assertEquals("""{"library_file_types":["fb2","pdf"]}""", zip.rows("settings").single().toString())
        }
    }

    @Test fun missingRolesAreIndependent() {
        val data = fixture()
        val pins = data.pins - (data.rows.assets[2].sourceSha256 + ".fb2") - (data.rows.assets[3].sha256 + ".epub")
        ZipFile(export(data.copy(pins = pins), setOf(Category.FILES))).use { zip ->
            val books = zip.manifest()["books"]!!.jsonArray
            for ((index, role) in listOf(2 to "original", 3 to "normalized")) {
                val book = books[index].jsonObject
                assertEquals("missing", book[role]!!.jsonObject["status"]!!.jsonPrimitive.content)
                assertEquals(JsonNull, book[role]!!.jsonObject["path"])
                assertEquals(1, listOf("original", "normalized").count { book[it].toString().contains("included") })
            }
        }
    }

    @Test fun compressionModesAndPdfSampling() {
        val data = fixture()
        for (mode in Compression.entries) ZipFile(export(data, compression = mode)).use { zip ->
            for (asset in data.rows.assets) {
                val entry = zip.getEntry("objects/" + (asset.sourceSha256 ?: asset.sha256))
                if (asset.format in setOf("epub", "fb2.zip")) assertEquals(ZipEntry.STORED, entry.method)
                else assertTrue(entry.compressedSize * 10 < entry.size)
                if (asset.format == "pdf") println("$mode PDF fixture: ${entry.size} -> ${entry.compressedSize}")
            }
        }
        val bytes = Random(7).nextBytes(131072)
        val hash = bytes.hash()
        val asset = ImportedFile(hash, "pdf", bytes.size.toLong(), "present")
        val rows = BackupRows(listOf(data.rows.books[1].copy(assetSha256 = hash)), listOf(asset))
        ZipFile(export(Snapshot(rows, mapOf("$hash.pdf" to temp.newFile().apply { writeBytes(bytes) })))).use {
            assertEquals(ZipEntry.STORED, it.getEntry("objects/$hash").method)
        }
    }

    @Test fun snapshotSurvivesReplacementAndDeletion() {
        val data = fixture()
        val source = data.pins.values.last()
        val original = source.readBytes()
        val leases = PublicationLeases(temp.newFolder()) { a, b -> Files.move(a.toPath(), b.toPath()) }
        val live = data.rows.states.toMutableList()
        val sizes = data.pins.values.associateWith(File::length)
        val captured = data.copy(rows = data.rows.copy(states = live.toList()),
            sizeOf = sizes::getValue, openPublication = leases::open)
        try {
            data.pins.values.forEach(leases::capture)
            ZipFile(export(captured) {
                if (it.stage == Stage.FILES && live.isNotEmpty()) {
                    live.clear()
                    assertTrue(leases.delete(source))
                    assertFalse(source.exists())
                    source.writeText("new generation")
                }
            }).use { zip ->
                assertTrue(live.isEmpty())
                assertEquals("raw locator", zip.rows("progress").first()["locator"]!!.jsonPrimitive.content)
                assertTrue(zip.entries().asSequence().any { entry ->
                    entry.name.startsWith("objects/") && zip.getInputStream(entry).use { it.readBytes().contentEquals(original) }
                })
            }
        } finally { leases.release() }
    }

    @Test fun corruptSourceFailsClosed() {
        val data = fixture()
        val pin = data.pins.values.first()
        pin.writeBytes(ByteArray(pin.length().toInt()))
        val target = Target(temp.newFile())
        assertTrue(runBlocking { operation(data).run(target) } is BackupResult.Failure)
        assertFalse(target.file.exists())
    }

    @Test fun cancellationCleansUp() {
        val op = operation(fixture())
        val target = Target(temp.newFile())
        assertEquals(BackupResult.Cancelled(true), runBlocking {
            op.run(target) { if (it.bytes > 0) op.cancel() }
        })
        assertFalse(target.file.exists())
    }

    @Test fun interruptedNonSeekableOutputCannotComplete() {
        val target = object : Target(temp.newFile()) {
            override fun remove() = false
            override fun open() = object : OutputStream() {
                val sink = file.outputStream()
                override fun write(b: Int) {
                    if (file.length() >= 300) throw IOException("ENOSPC")
                    sink.write(b)
                }
                override fun close() = sink.close()
            }
        }
        val result = runBlocking { operation(fixture()).run(target) } as BackupResult.Failure
        assertFalse(result.destinationRemoved)
        assertTrue(runCatching { ZipFile(target.file).close() }.isFailure)
    }

    @Test fun inaccessibleProviderReportsUnconfirmedCleanup() {
        val target = object : Target(temp.newFile()) {
            override fun open(): OutputStream = throw SecurityException()
            override fun remove(): Boolean = throw SecurityException()
        }
        val result = runBlocking { operation(fixture()).run(target) } as BackupResult.Failure
        assertFalse(result.destinationRemoved)
        assertTrue(result.cause is SecurityException)
    }

    @Test fun successfulForwardOnlySinkAndLateCloseFailure() {
        val data = fixture()
        for (fail in listOf(false, true)) {
            val target = object : Target(temp.newFile()) {
                override fun open() = object : OutputStream() {
                    private val sink = file.outputStream()
                    override fun write(b: Int) = sink.write(b)
                    override fun write(b: ByteArray, off: Int, len: Int) = sink.write(b, off, len)
                    override fun close() {
                        sink.close()
                        if (fail) throw IOException("provider commit failed")
                    }
                }
            }
            val result = runBlocking { operation(data).run(target) }
            if (fail) {
                assertTrue(result is BackupResult.Failure)
                assertFalse(target.file.exists())
            } else {
                assertEquals(BackupResult.Success(0, 1, unavailableExternal = 1), result)
                ZipFile(target.file).use { assertEquals(7, it.rows("catalog").size) }
            }
        }
    }

    @Test fun independentSelectionsNeverLeakOtherRows() {
        for (category in Category.entries - Category.FILES) {
            ZipFile(export(categories = setOf(category))).use { zip ->
                val names = zip.entries().asSequence().map { it.name }.toSet()
                val expected = mutableSetOf("manifest.json", "complete.sha256", "data/" + category.name.lowercase() + ".ndjson")
                if (category != Category.READER && category != Category.SETTINGS) expected += "data/catalog.ndjson"
                assertEquals(expected, names)
                if (category == Category.HISTORY) assertFalse(zip.rows("history").first().containsKey("locator"))
            }
        }
    }

    @Test fun cancellationDuringFinalizationLeavesNoDirectory() {
        val op = operation(fixture())
        val target = object : Target(temp.newFile()) { override fun remove() = false }
        assertEquals(BackupResult.Cancelled(false), runBlocking {
            op.run(target) { if (it.stage == Stage.FINALIZING) op.cancel() }
        })
        assertTrue(runCatching { ZipFile(target.file).close() }.isFailure)
    }

    @Test fun zip64OffsetsBeyondFourGiBWithoutDiskAllocation() {
        val block = ByteArray(65536)
        val length = 4295032832L
        val crc = java.util.zip.CRC32()
        repeat(65537) { crc.update(block) }
        val tail = java.io.ByteArrayOutputStream()
        val sink = object : OutputStream() {
            var position = 0L
            override fun write(b: Int) {
                if (position >= length) tail.write(b)
                position++
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (position >= length) tail.write(b, off, len)
                position += len
            }
        }
        val zip = StreamingZip(sink) {}
        zip.entry("large", 1, length, crc.value) { out -> repeat(65537) { out.write(block) } }
        val second = sink.position
        zip.entry("next", 1, 0, 0) {}
        val directory = sink.position
        zip.finish()
        val bytes = tail.toByteArray()
        val view = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        // ZIP64 EOCD immediately before the 20-byte locator and 22-byte classic footer.
        val end = bytes.size - 98
        assertEquals(0x06064b50, view.getInt(end))
        assertEquals(directory, view.getLong(end + 48))
        assertEquals(second, view.getLong(end - 8))
    }

    @Test fun zip64LargeEntryUsesBoundedChunks() {
        val file = temp.newFile()
        val block = ByteArray(65536)
        file.outputStream().buffered().use { out ->
            val zip = StreamingZip(out) {}
            zip.entry("large", 1) { stream -> repeat(65537) { stream.write(block) } }
            zip.finish()
        }
        ZipFile(file).use { zip ->
            assertEquals(4295032832L, zip.getEntry("large").size)
            assertTrue(file.length() < 32L * 1024 * 1024)
        }
    }
}
