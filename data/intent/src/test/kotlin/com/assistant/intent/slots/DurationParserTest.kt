package com.assistant.intent.slots

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Compound durations are the whole point of this parser: "one hour thirty
 * minutes" and "1h30m" are both natural, and both must total ninety minutes
 * rather than whichever fragment happened to match last.
 */
class DurationParserTest {

    private val parser = DurationParser()

    @Test
    fun `minutes`() { assertMillis("10 minutes", 600_000L) }

    @Test
    fun `a minute`() { assertMillis("a minute", 60_000L) }

    @Test
    fun `worded number`() { assertMillis("twenty seconds", 20_000L) }

    @Test
    fun `compact hours and minutes`() { assertMillis("1h30m", 5_400_000L) }

    @Test
    fun `bare compact hours`() { assertMillis("2h", 7_200_000L) }

    @Test
    fun `an hour and a half`() { assertMillis("an hour and a half", 5_400_000L) }

    @Test
    fun `two hours and a half`() { assertMillis("two hours and a half", 10_800_000L) }

    @Test
    fun `half an hour`() { assertMillis("half an hour", 1_800_000L) }

    @Test
    fun `half hour without an article`() { assertMillis("half hour", 1_800_000L) }

    @Test
    fun `chained worded units accumulate`() {
        // NUM_UNIT fires twice; the cursor must advance past "one hour" so
        // "thirty minutes" adds rather than overwriting.
        assertMillis("one hour thirty minutes", 5_400_000L)
    }

    @Test
    fun `chained digit units accumulate`() { assertMillis("2 hours 15 minutes", 8_100_000L) }

    @Test
    fun `seconds`() { assertMillis("90 seconds", 90_000L) }

    @Test
    fun `days`() { assertMillis("2 days", 172_800_000L) }

    @Test
    fun `weeks`() { assertMillis("1 week", 604_800_000L) }

    @Test
    fun `non duration text is rejected`() {
        assertThat(parser.parse("banana")).isNull()
        assertThat(parser.parse("")).isNull()
        // A bare number is not a duration without a unit.
        assertThat(parser.parse("30")).isNull()
    }

    @Test
    fun `range spans every consumed fragment`() {
        val m = parser.parse("one hour thirty minutes")!!
        assertThat("one hour thirty minutes".substring(m.range.first, m.range.last + 1))
            .isEqualTo("one hour thirty minutes")
    }

    @Test
    fun `value inside a sentence is located precisely`() {
        // The tail after the duration is what a rule treats as a label.
        val m = parser.parse("10 minutes for the pasta")!!
        assertThat(m.millis).isEqualTo(600_000L)
        assertThat("10 minutes for the pasta".substring(m.range.last + 1))
            .isEqualTo(" for the pasta")
    }

    private fun assertMillis(input: String, expected: Long) {
        val m = parser.parse(input)
        assertThat(m).isNotNull()
        assertThat(m!!.millis).isEqualTo(expected)
    }
}
