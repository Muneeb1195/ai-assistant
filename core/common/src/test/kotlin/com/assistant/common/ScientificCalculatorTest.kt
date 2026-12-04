package com.assistant.common

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ScientificCalculatorTest {

    private fun valueOf(expr: String): Double {
        val r = Calculator.evaluate(expr)
        assertThat(r).isInstanceOf(Calculator.Result.Value::class.java)
        return (r as Calculator.Result.Value).number
    }

    @Test
    fun `powers and roots compute`() {
        assertThat(valueOf("2^10")).isEqualTo(1024.0)
        assertThat(valueOf("2 to the power of 10")).isEqualTo(1024.0)
        assertThat(valueOf("5 squared plus 3 cubed")).isEqualTo(52.0)
        assertThat(valueOf("sqrt(144)")).isEqualTo(12.0)
        assertThat(valueOf("square root of 144")).isEqualTo(12.0)
        assertThat(valueOf("cube root of 27")).isWithin(1e-9).of(3.0)
    }

    @Test
    fun `trig, logs, factorial, and modulo compute`() {
        assertThat(valueOf("sin(30)")).isWithin(1e-6).of(0.5)
        assertThat(valueOf("cos 60")).isWithin(1e-6).of(0.5)
        assertThat(valueOf("log(1000)")).isWithin(1e-6).of(3.0)
        assertThat(valueOf("6!")).isEqualTo(720.0)
        assertThat(valueOf("factorial of 5")).isEqualTo(120.0)
        assertThat(valueOf("17 mod 5")).isEqualTo(2.0)
    }

    @Test
    fun `percentages, commas, currency, and trailing punctuation compute`() {
        assertThat(valueOf("15% of $1,200?")).isWithin(1e-6).of(180.0)
        assertThat(valueOf("20% off 150")).isWithin(1e-6).of(120.0)
        assertThat(valueOf("200 + 15%")).isWithin(1e-6).of(230.0)
        assertThat(valueOf("add 15% to 200")).isWithin(1e-6).of(230.0)

        val pct = Calculator.evaluate("what percent of 80 is 20") as Calculator.Result.TextAnswer
        assertThat(pct.spoken).isEqualTo("25%")
    }

    @Test
    fun `linear and quadratic equations solve deterministically`() {
        val lin = Calculator.evaluate("2x + 5 = 15") as Calculator.Result.TextAnswer
        assertThat(lin.spoken).isEqualTo("x = 5")
        assertThat(lin.numericValue).isWithin(1e-9).of(5.0)

        val quad = Calculator.evaluate("x^2 - 5x + 6 = 0") as Calculator.Result.TextAnswer
        assertThat(quad.spoken).isEqualTo("x = 2 or x = 3")
    }
}
