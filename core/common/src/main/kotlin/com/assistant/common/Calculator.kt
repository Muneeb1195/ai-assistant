package com.assistant.common

import java.util.Locale
import kotlin.math.PI
import kotlin.math.E
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.cbrt
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Exact scientific calculator & linear/quadratic equation solver for Tier 0.
 *
 * A language model predicts text; it does not compute. Everything that parses
 * as arithmetic, percentages, scientific functions, or a 1-variable linear /
 * quadratic equation is solved deterministically here; anything else returns
 * [Result.Invalid] so the turn escalates cleanly instead of guessing.
 */
object Calculator {

    sealed interface Result {
        data class Value(val number: Double) : Result
        data class TextAnswer(val spoken: String, val numericValue: Double? = null) : Result
        /** 1/0 and friends: honest, not infinite. */
        data object DivideByZero : Result
        /** Not an expression at all — the caller must not answer from this. */
        data object Invalid : Result
    }

    fun evaluate(raw: String): Result {
        val trimmed = stripTrailingPunctuation(raw)
        if (trimmed.isEmpty()) return Result.Invalid

        // 1. Equations with "=" (linear / quadratic in 1 variable).
        if ('=' in trimmed) {
            return solveEquation(trimmed)
        }

        // 2. "what percent of 80 is 20" / "20 is what percent of 80"
        solveWhatPercent(trimmed)?.let { return it }

        // 3. "20% off 150", "add 15% to 200", "200 + 15%", "200 - 20%"
        solvePercentAdjustment(trimmed)?.let { return it }

        // 4. General scientific expression.
        val text = normalizeExpression(trimmed)
        if (text.isEmpty()) return Result.Invalid
        return try {
            val parser = Parser(text, variableName = null, variableValue = 0.0)
            val value = parser.expression()
            if (parser.atEnd()) {
                if (!value.isFinite()) Result.DivideByZero else Result.Value(value)
            } else {
                Result.Invalid
            }
        } catch (_: ArithmeticException) {
            Result.DivideByZero
        } catch (_: IllegalArgumentException) {
            Result.Invalid
        }
    }

    /**
     * Speaks a value the way a person would: integral doubles lose the
     * ".0" ("20", never "20.0"), the rest are trimmed short.
     */
    fun speak(value: Double): String {
        if (value.isNaN() || value.isInfinite()) return "that has no answer"
        val rounded = if (abs(value) < 1e-12) 0.0 else value
        return if (abs(rounded - floor(rounded)) < 1e-9 && abs(rounded) < 1e15) {
            rounded.toLong().toString()
        } else {
            "%.6f".format(Locale.US, rounded).trimEnd('0').trimEnd('.')
        }
    }

    // ---- Special percentage & equation forms -------------------------------

    private val WHAT_PERCENT_OF_RE = Regex(
        """^(?:what\s+(?:percent|percentage|%)\s+of\s+(.+?)\s+is\s+(.+)|(.+?)\s+is\s+what\s+(?:percent|percentage|%)\s+of\s+(.+))$""",
        RegexOption.IGNORE_CASE,
    )

    private fun solveWhatPercent(raw: String): Result? {
        val m = WHAT_PERCENT_OF_RE.matchEntire(raw) ?: return null
        val wholeRaw = m.groupValues[1].ifBlank { m.groupValues[4] }
        val partRaw = m.groupValues[2].ifBlank { m.groupValues[3] }
        val whole = evalSimpleNumber(wholeRaw) ?: return Result.Invalid
        val part = evalSimpleNumber(partRaw) ?: return Result.Invalid
        if (abs(whole) < 1e-12) return Result.DivideByZero
        val pct = (part / whole) * 100.0
        return Result.TextAnswer("${speak(pct)}%", pct)
    }

