package com.assistant.voiceinteraction.speech

import java.text.Normalizer
import java.util.Locale

/**
 * Chooses the contact a spoken utterance most likely means.
 *
 * WHY THIS EXISTS
 * ---------------
 * The recogniser is told to return [SpeechInput.MAX_HYPOTHESES] alternatives, because
 * a rare proper noun is exactly where a recogniser's confusion lives: "Ahmed", "Ahmad"
 * and "Ahmid" are all plausible for the same audio. The recogniser ranks them by
 * acoustic likelihood, which is not the same question as "which of these is someone in
 * this phone's address book". This class answers the second question using only the
 * address book and the text, so it works with no network and no model.
 *
 * It is deliberately Android-free and pure: contacts are handed in as a plain list.
 * That keeps it testable on the JVM and keeps the permission problem (and the Contacts
 * provider query) on the far side of a single seam in the caller.
 *
 * HOW IT SCORES
 * -------------
 * For every hypothesis the matcher looks for a candidate name *inside* the utterance,
 * because the utterance is a whole sentence — "text mum I am on my way" — not a bare
 * name. There are only two ways to score, and both require the candidate to appear
 * **verbatim**:
 *
 *  1. the candidate matches the entire hypothesis → [SCORE_WHOLE_UTTERANCE]
 *  2. the candidate matches a contiguous run of whole words → [SCORE_WORD_RUN]
 *
 * A third, fuzzy tier used to sit below these. It is **deleted**, and the reason is
 * recorded in [score] rather than here, because it is the most instructive failure in
 * this file.
 *
 * A hypothesis is only corrected when a candidate actually scores — i.e. appears
 * verbatim. That is the important safety property: **silence is better than a wrong
 * name.** Rewriting "call Ahmed" to "call Ahmad" when both are in contacts is helpful;
 * rewriting "remind me to buy milk" to a contact because it merely resembles one would
 * not be. Spelling that the recogniser got wrong is fixed **before** it reaches this
 * class, via `RecognizerIntent.EXTRA_BIASING_STRINGS` — not by guessing after the fact.
 */
