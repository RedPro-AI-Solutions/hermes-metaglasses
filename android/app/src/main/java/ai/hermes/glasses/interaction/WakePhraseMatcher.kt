package ai.hermes.glasses.interaction

import java.text.Normalizer

/** What a final transcript means with respect to the wake phrase. */
sealed class WakeMatch {
    object None : WakeMatch()

    /** The utterance was only the wake phrase; the question follows in a later utterance. */
    object WakeOnly : WakeMatch()

    /** "Hey Hermes, what time is it?" — [question] keeps the original wording after the phrase. */
    data class WakeWithQuestion(val question: String) : WakeMatch()
}

/** Spoken controls recognised only when they are the whole utterance, never inside a question. */
enum class VoiceCommand {
    /** Drop the question being captured; wake-up stays on. */
    CANCEL,

    /** Turn voice wake-up off until it is turned on again in the app. */
    STOP_LISTENING,
    ;

    companion object {
        private val PHRASES = mapOf(
            "cancel" to CANCEL,
            "stop" to CANCEL,
            "never mind" to CANCEL,
            "nevermind" to CANCEL,
            "forget it" to CANCEL,
            "stop listening" to STOP_LISTENING,
            "go to sleep" to STOP_LISTENING,
        )

        fun parse(text: String): VoiceCommand? = PHRASES[foldedWords(text).joinToString(" ")]
    }
}

/**
 * Transcript gate for the wake phrase. Works on final transcripts from any recognizer, so it does
 * not depend on whether wake standby ends up on DAT Speech or an offline Android engine.
 *
 * The phrase must open the utterance (after optional fillers such as "um"): a greeting followed by
 * one of [nameVariants]. Requiring the greeting keeps ordinary mentions of the name ("I bought it
 * at Hermes") from waking the assistant. Matching ignores case, punctuation and accents, so
 * "Hé, Hermès" matches too. The name variants cover common mis-hearings; tune them against real
 * glasses transcripts rather than guessing further.
 */
class WakePhraseMatcher(
    private val greetings: Set<String> = DEFAULT_GREETINGS,
    nameVariants: List<String> = DEFAULT_NAME_VARIANTS,
) {
    private val names: List<List<String>> = nameVariants.map(::foldedWords)
    private val fuzzyName: Regex? = if (nameVariants == DEFAULT_NAME_VARIANTS) FUZZY_NAME else null

    fun match(transcript: String): WakeMatch {
        val tokens = words(transcript)
        var index = 0
        while (index < tokens.size && tokens[index].key in FILLERS) index++
        if (index >= tokens.size) return WakeMatch.None
        if (tokens[index].key in greetings) {
            index++
        } else if (fuzzyName == null || tokens[index].key !in MERGED_GREETING && !nameLike(tokens[index].key)) {
            return WakeMatch.None
        } else if (tokens[index].key in MERGED_GREETING) {
            // "Hey Hermes" heard as one word ("Heys"): the whole phrase was said.
            val end = tokens[index].end
            val question = transcript.substring(end).trimStart { !it.isLetterOrDigit() }.trimEnd()
            return if (question.isEmpty()) WakeMatch.WakeOnly else WakeMatch.WakeWithQuestion(question)
        }
        // The pt-BR recognizer often drops the greeting ("Wermes."), so a name-like first word
        // wakes too, but only for the default Hermes names.
        val name = names.firstOrNull { variant -> startsWith(tokens, index, variant) }
            ?: tokens.getOrNull(index)?.key?.takeIf { fuzzyName != null && (fuzzyName.matches(it) || nameLike(it)) }?.let { listOf(it) }
            ?: return WakeMatch.None
        val phraseEnd = tokens[index + name.size - 1].end
        val question = transcript.substring(phraseEnd).trimStart { !it.isLetterOrDigit() }.trimEnd()
        return if (question.isEmpty()) WakeMatch.WakeOnly else WakeMatch.WakeWithQuestion(question)
    }

    private fun nameLike(word: String): Boolean =
        word.length in 4..7 && NAME_ANCHORS.any { editDistance(word, it) <= 2 }

    private fun startsWith(tokens: List<Word>, from: Int, variant: List<String>): Boolean =
        variant.isNotEmpty() &&
            from + variant.size <= tokens.size &&
            variant.indices.all { tokens[from + it].key == variant[it] }

    private class Word(val key: String, val end: Int)

    companion object {
        val DEFAULT_GREETINGS = setOf("hey", "hi", "hay", "he", "ok", "okay", "ei", "oi", "ola", "e ai")
        val DEFAULT_NAME_VARIANTS = listOf(
            "hermes", "herms", "hermis", "hermies", "hermez", "her mees", "her mes", "her maze", "ermes", "hermi", "ermis",
        )
        /** Glasses transcripts mangle the first consonant: "lermes", "germes", "mermes", "érmis". */
        private val FUZZY_NAME = Regex("[a-z]?h?erm[eiy]?[sz]")
        private val NAME_ANCHORS = listOf("hermes", "ermes")
        private val MERGED_GREETING = setOf("heys", "heis", "eis", "oiermes")

        private fun editDistance(a: String, b: String): Int {
            var prev = IntArray(b.length + 1) { it }
            for (i in 1..a.length) {
                val cur = IntArray(b.length + 1)
                cur[0] = i
                for (j in 1..b.length) {
                    cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
                }
                prev = cur
            }
            return prev[b.length]
        }

        private val FILLERS = setOf("um", "uh", "erm", "oh", "so", "e", "ah", "tipo")

        private fun words(text: String): List<Word> =
            WORD.findAll(text).map { Word(fold(it.value), it.range.last + 1) }.toList()
    }
}

private val WORD = Regex("[\\p{L}\\p{N}']+")
private val MARKS = Regex("\\p{Mn}+")

/** Lowercase, accent-free word keys with punctuation dropped, so "Hé, Hermès!" reads as "he hermes". */
private fun fold(word: String): String =
    Normalizer.normalize(word.lowercase(), Normalizer.Form.NFD).replace(MARKS, "").replace("'", "")

internal fun foldedWords(text: String): List<String> = WORD.findAll(text).map { fold(it.value) }.toList()
