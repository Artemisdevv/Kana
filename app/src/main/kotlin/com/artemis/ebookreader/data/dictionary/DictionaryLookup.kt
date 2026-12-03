package com.artemis.ebookreader.data.dictionary

import java.text.Normalizer
import java.util.Locale

internal data class DictionaryQuery(val selection: String, val key: String)

internal fun dictionaryQuery(selection: String): DictionaryQuery? {
    if (selection.length > 256) return null
    val normalized = Normalizer.normalize(selection, Normalizer.Form.NFKC)
        .replace(Regex("[\\s\\p{Z}]+"), " ")
        .trimStart { !it.isLetterOrDigit() }
    val display = normalized.trimEnd { character ->
        when (character.category) {
            CharCategory.NON_SPACING_MARK, CharCategory.COMBINING_SPACING_MARK, CharCategory.ENCLOSING_MARK -> false
            else -> !character.isLetterOrDigit()
        }
    }.let { word ->
        val trailing = normalized.substring(word.length)
        if (trailing.startsWith('.') && word.matches(Regex("(?:[A-Za-z]\\.)+[A-Za-z]"))) "$word." else word
    }
    if (display.length !in 1..80 || display.count { it == ' ' } > 7 || display.none { it.isLetter() }) {
        return null
    }
    val key = display.lowercase(Locale.ROOT)
        .replace(Regex("[‘’ʼ]"), "'")
        .replace(Regex("[‐‑‒–—−]"), "-")
    if (!key.matches(Regex("[\\p{L}\\p{M}\\p{N} .'\\-]+"))) return null
    return DictionaryQuery(display, key)
}

internal enum class WordNetPart(val label: String) {
    Noun("Noun"), Verb("Verb"), Adjective("Adjective"), Adverb("Adverb"),
}

internal data class DictionarySense(val definition: String, val examples: List<String>)

internal fun deduplicateDictionarySenses(senses: List<DictionarySense>): List<DictionarySense> {
    val merged = linkedMapOf<String, DictionarySense>()
    for (sense in senses) {
        val key = sense.definition.trim()
        val previous = merged[key]
        merged[key] = if (previous == null) sense else previous.copy(
            examples = (previous.examples + sense.examples).distinct(),
        )
    }
    return merged.values.toList()
}

// The bundled gloss stores examples after a newline, but some remain on the definition line.
// Match standalone quotations and quotations with a dash attribution. Leave usage prose intact.
private val inlineWordNetExample =
    Regex(""";[ \t]*("([^"]+)"(?:[ \t]*-{1,2}[ \t]*[^;"]+)?)[ \t]*(?:;[ \t]*$|(?=;|$))""")

internal fun parseWordNetGloss(gloss: String): DictionarySense {
    val lines = gloss.lines()
    val examples = mutableListOf<String>()
    val definition = inlineWordNetExample.replace(lines.first()) { match ->
        val quotation = match.groupValues[1].trimEnd()
        examples.add(if (quotation.endsWith('"')) match.groupValues[2] else quotation)
        ""
    }
    return DictionarySense(definition, examples + lines.drop(1))
}

internal data class DictionaryMeaning(val partOfSpeech: String?, val senses: List<DictionarySense>)
internal data class DictionaryCredit(val name: String, val url: String)
internal data class DictionaryEntry(
    val word: String,
    val meanings: List<DictionaryMeaning>,
    val phonetics: List<String> = emptyList(),
    val credits: List<DictionaryCredit> = emptyList(),
)

