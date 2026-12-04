package com.assistant.common

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * The calculator computes; it never guesses. Anything that is not an
 * expression must come back [Calculator.Result.Invalid] so the turn
 * cascades to the next tier instead of being answered from nothing.
 */
class CalculatorTest {

    private fun valueOf(expression: String): Double {
        val result = Calculator.evaluate(expression)
        assertThat(result).isInstanceOf(Calculator.Result.Value::class.java)
        return (result as Calculator.Result.Value).number
    }

    @Test
    fun `digits and symbols compute`() {
        assertThat(valueOf("12*8")).isEqualTo(96.0)
        assertThat(valueOf("(2+3)*4")).isEqualTo(20.0)
        assertThat(valueOf("7-10")).isEqualTo(-3.0)
    }

    @Test
    fun `spoken operator words compute`() {
        assertThat(valueOf("12 times 8")).isEqualTo(96.0)
        assertThat(valueOf("20 divided by 4")).isEqualTo(5.0)
        assertThat(valueOf("3 plus 4 minus 1")).isEqualTo(6.0)
    }

    @Test
    fun `percent binds before of`() {
        // "10 percent of 200" is a tenth of two hundred, not ten times it.
        assertThat(valueOf("10 percent of 200")).isEqualTo(20.0)
    }

    @Test
    fun `division by zero is honest, not infinite`() {
        assertThat(Calculator.evaluate("1/0")).isEqualTo(Calculator.Result.DivideByZero)
        assertThat(Calculator.evaluate("1/(2-2)")).isEqualTo(Calculator.Result.DivideByZero)
    }

    @Test
    fun `non-expressions are invalid, never zero`() {
        // Zero would be an answer; Invalid is a refusal to answer.
        assertThat(Calculator.evaluate("what is the weather")).isEqualTo(Calculator.Result.Invalid)
        assertThat(Calculator.evaluate("")).isEqualTo(Calculator.Result.Invalid)
        assertThat(Calculator.evaluate("12+")).isEqualTo(Calculator.Result.Invalid)
        assertThat(Calculator.evaluate("(2+3")).isEqualTo(Calculator.Result.Invalid)
    }

    @Test
    fun `spoken values drop the pointless decimal`() {
        assertThat(Calculator.speak(20.0)).isEqualTo("20")
        assertThat(Calculator.speak(2.5)).isEqualTo("2.5")
        assertThat(Calculator.speak(0.1 + 0.2)).isEqualTo("0.3")
    }
}
