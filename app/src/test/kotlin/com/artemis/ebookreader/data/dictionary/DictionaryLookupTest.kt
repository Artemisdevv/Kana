package com.artemis.ebookreader.data.dictionary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DictionaryLookupTest {
    @Test
    fun removesOnlyExactOnlineDuplicatesForTheSameWordAndPart() {
        val offline = DictionaryResult.Found(listOf(DictionaryEntry("bank", listOf(DictionaryMeaning("Noun", listOf(DictionarySense("a financial institution", emptyList())))))))
        val online = DictionaryResult.Found(listOf(DictionaryEntry("bank", listOf(DictionaryMeaning("noun", listOf(
            DictionarySense("A financial institution", emptyList()), DictionarySense("sloping land beside a river", emptyList()),
        ))))))
        val result = suppressDuplicateOnlineSenses(offline, online) as DictionaryResult.Found
        assertEquals(listOf("sloping land beside a river"), result.entries.single().meanings.single().senses.map { it.definition })
    }
    @Test
    fun normalizesStraightAndCurlyContractionsAndPreservesAmbiguity() {
        assertEquals("you're", dictionaryQuery("you’re")?.key)
        assertEquals(listOf("you are"), contractionExpansions(checkNotNull(dictionaryQuery("you're")).key))
        assertEquals(listOf("he is", "he has"), contractionExpansions("he's"))
        assertEquals(listOf("they had", "they would"), contractionExpansions("they'd"))
        assertTrue(contractionExpansions("mary's").isEmpty())
        val helium = entry("he", WordNetPart.Noun)
        assertEquals(DictionaryResult.Contraction(listOf("he is", "he has")), lookupOfflineWord("he's", { emptyList() }) { word, _ ->
            helium.takeIf { word == "he" }
        })
    }

    @Test
    fun completeWordsAndSeparatorVariantsPrecedeComponents() {
        val complete = entry("ice cream", WordNetPart.Noun)
        val ice = entry("ice", WordNetPart.Noun)
        val cream = entry("cream", WordNetPart.Noun)
        val entries = listOf(complete, ice, cream).associateBy { it.word }
        val result = lookupOfflineWord("ice-cream", { emptyList() }) { word, _ -> entries[word] }
        assertEquals(DictionaryResult.Found(listOf(complete)), result)
        val hyphenated = entry("mother-in-law", WordNetPart.Noun)
        assertEquals(DictionaryResult.Found(listOf(hyphenated)), lookupOfflineWord("mother in law", { emptyList() }) { word, _ ->
            hyphenated.takeIf { word == hyphenated.word }
        })
        val exact = entry("ice-cream", WordNetPart.Noun)
        val direct = lookupOfflineWord("ice-cream", { emptyList() }) { word, _ ->
            if (word == exact.word) exact else entries[word]
        }
        assertEquals(DictionaryResult.Found(listOf(exact)), direct)
    }

    @Test
    fun onlyDecomposesCompoundsWhosePartsResolve() {
        val gold = entry("gold", WordNetPart.Noun)
        val painted = entry("painted", WordNetPart.Adjective)
        val words = listOf(gold, painted).associateBy { it.word }
        val lookup: (String, Set<WordNetPart>?) -> DictionaryEntry? = { word, parts ->
            words[word]?.takeIf { parts == null || it.meanings.any { meaning -> parts.any { part -> part.label == meaning.partOfSpeech } } }
        }
        assertEquals(DictionaryResult.Components(listOf(gold, painted)), lookupOfflineWord("gold-painted", { emptyList() }, lookup))
        assertEquals(DictionaryResult.Missing, lookupOfflineWord("gold-blarged", { emptyList() }, lookup))
    }

    @Test
    fun likeSuffixRequiresARealNounBase() {
        val loft = entry("loft", WordNetPart.Noun)
        val lookup: (String, Set<WordNetPart>?) -> DictionaryEntry? = { word, parts ->
            loft.takeIf { word == "loft" && (parts == null || WordNetPart.Noun in parts) }
        }
        assertEquals(DictionaryResult.Components(listOf(loft), likeSuffix = true), lookupOfflineWord("loftlike", { emptyList() }, lookup))
        assertEquals(DictionaryResult.Missing, lookupOfflineWord("blarglike", { emptyList() }, lookup))
    }

    @Test
    fun combinesExamplesForIdenticalDefinitionsWithoutMergingDifferentSenses() {
        val result = deduplicateDictionarySenses(listOf(
            DictionarySense("a bird", listOf("first")),
            DictionarySense("a bird", listOf("second", "first")),
            DictionarySense("a country", emptyList()),
        ))
        assertEquals(listOf(DictionarySense("a bird", listOf("first", "second")), DictionarySense("a country", emptyList())), result)
    }
    @Test
    fun normalizesCaseUnicodeWhitespaceAndQuotes() {
        assertEquals("credit card", dictionaryQuery("  “ＣＲＥＤＩＴ\u00a0CARD!”  ")?.key)
        assertEquals("o'clock", dictionaryQuery("“O’CLOCK”")?.key)
        assertEquals("mother-in-law", dictionaryQuery("(Mother‑in‑Law).")?.key)
        assertEquals("café", dictionaryQuery("Cafe\u0301.")?.key)
        assertEquals("a.m.", dictionaryQuery("(A.M.)")?.key)
    }

    @Test
    fun rejectsBlankLongAndNonLexicalSelections() {
        assertNull(dictionaryQuery("…!?"))
        assertNull(dictionaryQuery("a".repeat(81)))
        assertNull(dictionaryQuery("This is a selection of more than eight words"))
        assertNull(dictionaryQuery("one/two"))
    }

    @Test
    fun prioritizesExactPhrasesAndConservativelyInflectsFinalNouns() {
        val phrase = entry("credit card", WordNetPart.Noun)
        assertEquals(listOf(phrase), lookupWordNet(phrase.word, ::emptyList) { word, _ ->
            phrase.takeIf { it.word == word }
        })
        assertTrue(wordNetInflections("credit cards").contains(WordNetForm("credit card", WordNetPart.Noun)))
        assertTrue(wordNetInflections("credit cards").all { it.part == WordNetPart.Noun })
    }

    @Test
    fun recordedInflectionsCanSupplementExactSensesInAnotherPartOfSpeech() {
        val noun = entry("running", WordNetPart.Noun)
        val verb = entry("run", WordNetPart.Verb)
        val forms = listOf(WordNetForm("run", WordNetPart.Verb))
        val result = lookupWordNet(noun.word, { forms }) { word, parts ->
            when {
                word == noun.word && parts == null -> noun
                word == verb.word && parts == setOf(WordNetPart.Verb) -> verb
                else -> null
            }
        }
        assertEquals(listOf(noun, verb), result)
    }

    @Test
    fun recordedInflectionsAlsoSupplementExactSensesInTheSamePartOfSpeech() {
        val exact = entry("lay", WordNetPart.Verb)
        val base = entry("lie", WordNetPart.Verb)
        val result = lookupWordNet("lay", { listOf(WordNetForm("lie", WordNetPart.Verb)) }) { word, parts ->
            when {
                word == "lay" && parts == null -> exact
                word == "lie" && parts == setOf(WordNetPart.Verb) -> base
                else -> null
            }
        }
        assertEquals(listOf(exact, base), result)
    }

    @Test
    fun regularInflectionsCanAddAMissingPartOfSpeechToAnExactEntry() {
        val exact = entry("works", WordNetPart.Noun)
        val base = entry("work", WordNetPart.Verb)
        val result = lookupWordNet("works", ::emptyList) { word, parts ->
            when {
                word == "works" && parts == null -> exact
                word == "work" && parts == setOf(WordNetPart.Verb) -> base
                else -> null
            }
        }
        assertEquals(listOf(exact, base), result)
    }

    @Test
    fun limitsDetachmentToDocumentedPartsOfSpeechAndDoesNotReturnUnknownLemmas() {
        assertTrue(wordNetInflections("quasars").contains(WordNetForm("quasar", WordNetPart.Noun)))
        assertTrue(wordNetInflections("quasars").none { it.part == WordNetPart.Adverb })
        val searched = mutableListOf<Set<WordNetPart>?>()
        val result = lookupWordNet("blarged", ::emptyList) { _, parts ->
            searched.add(parts)
            null
        }
        assertTrue(result.isEmpty())
        assertFalse(searched.isEmpty())
        assertEquals(listOf(null, setOf(WordNetPart.Verb), setOf(WordNetPart.Verb)), searched)
    }

    @Test
    fun separatesMultipleInlineExamplesBeforeTheTrailingSemicolon() {
        val sense = parseWordNetGloss(
            """the work of applying something; "the doctor prescribed a topical application of iodine"; """ +
                """"a complete bleach requires several applications"; "the surface was ready for a coating of paint";""",
        )
        assertEquals("the work of applying something", sense.definition)
        assertEquals(
            listOf(
                "the doctor prescribed a topical application of iodine",
                "a complete bleach requires several applications",
                "the surface was ready for a coating of paint",
            ),
            sense.examples,
        )
    }

    @Test
    fun keepsAttributedAndNewlineExamplesInOrder() {
        val sense = parseWordNetGloss(
            """
            an open clash between two opposing groups (or individuals); "the harder the conflict the more glorious the triumph"--Thomas Paine
            police tried to control the battle between the pro- and anti-abortion mobs
            """.trimIndent(),
        )
        assertEquals("an open clash between two opposing groups (or individuals)", sense.definition)
        assertEquals(
            listOf(
                "\"the harder the conflict the more glorious the triumph\"--Thomas Paine",
                "police tried to control the battle between the pro- and anti-abortion mobs",
            ),
            sense.examples,
        )
    }

    @Test
    fun preservesSemicolonsAndQuotedUsageProse() {
        val definition = """of the distant or comparatively distant past; "lang syne" is Scottish"""
        val sense = parseWordNetGloss(
            """of the distant or comparatively distant past; "We met once long ago"; "lang syne" is Scottish""",
        )
        assertEquals(definition, sense.definition)
        assertEquals(listOf("We met once long ago"), sense.examples)
        assertEquals(DictionarySense(definition, emptyList()), parseWordNetGloss(definition))
    }

    @Test
    fun readsNewlineExamplesWithoutChangingQuotedDefinitionText() {
        val definition = """significant progress (especially in the phrase "make strides")"""
        val example = "they made big strides in productivity"
        assertEquals(DictionarySense(definition, listOf(example)), parseWordNetGloss("$definition\n$example"))
    }

    @Test
    fun mapsOnlineStatusFailures() {
        assertEquals(DictionaryResult.Missing, onlineDictionaryFailure(404))
        assertEquals(DictionaryResult.RateLimited, onlineDictionaryFailure(429))
        for (status in listOf(301, 403, 500, 503)) {
            assertEquals(DictionaryResult.Unavailable, onlineDictionaryFailure(status))
        }
    }

    private fun entry(word: String, part: WordNetPart) =
        DictionaryEntry(word, listOf(DictionaryMeaning(part.label, listOf(DictionarySense("Test", emptyList())))))
}
