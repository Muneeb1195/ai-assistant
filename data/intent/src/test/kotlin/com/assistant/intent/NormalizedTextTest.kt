package com.assistant.intent

import com.assistant.common.NormalizedText
import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * [NormalizedText] is the single most load-bearing class in Tier 0: every
 * slot value the router extracts is sliced back out of the *original* string
 * through its map. If the map drifts, every label and recipient silently
 * becomes garbage — so it gets its own suite.
 */
class NormalizedTextTest {

    @Test
    fun `folds case and collapses punctuation into single separators`() {
        assertThat(NormalizedText.of("Set an alarm for 7AM!!").text)
            .isEqualTo("set an alarm for 7am")
    }

    @Test
    fun `trims outer whitespace`() {
        assertThat(NormalizedText.of("   turn on the flashlight  ").text)
            .isEqualTo("turn on the flashlight")
    }

    @Test
    fun `apostrophes act as separators so speakable apostrophes do not break word boundaries`() {
        // Documented behaviour, not a bug: a spoken "I'm" arrives from ASR as
        // "I'm" and must match a rule written as two words.
        assertThat(NormalizedText.of("I'm on my way").text).isEqualTo("i m on my way")
    }

    @Test
    fun `punctuation is not counted as content`() {
        // A run of punctuation collapses to a single separator, so the
        // normalised text is shorter than the original rather than being a
        // 1:1 transliteration of it.
        val n = NormalizedText.of("Text...  John!!")
        assertThat(n.text).isEqualTo("text john")
        assertThat(n.length).isEqualTo(9)
        assertThat(n.length).isLessThan(n.original.length)
    }

    @Test
    fun `slices recover original casing and interior punctuation`() {
        val n = NormalizedText.of("Text John Smith that I'm on my way")
        val m = n.find(Regex("""text\s+john smith\s+that"""))!!

        // The whole matched span maps back to exactly the original text,
        // keeping the capitals and the spacing that the normaliser dropped.
        assertThat(n.original(m.range.first, m.range.last + 1)).isEqualTo("Text John Smith that")
    }

    @Test
    fun `slices inside a match recover source casing`() {
        val n = NormalizedText.of("Send a WhatsApp message to Mum Saying I'm Late")
        val m = n.find(Regex("""message to\s+(mum)\s+saying"""))!!
        val name = m.groups[1]!!

        assertThat(n.original(name.range.first, name.range.last + 1)).isEqualTo("Mum")
    }

    @Test
    fun `blank input is blank`() {
        assertThat(NormalizedText.of("   ").isBlank()).isTrue()
        assertThat(NormalizedText.of("7am").isBlank()).isFalse()
    }

    @Test
    fun `a run of separators is one separator`() {
        assertThat(NormalizedText.of("turn    on...   the torch").text)
            .isEqualTo("turn on the torch")
    }
}