internal fun suppressDuplicateOnlineSenses(offline: DictionaryResult?, online: DictionaryResult?): DictionaryResult? {
    val offlineEntries = (offline as? DictionaryResult.Found)?.entries ?: return online
    val found = online as? DictionaryResult.Found ?: return online
    fun key(text: String) = text.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)
    val seen = offlineEntries.flatMap { entry -> entry.meanings.flatMap { meaning ->
        meaning.senses.map { sense -> Triple(key(entry.word), key(meaning.partOfSpeech.orEmpty()), key(sense.definition)) }
    } }.toSet()
    val entries = found.entries.mapNotNull { entry ->
        val meanings = entry.meanings.mapNotNull { meaning ->
            val senses = meaning.senses.filterNot { Triple(key(entry.word), key(meaning.partOfSpeech.orEmpty()), key(it.definition)) in seen }
            meaning.copy(senses = senses).takeIf { senses.isNotEmpty() }
        }
        entry.copy(meanings = meanings).takeIf { meanings.isNotEmpty() }
    }
    return if (entries.isEmpty()) DictionaryResult.DuplicatesOnly else DictionaryResult.Found(entries)
}

internal sealed interface DictionaryResult {
    data class Found(val entries: List<DictionaryEntry>) : DictionaryResult
    data class Contraction(val expansions: List<String>) : DictionaryResult
    data class Components(val entries: List<DictionaryEntry>, val likeSuffix: Boolean = false) : DictionaryResult
    data object Missing : DictionaryResult
    data object Unavailable : DictionaryResult
    data object RateLimited : DictionaryResult
    data object DuplicatesOnly : DictionaryResult
}

// Explicit forms avoid guessing whether a possessive, name, or unrelated word is a contraction.
internal fun contractionExpansions(word: String): List<String> {
    val special = mapOf(
        "can't" to listOf("cannot"), "won't" to listOf("will not"),
        "shan't" to listOf("shall not"), "ain't" to listOf("am not", "is not", "are not", "has not", "have not"),
        "let's" to listOf("let us"), "i'm" to listOf("i am"),
    )
    special[word]?.let { return it }
    val subjects = setOf("i", "you", "he", "she", "it", "we", "they", "who", "what", "that", "there", "where", "how")
    val stem = word.substringBeforeLast("'", "")
    val suffix = word.substringAfterLast("'", "")
    if (stem in subjects) {
        return when (suffix) {
            "re" -> if (stem in setOf("you", "we", "they")) listOf("$stem are") else emptyList()
            "ve" -> if (stem in setOf("i", "you", "we", "they", "who")) listOf("$stem have") else emptyList()
            "ll" -> listOf("$stem will")
            "d" -> listOf("$stem had", "$stem would")
            "s" -> if (stem in setOf("he", "she", "it", "who", "what", "that", "there", "where", "how")) listOf("$stem is", "$stem has") else emptyList()
            else -> emptyList()
        }
    }
    val negatives = mapOf(
        "isn't" to "is not", "aren't" to "are not", "wasn't" to "was not", "weren't" to "were not",
        "don't" to "do not", "doesn't" to "does not", "didn't" to "did not",
        "haven't" to "have not", "hasn't" to "has not", "hadn't" to "had not",
        "couldn't" to "could not", "wouldn't" to "would not", "shouldn't" to "should not",
        "mustn't" to "must not", "needn't" to "need not", "mightn't" to "might not",
    )
    return listOfNotNull(negatives[word])
}

internal fun lookupOfflineWord(
    word: String,
    exceptions: (String) -> List<WordNetForm>,
    entry: (String, Set<WordNetPart>?) -> DictionaryEntry?,
): DictionaryResult {
    fun lookup(key: String) = lookupWordNet(key, { exceptions(key) }, entry)
    // An explicit entry wins, but a known contraction must precede possessive
    // stemming (for example, "he's" must not become the element "he").
    if (entry(word, null) != null) return DictionaryResult.Found(lookup(word))
    val expansions = contractionExpansions(word)
    if (expansions.isNotEmpty()) return DictionaryResult.Contraction(expansions)
    val direct = lookup(word)
    if (direct.isNotEmpty()) return DictionaryResult.Found(direct)

    // Try one separator conversion at a time, never a combinatorial set of spellings.
    val alternate = when {
        '-' in word && ' ' !in word -> word.replace('-', ' ')
        ' ' in word && '-' !in word && word.count { it == ' ' } <= 2 -> word.replace(' ', '-')
        else -> word
    }
    if (alternate != word) {
        val matches = lookup(alternate)
        if (matches.isNotEmpty()) return DictionaryResult.Found(matches)
    }

    // -like has a reliable meaning, but only use an indexed noun as its base.
    if (word.endsWith("like") && word.length > 6 && ' ' !in word) {
        val base = word.removeSuffix("like").removeSuffix("-")
        if ('-' !in base && base.length >= 3) {
            val noun = entry(base, setOf(WordNetPart.Noun))
            if (noun != null) return DictionaryResult.Components(listOf(noun), likeSuffix = true)
        }
    }

    // Only decompose short, explicitly hyphenated compounds if every part resolves.
    val parts = if (' ' !in word) word.split('-') else emptyList()
    if (parts.size in 2..3 && parts.all { part -> part.length >= 2 && part.all(Char::isLetter) }) {
        val components = parts.map { part -> lookup(part).firstOrNull() }
        if (components.all { it != null }) return DictionaryResult.Components(components.filterNotNull())
    }
    return DictionaryResult.Missing
}

