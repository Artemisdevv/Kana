package com.artemis.ebookreader.data.dictionary

import androidx.test.platform.app.InstrumentationRegistry
import android.content.ContextWrapper
import android.os.SystemClock
import android.os.Bundle
import android.util.Log
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DictionaryIntegrationTest {
    @Test
    fun resolvesReportedSelectionsWithoutClaimingComponentsDefineTheCompound() = runBlocking {
        val dictionary = OfflineDictionary(InstrumentationRegistry.getInstrumentation().targetContext)
        suspend fun lookup(word: String) = dictionary.lookup(checkNotNull(dictionaryQuery(word)))
        val painted = lookup("gold-painted") as DictionaryResult.Components
        assertEquals(listOf("gold", "painted"), painted.entries.map { it.word })
        val loftlike = lookup("loftlike") as DictionaryResult.Components
        assertEquals(listOf("loft"), loftlike.entries.map { it.word })
        assertTrue(loftlike.likeSuffix)
        assertEquals(DictionaryResult.Contraction(listOf("you are")), lookup("you’re"))
        assertEquals(DictionaryResult.Contraction(listOf("he is", "he has")), lookup("he's"))
        val artist = lookup("escape-artist") as DictionaryResult.Components
        assertEquals(listOf("escape", "artist"), artist.entries.map { it.word })
        val variant = lookup("con-artist") as DictionaryResult.Found
        assertEquals("con artist", variant.entries.first().word)
    }

    @Test
    fun bundledDatabaseResolvesExactPhrasesInflectionsAndMissingWords() = runBlocking {
        val dictionary = OfflineDictionary(InstrumentationRegistry.getInstrumentation().targetContext)
        suspend fun lookup(word: String) = dictionary.lookup(checkNotNull(dictionaryQuery(word)))
        val phrase = lookup("“CREDIT CARD”") as DictionaryResult.Found
        assertEquals("credit card", phrase.entries.single().word)
        val inflected = lookup("children") as DictionaryResult.Found
        assertEquals("child", inflected.entries.single().word)
        val running = lookup("running") as DictionaryResult.Found
        assertTrue(running.entries.any { it.word == "run" && it.meanings.single().partOfSpeech == "Verb" })
        val cards = lookup("credit cards") as DictionaryResult.Found
        assertTrue(cards.entries.any { it.word == "credit card" })
        val lay = lookup("lay") as DictionaryResult.Found
        assertTrue(lay.entries.any { it.word == "lay" })
        assertTrue(lay.entries.any { it.word == "lie" && it.meanings.any { meaning -> meaning.partOfSpeech == "Verb" } })
        val works = lookup("works") as DictionaryResult.Found
        assertTrue(works.entries.any { it.word == "works" })
        assertTrue(works.entries.any { it.word == "work" && it.meanings.any { meaning -> meaning.partOfSpeech == "Verb" } })
        val turkey = lookup("turkey") as DictionaryResult.Found
        assertTrue(turkey.entries.first().meanings.first().senses.first().definition.contains("bird"))
        assertEquals(DictionaryResult.Missing, lookup("zzqxvv"))
    }

    @Test
    fun upgradesExtractedDatabaseWithoutReusingOldFile() = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(target.cacheDir, "dictionary-migration-test").apply { mkdirs() }
        try {
            val directory = File(root, "dictionary").apply { mkdirs() }
            val old = File(directory, "wordnet-3.0-v1.sqlite").apply { writeText("old database") }
            val context = object : ContextWrapper(target) {
                override fun getNoBackupFilesDir(): File = root
            }
            val result = OfflineDictionary(context).lookup(checkNotNull(dictionaryQuery("smartphone")))
            assertTrue(result is DictionaryResult.Found)
            assertTrue(File(directory, DICTIONARY_FILE).isFile)
            assertTrue(!old.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun measuresColdExtractionAndWarmLookup() = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(target.cacheDir, "dictionary-timing-test").apply { mkdirs() }
        try {
            val context = object : ContextWrapper(target) {
                override fun getNoBackupFilesDir(): File = root
            }
            val dictionary = OfflineDictionary(context)
            val query = checkNotNull(dictionaryQuery("children"))
            val start = SystemClock.elapsedRealtimeNanos()
            assertTrue(dictionary.lookup(query) is DictionaryResult.Found)
            val cold = SystemClock.elapsedRealtimeNanos() - start
            repeat(10) { dictionary.lookup(query) }
            val times = LongArray(100) {
                val before = SystemClock.elapsedRealtimeNanos()
                check(dictionary.lookup(query) is DictionaryResult.Found)
                SystemClock.elapsedRealtimeNanos() - before
            }.sorted()
            val timing = "cold_ms=${cold / 1_000_000.0} warm_median_ms=${times[50] / 1_000_000.0} warm_p95_ms=${times[95] / 1_000_000.0}"
            Log.i("KanaDictionaryTiming", timing)
            InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply { putString("kana_timing", timing) })
            Unit
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun parsesAttributedDefinitionsAndRejectsMisformedOrUnattributedResponses() {
        val response = """
            [{
              "word":"hello",
              "phonetics":[{"text":"/həˈləʊ/"}],
              "sourceUrls":["https://en.wiktionary.org/wiki/hello"],
              "license":{"name":"CC BY-SA 3.0","url":"https://creativecommons.org/licenses/by-sa/3.0"},
              "meanings":[{"partOfSpeech":"interjection","definitions":[{"definition":"A greeting.","example":"Hello!"}]}]
            }]
        """.trimIndent()
        val entry = (parseOnlineDictionary(response) as DictionaryResult.Found).entries.single()
        assertEquals(listOf("/həˈləʊ/"), entry.phonetics)
        assertEquals(listOf("Wiktionary", "CC BY-SA 3.0"), entry.credits.map { it.name })
        assertEquals(listOf("Hello!"), entry.meanings.single().senses.single().examples)
        assertEquals(DictionaryResult.Unavailable, parseOnlineDictionary("invalid JSON"))
        assertEquals(
            DictionaryResult.Unavailable,
            parseOnlineDictionary(response.replace("https://en.wiktionary.org", "https://example.test")),
        )
    }
}