    private val PERCENT_OFF_RE = Regex(
        """^(\d+(?:,\d{3})*(?:\.\d+)?)\s*(?:%|percent)\s+(?:off|discount\s+on)\s+([$£€]?\s*\d+(?:,\d{3})*(?:\.\d+)?)$""",
        RegexOption.IGNORE_CASE,
    )
    private val PERCENT_ADD_TO_RE = Regex(
        """^add\s+(\d+(?:,\d{3})*(?:\.\d+)?)\s*(?:%|percent)\s+to\s+([$£€]?\s*\d+(?:,\d{3})*(?:\.\d+)?)$""",
        RegexOption.IGNORE_CASE,
    )
    private val BASE_PLUS_MINUS_PERCENT_RE = Regex(
        """^([$£€]?\s*\d+(?:,\d{3})*(?:\.\d+)?)\s*([+\-])\s*(\d+(?:,\d{3})*(?:\.\d+)?)\s*(?:%|percent)$""",
        RegexOption.IGNORE_CASE,
    )

    private fun solvePercentAdjustment(raw: String): Result? {
        PERCENT_OFF_RE.matchEntire(raw)?.let { m ->
            val pct = cleanNumber(m.groupValues[1]) ?: return Result.Invalid
            val base = cleanNumber(m.groupValues[2]) ?: return Result.Invalid
            return Result.Value(base * (1.0 - pct / 100.0))
        }
        PERCENT_ADD_TO_RE.matchEntire(raw)?.let { m ->
            val pct = cleanNumber(m.groupValues[1]) ?: return Result.Invalid
            val base = cleanNumber(m.groupValues[2]) ?: return Result.Invalid
            return Result.Value(base * (1.0 + pct / 100.0))
        }
        BASE_PLUS_MINUS_PERCENT_RE.matchEntire(raw)?.let { m ->
            val base = cleanNumber(m.groupValues[1]) ?: return Result.Invalid
            val op = m.groupValues[2]
            val pct = cleanNumber(m.groupValues[3]) ?: return Result.Invalid
            val ans = if (op == "+") base * (1.0 + pct / 100.0) else base * (1.0 - pct / 100.0)
            return Result.Value(ans)
        }
        return null
    }

    private fun evalSimpleNumber(raw: String): Double? {
        val cleaned = raw.trim().replace(Regex("[$£€,]"), "")
        return cleaned.toDoubleOrNull()
    }

    private fun cleanNumber(raw: String): Double? =
        raw.trim().replace(Regex("[$£€,\\s]"), "").toDoubleOrNull()

    private fun solveEquation(raw: String): Result {
        val parts = raw.split('=')
        if (parts.size != 2) return Result.Invalid
        val lhsNorm = normalizeEquationSide(parts[0])
        val rhsNorm = normalizeEquationSide(parts[1])
        if (lhsNorm.isEmpty() || rhsNorm.isEmpty()) return Result.Invalid

        // Find single-letter variable (excluding function names and constants e/pi).
        val varName = findSingleVariable("$lhsNorm=$rhsNorm") ?: return Result.Invalid

        fun f(x: Double): Double? {
            return try {
                val pL = Parser(lhsNorm, varName, x)
                val lVal = pL.expression()
                if (!pL.atEnd() || !lVal.isFinite()) return null
                val pR = Parser(rhsNorm, varName, x)
                val rVal = pR.expression()
                if (!pR.atEnd() || !rVal.isFinite()) return null
                lVal - rVal
            } catch (_: Exception) {
                null
            }
        }

        val f0 = f(0.0) ?: return Result.Invalid
        val f1 = f(1.0) ?: return Result.Invalid
        val fNeg1 = f(-1.0) ?: return Result.Invalid
        val f2 = f(2.0) ?: return Result.Invalid

        // Fit f(x) = a*x^2 + b*x + c via finite differences, verify at x = 2.
        val c = f0
        val a = (f1 + fNeg1 - 2.0 * f0) / 2.0
        val b = (f1 - fNeg1) / 2.0
        val check2 = a * 4.0 + b * 2.0 + c
        if (abs(check2 - f2) > 1e-5) return Result.Invalid

        return if (abs(a) < 1e-9) {
            if (abs(b) < 1e-9) {
                if (abs(c) < 1e-9) Result.TextAnswer("$varName can be any number")
                else Result.TextAnswer("That equation has no solution")
            } else {
                val root = -c / b
                Result.TextAnswer("$varName = ${speak(root)}", root)
            }
        } else {
            val disc = b * b - 4.0 * a * c
            when {
                disc < -1e-9 -> Result.TextAnswer("That equation has no real solutions")
                abs(disc) <= 1e-9 -> {
                    val root = -b / (2.0 * a)
                    Result.TextAnswer("$varName = ${speak(root)}", root)
                }
                else -> {
                    val sq = sqrt(disc)
                    val r1 = (-b - sq) / (2.0 * a)
                    val r2 = (-b + sq) / (2.0 * a)
                    val sorted = listOf(r1, r2).sorted()
                    Result.TextAnswer("$varName = ${speak(sorted[0])} or $varName = ${speak(sorted[1])}")
                }
            }
        }
    }

