package com.assistant.common

/**
 * Exact arithmetic for spoken sums. A language model predicts text; it does
 * not compute — "12 times 8" deserves an answer, not a guess. So this is a
 * tiny recursive-descent evaluator with no model behind it.
 *
 * Word forms ("twelve"?) are deliberately NOT handled here: the router hears
 * digits and operator words ("plus", "divided by"), and anything else fails
 * closed (see [Result.Invalid]) so the turn cascades instead of guessing.
 */
object Calculator {

    sealed interface Result {
        data class Value(val number: Double) : Result
        /** 1/0 and friends: honest, not infinite. */
        data object DivideByZero : Result
        /** Not an expression at all — the caller must not answer from this. */
        data object Invalid : Result
    }

    fun evaluate(raw: String): Result {
        val text = normalize(raw)
        if (text.isEmpty()) return Result.Invalid
        return try {
            val parser = Parser(text)
            val value = parser.expression()
            if (parser.atEnd()) {
                if (!value.isFinite()) Result.DivideByZero else Result.Value(value)
            } else {
                Result.Invalid
            }
        } catch (e: ArithmeticException) {
            Result.DivideByZero
        } catch (e: IllegalArgumentException) {
            Result.Invalid
        }
    }

    /**
     * Speaks a value the way a person would: integral doubles lose the
     * ".0" ("20", never "20.0"), the rest are trimmed short.
     */
    fun speak(value: Double): String {
        if (value.isNaN() || value.isInfinite()) return "that has no answer"
        return if (value == kotlin.math.floor(value) && kotlin.math.abs(value) < 1e15) {
            value.toLong().toString()
        } else {
            "%.6f".format(value).trimEnd('0').trimEnd('.')
        }
    }

    private fun normalize(raw: String): String {
        var text = raw.lowercase().trim()
        // Multi-word operators first, so "divided" never meets "by" alone.
        text = text.replace("divided by", "/")
        text = text.replace("multiplied by", "*")
        text = text.replace("times", "*")
        text = text.replace("plus", "+")
        text = text.replace("minus", "-")
        text = text.replace("over", "/")
        text = text.replace("percent of", "% of")
        text = text.replace("percent", "%")
        // "10% of 200" reads as a fraction of something: the % binds first.
        text = text.replace(" of ", "*")
        text = text.replace("x", "*")
        text = text.replace("×", "*")
        text = text.replace("÷", "/")
        return text.replace(" ", "")
    }

    private class Parser(private val text: String) {
        private var pos = 0

        fun atEnd(): Boolean = pos >= text.length

        fun expression(): Double {
            var value = term()
            while (!atEnd()) {
                value = when (text[pos]) {
                    '+' -> { pos++; value + term() }
                    '-' -> { pos++; value - term() }
                    else -> return value
                }
            }
            return value
        }

        private fun term(): Double {
            var value = factor()
            while (!atEnd()) {
                value = when (text[pos]) {
                    '*' -> { pos++; value * factor() }
                    '/' -> {
                        pos++
                        val divisor = factor()
                        if (divisor == 0.0) throw ArithmeticException("division by zero")
                        value / divisor
                    }
                    else -> return value
                }
            }
            return value
        }

        private fun factor(): Double {
            if (!atEnd() && text[pos] == '-') {
                pos++
                return -factor()
            }
            return postfix()
        }

        private fun postfix(): Double {
            var value = primary()
            while (!atEnd() && text[pos] == '%') {
                pos++
                value /= 100.0
            }
            return value
        }

        private fun primary(): Double {
            if (!atEnd() && text[pos] == '(') {
                pos++
                val value = expression()
                if (atEnd() || text[pos] != ')') throw IllegalArgumentException("unbalanced bracket")
                pos++
                return value
            }
            val start = pos
            while (!atEnd() && (text[pos].isDigit() || text[pos] == '.')) pos++
            if (start == pos) throw IllegalArgumentException("expected a number")
            return text.substring(start, pos).toDoubleOrNull()
                ?: throw IllegalArgumentException("not a number")
        }
    }
}
