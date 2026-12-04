package com.assistant.common

import com.google.common.truth.Truth.assertThat
import java.time.LocalDate
import org.junit.Test

class DateMathCalculatorTest {

    private val today = LocalDate.of(2026, 12, 5)

    @Test
    fun `days until named date and holiday`() {
        val xmas = DateMathCalculator.evaluate("how many days until Christmas", today)
        assertThat((xmas as DateMathCalculator.Result.Answer).spoken).contains("20 days until")

        val ny = DateMathCalculator.evaluate("how many days until New Year", today)
        assertThat((ny as DateMathCalculator.Result.Answer).spoken).contains("27 days until")
    }

    @Test
    fun `date offset forward and backward`() {
        val fwd = DateMathCalculator.evaluate("what date is 10 days from now", today)
        assertThat((fwd as DateMathCalculator.Result.Answer).spoken).contains("December 15, 2026")

        val back = DateMathCalculator.evaluate("what day was 2 weeks ago", today)
        assertThat((back as DateMathCalculator.Result.Answer).spoken).contains("November 21, 2026")
    }

    @Test
    fun `days between two dates`() {
        val between = DateMathCalculator.evaluate("how many days between May 1 and June 15", today)
        assertThat((between as DateMathCalculator.Result.Answer).spoken).startsWith("45 days between")
    }
}