    private fun findSingleVariable(expr: String): Char? {
        // Strip known multi-letter function/constant tokens first.
        val stripped = expr
            .replace(Regex("""\b(?:sqrt|cbrt|asin|acos|atan|sin|cos|tan|log|ln|abs|round|floor|ceil|pi|mod|rad)\b"""), "")
        val vars = stripped.filter { it.isLetter() }.toSet()
        return if (vars.size == 1) vars.first() else null
    }

    // ---- Normalization -----------------------------------------------------

    private fun stripTrailingPunctuation(raw: String): String {
        var s = raw.trim().trimEnd('?', '.', ' ')
        while (s.endsWith('!') && s.length >= 2 && s[s.length - 2] !in '0'..'9' && s[s.length - 2] != ')') {
            s = s.dropLast(1).trimEnd()
        }
        return s
    }

    private fun normalizeExpression(raw: String): String {
        var text = commonSpokenNormalize(raw)
        // Treat bare 'x' as multiplication only in non-equation arithmetic.
        text = text.replace("x", "*")
        return text.replace(" ", "")
    }

    private fun normalizeEquationSide(raw: String): String {
        val text = commonSpokenNormalize(raw)
        return text.replace(" ", "")
    }

    private fun commonSpokenNormalize(raw: String): String {
        var text = raw.lowercase(Locale.US).trim()
        // Strip currency symbols and thousands commas inside numbers (e.g. 1,250 -> 1250).
        text = text.replace(Regex("[$£€]"), "")
        text = text.replace(Regex("""(\d),(\d{3})"""), "$1$2")
        text = text.replace(Regex("""(\d),(\d{3})"""), "$1$2")

        // Spoken prefixes/fractions
        text = text.replace(Regex("""\bhalf\s+of\s+"""), "0.5*")
        text = text.replace(Regex("""\b(?:a\s+)?quarter\s+of\s+"""), "0.25*")
        text = text.replace(Regex("""\bdouble\s+(?:of\s+)?"""), "2*")
        text = text.replace(Regex("""\btriple\s+(?:of\s+)?"""), "3*")

        // Roots & trig spoken phrases
        text = text.replace(Regex("""\b(?:the\s+)?square\s+root\s+of\s+"""), "sqrt ")
        text = text.replace(Regex("""\b(?:the\s+)?cube\s+root\s+of\s+"""), "cbrt ")
        text = text.replace("√", "sqrt ")
        text = text.replace(Regex("""\bsine\s+(?:of\s+)?"""), "sin ")
        text = text.replace(Regex("""\bcosine\s+(?:of\s+)?"""), "cos ")
        text = text.replace(Regex("""\btangent\s+(?:of\s+)?"""), "tan ")
        text = text.replace(Regex("""\bnatural\s+log\s+(?:of\s+)?"""), "ln ")
        text = text.replace(Regex("""\blog\s+(?:of\s+)?"""), "log ")

        // Factorial spoken phrases: "factorial of 5" -> "(5)!", "5 factorial" -> "5!"
        text = text.replace(Regex("""\bfactorial\s+of\s+(\d+)"""), "($1)!")
        text = text.replace(Regex("""(\d+)\s+factorial\b"""), "$1!")

        // Powers
        text = text.replace("**", "^")
        text = text.replace(Regex("""\bsquared\b"""), "^2")
        text = text.replace(Regex("""\bcubed\b"""), "^3")
        text = text.replace(Regex("""\bto\s+the\s+(?:power\s+of|(\d+)(?:st|nd|rd|th)\s+power)\b""")) { m ->
            val exp = m.groupValues[1]
            if (exp.isNotEmpty()) "^$exp" else "^"
        }
        text = text.replace(Regex("""\braised\s+to\s+(?:the\s+power\s+of\s+)?"""), "^")
        text = text.replace(Regex("""\bto\s+the\s+"""), "^")

        // Modulo
        text = text.replace(Regex("""\bremainder\s+of\s+(.+?)\s+divided\s+by\s+(.+)"""), "($1)%($2)")
        text = text.replace(Regex("""\bmodulo\b"""), " mod ")

        // Arithmetic words
        text = text.replace("divided by", "/")
        text = text.replace("multiplied by", "*")
        text = text.replace("times", "*")
        text = text.replace("plus", "+")
        text = text.replace("minus", "-")
        text = text.replace("over", "/")
        text = text.replace("percent of", "% of")
        text = text.replace("percent", "%")
        text = text.replace(" of ", "*")
        text = text.replace("×", "*")
        text = text.replace("÷", "/")
        text = text.replace("π", "pi")
        // Replace modulo keyword with distinct internal operator '#' so '%' remains percentage!
        text = text.replace(Regex("""\bmod\b"""), "#")
        return text
    }

