package com.assistant.voiceinteraction.speech

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Tests for [SpeechFormatter].
 *
 * The load-bearing property: nothing reaching the speaker may contain a
 * symbol the engine reads aloud literally. Each rule below exists because a
 * real reply shape (mostly Gemma 3 chat output) contains it.
 */
class SpeechFormatterTest {

    @Test
    fun `bold and italic markers disappear but words stay`() {
        assertThat(SpeechFormatter.spoken("The **capital** of *France* is Paris."))
            .isEqualTo("The capital of France is Paris.")
    }

    @Test
    fun `underscores inside words survive`() {
        assertThat(SpeechFormatter.spoken("call snake_case now"))
            .isEqualTo("call snake_case now")
    }

    @Test
    fun `headings become sentences with a pause`() {
        assertThat(SpeechFormatter.spoken("## Weather today\nIt is 19 degrees."))
            .isEqualTo("Weather today. It is 19 degrees.")
    }

    @Test
    fun `bullets become separate sentences`() {
        assertThat(SpeechFormatter.spoken("- first item\n- second item"))
            .isEqualTo("first item. second item.")
    }

    @Test
    fun `code blocks go entirely, inline code keeps its words`() {
        assertThat(SpeechFormatter.spoken("Run ```rm -rf /``` now, or `ls`."))
            .isEqualTo("Run now, or ls.")
    }

    @Test
    fun `links keep visible text, bare urls go`() {
        // The trailing full stop goes with the URL; a dropped URL takes it.
        // Sentence punctuation after links survives via the visible text.
        assertThat(SpeechFormatter.spoken("See [the docs](https://x.y) or https://x.y/z."))
            .isEqualTo("See the docs or")
    }

    @Test
    fun `emoji disappear without joining words`() {
        assertThat(SpeechFormatter.spoken("Good morning \uD83D\uDE00sun is out"))
            .isEqualTo("Good morning sun is out")
    }

    @Test
    fun `units expand to words`() {
        assertThat(SpeechFormatter.spoken("Wind 7 km/h, 19°C, 40% chance."))
            .isEqualTo("Wind 7 kilometres per hour, 19 degrees Celsius, 40 percent chance.")
    }

    @Test
    fun `quotes go but possessives stay`() {
        assertThat(SpeechFormatter.spoken("She said \"Mum's here\"."))
            .isEqualTo("She said Mum's here.")
    }

    @Test
    fun `blank in means blank out`() {
        assertThat(SpeechFormatter.spoken("   ")).isEmpty()
    }
}
