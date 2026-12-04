package com.assistant.voiceinteraction.speech

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Tests for [NameMatcher].
 *
 * The property that matters most is the **floor**: silence is better than a wrong name.
 * A matcher that always returns its closest candidate would "pass" every positive test
 * and still be a liability, because it would rewrite ordinary sentences into contact
 * names. So the negative tests here are as load-bearing as the positive ones, and the
 * mutations below were chosen to break each tier separately.
 */
class NameMatcherTest {

    private val matcher = NameMatcher(listOf("Ahmed", "Ahmad", "Bilal", "Sadia"))

    @Test
    fun `a bare name picks that contact`() {
        assertThat(matcher.bestMatch(listOf("ahmed"))).isEqualTo("Ahmed")
    }

    @Test
    fun `a name inside a sentence is found`() {
        assertThat(matcher.bestMatch(listOf("text bilal i am on my way")))
            .isEqualTo("Bilal")
    }

    @Test
    fun `an alternative hypothesis is used when the top one is wrong`() {
        // The recogniser ranked "ahmid" first; "ahmed" was second. Without alternatives
        // the wrong name wins, which is the fault this class exists to fix.
        assertThat(matcher.bestMatch(listOf("ahmid", "ahmed", "ah mad")))
            .isEqualTo("Ahmed")
    }

    // ⛔ There is deliberately NO "a one-edit difference is tolerated" test any more.
    //
    // There was one, and it was wrong twice over. Its body was
    // `bestMatch(listOf("call ahmad now"))` -> "Ahmad", which reads like one edit and
    // is actually ZERO, so it took the exact path and `MAX_EDIT_DISTANCE` could not
    // affect it. Rewritten to a genuine 1-edit pair it still failed, because the fuzzy
    // tier's own score arithmetic could never reach the floor: it scored
    // `46 + lengthFactor`, i.e. 47 at four characters and 50 at eleven, so no real name
    // ever passed and the tier was dead code. Mutation M2 (`MAX_EDIT_DISTANCE` 1 -> 0)
    // passed straight through, which is what finally exposed it.
    //
    // The tier was deleted. Spelling bias at the recogniser via
    // `RecognizerIntent.EXTRA_BIASING_STRINGS` is the mechanism for this, not a
    // post-hoc guess. If a fuzzy tier is ever reinstated it must be Jaro-Winkler at
    // 0.80-0.90, not edit distance, because proper-noun variants share a prefix.

    @Test
    fun `diacritics and case are ignored`() {
        val accented = NameMatcher(listOf("José Aziz"))
        assertThat(accented.bestMatch(listOf("text jose aziz"))).isEqualTo("José Aziz")
    }

    @Test
    fun `extra whitespace does not prevent a match`() {
        assertThat(matcher.bestMatch(listOf("text   bilal   please"))).isEqualTo("Bilal")
    }

    // ---- the gate: these are the tests that stop it from guessing ----
    //
    // `score` returns only three values — 100 for an exact whole-utterance match,
    // 80 for an exact contiguous word run, 0 for everything else. The
    // `bestScore > 0` gate is what turns a zero score into a null answer, and these
    // tests must exercise that rather than relying on some other rejection.

    @Test
    fun `an ordinary sentence is left alone`() {
        // Nothing here appears verbatim in any candidate, so every candidate scores 0.
        assertThat(matcher.bestMatch(listOf("what is the weather like today"))).isNull()
    }

    @Test
    fun `the gate is what rejects an unmatched sentence, not some other rule`() {
        // Direct evidence for the line above: nothing scores — no candidate appears
        // verbatim — so the score is 0 and the sentence is left alone. The
        // `bestScore > 0` gate states that invariant directly: a zero-scoring
        // candidate is never handed back, whatever scoring tiers exist later.
        val score = matcher.scoreOf("what is the weather like today")
        assertThat(score).isEqualTo(0)
        assertThat(matcher.bestMatch(listOf("what is the weather like today"))).isNull()
    }