    // ---- Recursive-descent parser ------------------------------------------

    private class Parser(
        private val text: String,
        private val variableName: Char?,
        private val variableValue: Double,
    ) {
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
            var value = unary()
            while (!atEnd()) {
                when {
                    text[pos] == '*' -> { pos++; value *= unary() }
                    text[pos] == '/' -> {
                        pos++
                        val divisor = unary()
                        if (divisor == 0.0) throw ArithmeticException("division by zero")
                        value /= divisor
                    }
                    text[pos] == '#' -> {
                        pos++
                        val divisor = unary()
                        if (divisor == 0.0) throw ArithmeticException("division by zero")
                        value %= divisor
                    }
                    // Implicit multiplication: 2(3+4), 2pi, 3sqrt(9), 2x, (a)(b)
                    startsImplicitFactor() -> {
                        value *= unary()
                    }
                    else -> return value
                }
            }
            return value
        }

        private fun startsImplicitFactor(): Boolean {
            if (atEnd()) return false
            val c = text[pos]
            return c == '(' || c.isLetter()
        }

        private fun unary(): Double {
            if (!atEnd() && text[pos] == '-') {
                pos++
                return -unary()
            }
            if (!atEnd() && text[pos] == '+') {
                pos++
                return unary()
            }
            return power()
        }

        private fun power(): Double {
            val base = postfix()
            if (!atEnd() && text[pos] == '^') {
                pos++
                val exp = unary()
                return base.pow(exp)
            }
            return base
        }

        private fun postfix(): Double {
            var value = primary()
            while (!atEnd()) {
                when (text[pos]) {
                    '%' -> {
                        pos++
                        value /= 100.0
                    }
                    '!' -> {
                        pos++
                        value = factorial(value)
                    }
                    else -> return value
                }
            }
            return value
        }

