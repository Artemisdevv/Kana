package com.artemis.ebookreader.data.library

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PublicationLeasesTest {
    @get:Rule val root = TemporaryFolder()

    @Test fun deferredRemovalRollbackReimportAndRepairPreserveCapturedBytes() {
        val retired = root.newFolder("retired")
        val leases = PublicationLeases(retired) { a, b -> java.nio.file.Files.move(a.toPath(), b.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING) }
        val files = List(100) { i -> root.newFile("$i.epub").apply { writeText("original $i") } }
        try {
            // Windows denies rename of an open FileInputStream. Exercise all 100 queued
            // generations here and the two open descriptors in Android's unlink tests.
            val primed = List(2) { root.newFile().apply { writeText("primed") } }
            primed.forEach(leases::capture)
            files.forEach(leases::capture)
            primed.forEach { file ->
                leases.open(file).use { assertEquals("primed", it.readBytes().decodeToString()) }
            }
            assertTrue(retired.listFiles()!!.isEmpty())
            val trash = root.newFolder("trash")
            files.forEachIndexed { i, file ->
                val staged = File(trash, file.name)
                when (i % 4) {
                    0 -> {
                        leases.move(file, staged)
                        leases.move(staged, file)
                    }
                    1 -> {
                        leases.move(file, staged)
                        assertTrue(leases.delete(staged))
                        file.writeText("reimport")
                    }
                    2 -> {
                        val replacement = root.newFile().apply { writeText("repair") }
                        leases.move(replacement, file)
                    }
                    else -> assertTrue(leases.delete(file))
                }
            }
            assertEquals(75, retired.listFiles()!!.size)
            files.forEachIndexed { i, file ->
                leases.open(file).use { assertEquals("original $i", it.readBytes().decodeToString()) }
            }
        } finally { leases.release() }
    }
}