internal data class WordNetForm(val word: String, val part: WordNetPart)

// WordNet's documented Morphy rules. Search the index for the specified part of speech.
private val nounEndings = listOf(
    "ses" to "s", "xes" to "x", "zes" to "z", "ches" to "ch", "shes" to "sh",
    "men" to "man", "ies" to "y", "s" to "",
)
private val verbEndings = listOf(
    "ies" to "y", "es" to "e", "es" to "", "s" to "",
    "ed" to "e", "ed" to "", "ing" to "e", "ing" to "",
)
private val adjectiveEndings = listOf("er" to "", "est" to "", "er" to "e", "est" to "e")

internal fun wordNetInflections(word: String): List<WordNetForm> {
    if ('.' in word) return emptyList()
    // Only inflect the final noun of a space-separated phrase; every candidate must
    // still exist as a noun in the dictionary. Recorded exceptions handle other forms.
    if (' ' in word) {
        val prefix = word.substringBeforeLast(' ') + " "
        val last = word.substringAfterLast(' ')
        return wordNetInflections(last).filter { it.part == WordNetPart.Noun }
            .map { it.copy(word = prefix + it.word) }
    }
    val possessiveBase = word.removeSuffix("'s")
    if (possessiveBase != word) return listOf(WordNetForm(possessiveBase, WordNetPart.Noun))
    return buildList {
        fun addForms(part: WordNetPart, endings: List<Pair<String, String>>) {
            for ((suffix, replacement) in endings) {
                if (!word.endsWith(suffix)) continue
                val stem = word.dropLast(suffix.length)
                if (stem.length < 2) continue
                add(WordNetForm(stem + replacement, part))
            }
        }
        addForms(WordNetPart.Noun, nounEndings)
        addForms(WordNetPart.Verb, verbEndings)
        addForms(WordNetPart.Adjective, adjectiveEndings)
    }.distinct()
}

internal fun lookupWordNet(
    word: String,
    exceptions: () -> List<WordNetForm>,
    entry: (String, Set<WordNetPart>?) -> DictionaryEntry?,
): List<DictionaryEntry> {
    val exact = entry(word, null)
    fun resolve(forms: List<WordNetForm>): List<DictionaryEntry> =
        forms.groupBy(WordNetForm::word, WordNetForm::part).mapNotNull { (base, parts) ->
            entry(base, parts.toSet())
        }
    val recorded = exceptions().filter { it.word != word }
    val baseForms = resolve(recorded)
    if (exact != null) {
        // Recorded forms may add even the same part of speech. Regular suffix
        // rules are less certain, so only use them for parts not already found.
        val knownParts = (exact.meanings + baseForms.flatMap { it.meanings }).mapNotNull { meaning ->
            WordNetPart.entries.find { it.label == meaning.partOfSpeech }
        }.toSet()
        val regular = wordNetInflections(word).filter { it.part !in knownParts }
        return listOf(exact) + baseForms + resolve(regular)
    }
    return baseForms.ifEmpty { resolve(wordNetInflections(word)) }
}
