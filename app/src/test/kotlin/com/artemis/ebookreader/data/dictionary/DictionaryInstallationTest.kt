package com.artemis.ebookreader.data.dictionary

import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DictionaryInstallationTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun installsNewVersionWithoutReusingOrRemovingOldDatabase() {
        val dir = temp.newFolder()
        val old = File(dir, "wordnet-3.0-v1.sqlite").apply { writeText("old") }
        val installed = installDictionary(dir) { it.writeText("new") }
        assertEquals(DICTIONARY_FILE, installed.name)
        assertEquals("new", installed.readText())
        assertTrue(old.exists())
        installDictionary(dir) { error("existing database should be reused") }
    }

    @Test fun failedCopyLeavesOldDatabaseAndNoPublishedPartialFile() {
        val dir = temp.newFolder()
        val old = File(dir, "wordnet-3.0-v1.sqlite").apply { writeText("old") }
        try {
            installDictionary(dir) { it.writeText("partial"); throw IOException("failed") }
        } catch (_: IOException) { }
        assertEquals("old", old.readText())
        assertFalse(File(dir, DICTIONARY_FILE).exists())
        assertTrue(dir.listFiles()!!.none { it.extension == "part" })
    }
}