        private fun primary(): Double {
            if (atEnd()) throw IllegalArgumentException("unexpected end")
            val c = text[pos]
            if (c == '(') {
                pos++
                val value = expression()
                if (atEnd() || text[pos] != ')') throw IllegalArgumentException("unbalanced bracket")
                pos++
                return value
            }
            if (c.isLetter()) {
                val fnOrConst = readIdentifier()
                return when (fnOrConst) {
                    "pi" -> PI
                    "e" -> if (variableName == 'e') variableValue else E
                    "sqrt" -> sqrtChecked(readFnArg())
                    "cbrt" -> cbrt(readFnArg())
                    "sin" -> sin(Math.toRadians(readFnArg()))
                    "cos" -> cos(Math.toRadians(readFnArg()))
                    "tan" -> tan(Math.toRadians(readFnArg()))
                    "asin" -> Math.toDegrees(asin(readFnArg()))
                    "acos" -> Math.toDegrees(acos(readFnArg()))
                    "atan" -> Math.toDegrees(atan(readFnArg()))
                    "log" -> logChecked(readFnArg(), base10 = true)
                    "ln" -> logChecked(readFnArg(), base10 = false)
                    "abs" -> abs(readFnArg())
                    "round" -> round(readFnArg())
                    "floor" -> floor(readFnArg())
                    "ceil" -> ceil(readFnArg())
                    "rad" -> Math.toDegrees(readFnArg())
                    else -> {
                        if (variableName != null && fnOrConst == variableName.toString()) {
                            variableValue
                        } else if (variableName != null && fnOrConst.endsWith(variableName)) {
                            // Handle e.g. "pi" or function-prefixed variable? No, unknown identifier.
                            throw IllegalArgumentException("unknown identifier: $fnOrConst")
                        } else {
                            throw IllegalArgumentException("unknown identifier: $fnOrConst")
                        }
                    }
                }
            }
            val start = pos
            while (!atEnd() && (text[pos].isDigit() || text[pos] == '.')) pos++
            if (start == pos) throw IllegalArgumentException("expected a number")
            return text.substring(start, pos).toDoubleOrNull()
                ?: throw IllegalArgumentException("not a number")
        }

        private fun readIdentifier(): String {
            val start = pos
            while (!atEnd() && text[pos].isLetter()) {
                // If we are in equation mode and hit a known prefix like "sinx" without parens,
                // stop after the known function name so "x" parses as the next factor.
                val sub = text.substring(start, pos + 1)
                if (sub in FUNCTIONS && pos + 1 < text.length && text[pos + 1] != '(') {
                    pos++
                    return sub
                }
                pos++
            }
            val ident = text.substring(start, pos)
            // Also allow "pi" followed immediately by variable like "2pix"
            if (variableName != null && ident.length > 1 && ident.startsWith("pi")) {
                pos = start + 2
                return "pi"
            }
            return ident
        }

        private fun readFnArg(): Double {
            if (!atEnd() && text[pos] == '(') {
                pos++
                val v = expression()
                if (atEnd() || text[pos] != ')') throw IllegalArgumentException("unbalanced bracket")
                pos++
                return v
            }
            return unary()
        }

        private fun sqrtChecked(v: Double): Double {
            if (v < 0.0) throw IllegalArgumentException("negative sqrt")
            return sqrt(v)
        }

        private fun logChecked(v: Double, base10: Boolean): Double {
            if (v <= 0.0) throw IllegalArgumentException("non-positive log")
            return if (base10) log10(v) else ln(v)
        }

        private fun factorial(v: Double): Double {
            if (v < 0 || v > 170 || abs(v - floor(v)) > 1e-9) {
                throw IllegalArgumentException("invalid factorial")
            }
            var acc = 1.0
            val n = v.toInt()
            for (i in 2..n) acc *= i
            return acc
        }

        private companion object {
            val FUNCTIONS = setOf(
                "sqrt", "cbrt", "sin", "cos", "tan", "asin", "acos", "atan",
                "log", "ln", "abs", "round", "floor", "ceil", "rad",
            )
        }
    }
}