internal class NameMatcher(
    private val candidates: List<String>,
) {

    /**
     * The best-scoring candidate for any of [hypotheses], or `null` when nothing
     * scores above the floor — in which case the caller must keep the recogniser's
     * own best hypothesis rather than substitute a guess.
     */
    /**
     * The utterance the pipeline should actually see, or `null` to keep the
     * recogniser's own best hypothesis.
     *
     * Scans [hypotheses] best-first and returns the first one that mentions a
     * known contact verbatim, with the contact's canonical spelling substituted
     * for the spoken words. A lower-ranked hypothesis that names someone in the
     * address book beats a top hypothesis that names nobody: the recogniser
     * ranks by acoustic likelihood, which is not the question "who is in this
     * phone". Returns `null` when no hypothesis names a contact, so the caller
     * keeps what the recogniser said rather than a guess.
     */
    fun correct(hypotheses: List<String>): String? {
        // Candidate words are split ONCE, not per hypothesis: with hundreds of
        // contacts and five hypotheses the inner split dominated this function.
        val indexed = indexedCandidates()
            .map { (candidate, normalised) ->
                candidate to normalised.split(' ').filter { it.isNotEmpty() }
            }
            .filter { (_, words) -> words.isNotEmpty() }
        if (indexed.isEmpty()) return null
        for (hypothesis in hypotheses) {
            val words = normalise(hypothesis).split(' ').filter { it.isNotEmpty() }
            if (words.isEmpty()) continue
            for ((candidate, candidateWords) in indexed) {
                for (start in 0..(words.size - candidateWords.size)) {
                    if (words.subList(start, start + candidateWords.size) == candidateWords) {
                        val fixed = words.toMutableList()
                        // Canonical spelling, word for word, so "ali raza" said
                        // flat becomes "Ali Raza" rather than staying lowercase.
                        candidate.split(' ').filter { it.isNotEmpty() }.forEachIndexed { i, word ->
                            fixed[start + i] = word
                        }
                        return fixed.joinToString(" ")
                    }
                }
            }
        }
        return null
    }

    private fun indexedCandidates(): List<Pair<String, String>> {
        val indexed = candidates
            .mapNotNull { candidate -> candidate.takeIf { it.isNotBlank() }?.let { it to normalise(it) } }
            .filter { (_, normalised) -> normalised.isNotEmpty() }
        return indexed
    }

    fun bestMatch(hypotheses: List<String>): String? {
        if (candidates.isEmpty() || hypotheses.isEmpty()) return null
        val indexed = indexedCandidates()
        if (indexed.isEmpty()) return null

        var best: String? = null
        var bestScore = 0
        for (hypothesis in hypotheses) {
            val words = normalise(hypothesis).split(' ').filter { it.isNotEmpty() }
            if (words.isEmpty()) continue
            val whole = words.joinToString(" ")
            for ((candidate, normalised) in indexed) {
                val score = score(words, whole, normalised)
                // Ties break on the shorter candidate: "Ann" over "Anna Baptiste" when
                // both fit, because the shorter name is the one actually said.
                if (score > bestScore || (score == bestScore && score > 0 && best != null && candidate.length < best.length)) {
                    bestScore = score
                    best = candidate
                }
            }
        }
        // ⛔ Never hand back a candidate that did not score.
        //
        // This used to be `if (bestScore >= minimumScore) best else null` against a
        // magic 60. That gate was DEAD CODE: with the fuzzy scoring tier deleted (see
        // [score]) the only scores this function can produce are 100 and 80 for a real
        // hit and 0 for everything else, so `best` is non-null only when `bestScore`
        // is 100 or 80, and `>= 60` is therefore always true whenever `best` exists.
        // Mutation M1 (replacing the whole gate with `return best`) passed for exactly
        // that reason.
        //
        // Stating the invariant directly is live, has no magic number, and cannot be
        // quietly bypassed when a new scoring tier is added later — a new tier that
        // can score 0 still cannot produce a contact name.
        return best?.takeIf { bestScore > 0 }
    }

    /** The highest score any candidate achieves for [hypothesis], for tests and tuning. */
    fun scoreOf(hypothesis: String): Int {
        val words = normalise(hypothesis).split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return 0
        val whole = words.joinToString(" ")
        return candidates.maxOf { score(words, whole, normalise(it)) }
    }

    private fun score(words: List<String>, whole: String, candidate: String): Int {
        if (candidate == whole) return SCORE_WHOLE_UTTERANCE

        val candidateWords = candidate.split(' ').filter { it.isNotEmpty() }
        if (candidateWords.isEmpty()) return 0

        // A contiguous run of the same number of words, sliding over the utterance.
        //
        // ⛔ This used to fall through to a one-edit fuzzy tier, and that tier was
        // DEAD CODE — removed on 2026-10-15 by the user's decision ("delete for now if
        // we need to we will replace"). It could never fire. Its score was
        // `SCORE_WORD_RUN - 10 - (24 - lengthFactor)` = 46 + lengthFactor, so a
        // one-edit match scored 47 at four characters, 48 at five, 50 at eleven and
        // reached the floor of 60 only at about 34 characters. No real name is 34
        // characters, so every fuzzy match was rejected by the old 60-point floor and
        // `MAX_EDIT_DISTANCE` was inert. Mutation M2 (`MAX_EDIT_DISTANCE = 0`) passed
        // straight through, which is how it was caught.
        //
        // Recognition is corrected at the source instead, by
        // `RecognizerIntent.EXTRA_BIASING_STRINGS`, which hands the contact names to
        // the recogniser so it prefers the right spelling before it emits any text.
        // If a post-hoc tier is ever reinstated, use Jaro-Winkler at 0.80-0.90, NOT
        // edit distance: it weights the shared prefix that proper-noun variants depend
        // on, which is exactly the "Muhammad / Mohammad / Mohammed / Mohamed" case.
        // Edit distance handles typos and is poor on transpositions.
        for (start in 0..(words.size - candidateWords.size)) {
            val window = words.subList(start, start + candidateWords.size)
            if (window == candidateWords) return SCORE_WORD_RUN
        }
        return 0
    }

    companion object {
        /** Confidence bands. Only a verbatim hit scores at all. */
        const val SCORE_WHOLE_UTTERANCE = 100
        const val SCORE_WORD_RUN = 80

        /**
         * Lower-cases, strips diacritics and collapses whitespace, so "José  Aziz" and
         * "jose aziz" compare equal. Diacritics matter here: a contact saved with an
         * accent and a recogniser that omits it are the same name.
         */
        fun normalise(text: String): String =
            Normalizer.normalize(text, Normalizer.Form.NFD)
                .replace(DIACRITICS, "")
                .lowercase(Locale.ROOT)
                .replace(NON_LETTER, " ")
                .trim()
                .replace(WHITESPACE, " ")

        private val DIACRITICS = "\\p{Mn}".toRegex()
        private val NON_LETTER = "[^a-z0-9']".toRegex()
        private val WHITESPACE = "\\s+".toRegex()
    }
}