    @Test
    fun `a word merely close to a contact is not substituted`() {
        // "milk" and "Mike" are TWO edits apart, not one as an earlier comment here
        // claimed. With the fuzzy tier deleted that comment was doubly misleading: the
        // rejection came from the missing word, not from similarity. The property that
        // actually matters is that an ordinary shopping sentence is never rewritten
        // into a person's name, which is what the assertion below pins.
        assertThat(NameMatcher(listOf("Mike")).bestMatch(listOf("remind me to buy milk")))
            .isNull()
    }

    @Test
    fun `no candidates means no match`() {
        assertThat(NameMatcher(emptyList()).bestMatch(listOf("ahmed"))).isNull()
    }

    @Test
    fun `no hypotheses means no match`() {
        assertThat(matcher.bestMatch(emptyList())).isNull()
    }

    @Test
    fun `blank candidates are ignored`() {
        assertThat(NameMatcher(listOf("", "   ")).bestMatch(listOf("ahmed"))).isNull()
    }

    @Test
    fun `a multi-word contact is matched as a whole run`() {
        val two = NameMatcher(listOf("Ali Raza"))
        assertThat(two.bestMatch(listOf("please text ali raza about the trip")))
            .isEqualTo("Ali Raza")
    }

    @Test
    fun `half of a multi-word contact is not a match`() {
        val two = NameMatcher(listOf("Ali Raza"))
        assertThat(two.bestMatch(listOf("please text ali about the trip"))).isNull()
    }

    // ---- the scoring helpers, pinned directly ----

    @Test
    fun `the whole utterance outscores a run inside one`() {
        assertThat(matcher.scoreOf("bilal")).isEqualTo(NameMatcher.SCORE_WHOLE_UTTERANCE)
        assertThat(matcher.scoreOf("text bilal now"))
            .isEqualTo(NameMatcher.SCORE_WORD_RUN)
    }

    @Test
    fun `a clean match scores and a near miss scores nothing`() {
        // Pins the only two outcomes the scorer has: a verbatim run scores
        // SCORE_WORD_RUN, anything else scores 0. There is no middle tier left
        // to regress — the fuzzy tier was deleted, not shrunk.
        assertThat(matcher.scoreOf("text bilal now"))
            .isEqualTo(NameMatcher.SCORE_WORD_RUN)
        assertThat(matcher.scoreOf("what is the weather like"))
            .isEqualTo(0)
    }

    // ⛔ `bounded edits stops counting past the tolerance` was DELETED with the helper.
    // `boundedEdits` and `MAX_EDIT_DISTANCE` no longer exist; keeping the test would
    // only keep the dead idea alive.

    @Test
    fun `normalising is idempotent`() {
        val once = NameMatcher.normalise("  José   AZIZ ")
        assertThat(NameMatcher.normalise(once)).isEqualTo(once)
    }

    // ---- correct(): the utterance the pipeline should see ----

    @Test
    fun `a lower-ranked hypothesis that names a contact wins`() {
        // The recogniser ranked "ahmid" first; "ahmed" was second. The pipeline
        // must see the one that names someone, with canonical spelling.
        assertThat(matcher.correct(listOf("call ahmid now", "call ahmed now")))
            .isEqualTo("call Ahmed now")
    }

    @Test
    fun `no contact mentioned means keep the recogniser text`() {
        assertThat(matcher.correct(listOf("what is the weather like today"))).isNull()
    }

    @Test
    fun `a multi-word contact is substituted with canonical spelling`() {
        val two = NameMatcher(listOf("Ali Raza"))
        assertThat(two.correct(listOf("please text ali raza about the trip")))
            .isEqualTo("please text Ali Raza about the trip")
    }

    @Test
    fun `correct needs hypotheses and candidates`() {
        assertThat(matcher.correct(emptyList())).isNull()
        assertThat(NameMatcher(emptyList()).correct(listOf("call ahmed now"))).isNull()
    }
}