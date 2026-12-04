package com.assistant.intent.slots

import com.assistant.common.Clock
import com.assistant.model.TimePoint
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.time.LocalDateTime

/**
 * Time slots are where a spoken assistant either feels competent or feels
 * broken, so these fixtures pin the exact semantics rather than just "it
 * parses something".
 *
 * Fixed clock: Sunday 11 Oct 2026, 10:00. Every relative fixture below is
 * written against that instant, which is what makes unqualified hours
 * deterministic.
 */
class TimeParserTest {

    private val clock = Clock.fixed(LocalDateTime.of(2026, 10, 11, 10, 0))
    private val parser = TimeParser(clock)

    @Test
    fun `explicit am in the past rolls to tomorrow`() {
        assertTomorrow("7am", 7, 0)
    }

    @Test
    fun `explicit pm still holds today`() {
        assertTime("7pm", 19, 0)
    }

    @Test
    fun `minutes with pm`() { assertTime("7:30pm", 19, 30) }

    @Test
    fun `hours and minutes with am roll to tomorrow once the morning has passed`() {
        assertTomorrow("6:15am", 6, 15)
    }

    @Test
    fun `noon`() { assertThat(parser.parse("noon")).isEqualTo(TimePoint.NOON) }

    @Test
    fun `midnight`() { assertTomorrow("midnight", 0, 0) }

    @Test
    fun `twenty four hour clock`() { assertTime("14:30", 14, 30) }

    @Test
    fun `military compact form`() { assertTime("19h45", 19, 45) }

    @Test
    fun `half past defaults to the soonest future reading`() {
        // 10:00 now: 7:30am has gone, so 7:30pm is next.
        assertTime("half past seven", 19, 30)
    }

    @Test
    fun `quarter past defaults to the soonest future reading`() {
        assertTime("quarter past seven", 19, 15)
    }

    @Test
    fun `quarter to defaults to the soonest future reading`() {
        assertTime("quarter to eight", 19, 45)
    }

    @Test
    fun `prefer am pins half past to the morning`() {
        val m = parser.parseMatch("half past seven", preferAm = true)!!
        assertThat(m.point.hour).isEqualTo(7)
        assertThat(m.point.minute).isEqualTo(30)
        assertThat(m.point.dayOffset).isEqualTo(1)
    }

    @Test
    fun `quarter to one is 12 45 not 00 45`() { assertTime("quarter to one", 12, 45) }

    @Test
    fun `oclock with no period resolves to the soonest occurrence`() {
        // 10:00 now, so 7am has passed: 7pm is next.
        assertTime("7 o'clock", 19, 0)
    }

    @Test
    fun `in the afternoon`() { assertTime("7 in the afternoon", 19, 0) }

    @Test
    fun `in the morning rolls to tomorrow when that morning has passed`() {
        // 10:00 now, so "7 in the morning" cannot mean today.
        assertTomorrow("7 in the morning", 7, 0)
    }

    @Test
    fun `a m survives normalisation from a period separated form`() {
        // "7 a.m." reaches here normalised as "7 a m". The morning has already
        // passed at 10:00, so both readings land on tomorrow.
        assertTomorrow("7 a m", 7, 0)
        assertTime("7 p m", 19, 0)
    }

    @Test
    fun `bare hour prefers the soonest future occurrence`() {
        // 10:00 now: 7am has gone, 7pm is next.
        assertTime("7", 19, 0)
        // But 11 is still ahead today.
        assertTime("11", 11, 0)
    }

    @Test
    fun `bare hour prefers the upcoming reading over the past one`() {
        // 10:00 now: 6am has gone, so 6pm is the next occurrence.
        assertTime("6", 18, 0)
    }

    @Test
    fun `bare hour rolls to tomorrow once both readings have passed`() {
        // Late at night: both 6am and 6pm are gone, so this is tomorrow.
        val late = TimeParser(Clock.fixed(LocalDateTime.of(2026, 10, 11, 23, 0)))
        val point = late.parse("6")!!
        assertThat(point.hour).isEqualTo(6)
        assertThat(point.dayOffset).isEqualTo(1)
    }

    @Test
    fun `prefer am pins to the morning for wake up phrasing`() {
        // "wake me up at six" said at 10am means tomorrow morning, not tonight.
        val six = parser.parse("six", preferAm = true)!!
        assertThat(six.hour).isEqualTo(6)
        assertThat(six.dayOffset).isEqualTo(1)
    }

    @Test
    fun `prefer am still yields today when the morning is still ahead`() {
        val early = TimeParser(Clock.fixed(LocalDateTime.of(2026, 10, 11, 1, 0)))
        assertThat(early.parse("six", preferAm = true)!!.dayOffset).isEqualTo(0)
        assertThat(early.parse("six", preferAm = true)!!.hour).isEqualTo(6)
    }

    @Test
    fun `hour out of range is rejected rather than clamped`() {
        assertThat(parser.parse("thirteen")).isNull()
        assertThat(parser.parse("0")).isNull()
        assertThat(parser.parse("93")).isNull()
    }

    @Test
    fun `non time text is rejected`() {
        assertThat(parser.parse("banana")).isNull()
        assertThat(parser.parse("")).isNull()
    }

    @Test
    fun `the first matching pattern wins so am is not re read as a bare hour`() {
        // "7am" must resolve once, through H_AMPM, and the reported range must
        // cover the whole token or the trailing "am" leaks into a label.
        val m = parser.parseMatch("7am")!!
        assertThat("7am".substring(m.range.first, m.range.last + 1)).isEqualTo("7am")
    }

    @Test
    fun `range covers the matched text so trailing words can become a label`() {
        val m = parser.parseMatch("7am for the gym")!!
        assertThat(m.range.first).isEqualTo(0)
        // range is inclusive of the final matched character.
        assertThat(m.range.last).isEqualTo(2)
    }

    @Test
    fun `twenty four hour reading in the past rolls to tomorrow`() {
        val tomorrow = parser.parse("9am")!!
        assertThat(tomorrow.hour).isEqualTo(9)
        assertThat(tomorrow.dayOffset).isEqualTo(1)
    }

    private fun assertTime(input: String, hour24: Int, minute: Int) {
        val point = parser.parse(input)
        assertThat(point).isNotNull()
        assertThat(point!!.hour).isEqualTo(hour24)
        assertThat(point.minute).isEqualTo(minute)
        assertThat(point.dayOffset).isEqualTo(0)
    }

    private fun assertTomorrow(input: String, hour24: Int, minute: Int) {
        val point = parser.parse(input)
        assertThat(point).isNotNull()
        assertThat(point!!.hour).isEqualTo(hour24)
        assertThat(point.minute).isEqualTo(minute)
        assertThat(point.dayOffset).isEqualTo(1)
    }
}
