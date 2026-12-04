package com.assistant.common

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Deterministic 1-variable linear & quadratic equation solver for Tier 0.
 *
 * Uses finite differences on `f(x) = LHS(x) - RHS(x)` at `x = 0, 1, -1`
 * and verifies polynomial degree <= 2 at `x = 2` so non-polynomial or
 * malformed equations fail closed ([Calculator.Result.Invalid]).
 */
internal object EquationSolver {

    fun solve(
        raw: String,
        normalizeSide: (String) -> String,
        evalSide: (expr: String, variable: Char, value: Double) -> Double?,
    ): Calculator.Result {
        val parts = raw.split('=')
        if (parts.size != 2) return Calculator.Result.Invalid
        val lhsNorm = normalizeSide(parts[0])
        val rhsNorm = normalizeSide(parts[1])
        if (lhsNorm.isEmpty() || rhsNorm.isEmpty()) return Calculator.Result.Invalid

        val varName = findSingleVariable("$lhsNorm=$rhsNorm") ?: return Calculator.Result.Invalid

        fun f(x: Double): Double? {
            val lVal = evalSide(lhsNorm, varName, x) ?: return null
            val rVal = evalSide(rhsNorm, varName, x) ?: return null
            return lVal - rVal
        }

        val f0 = f(0.0) ?: return Calculator.Result.Invalid
        val f1 = f(1.0) ?: return Calculator.Result.Invalid
        val fNeg1 = f(-1.0) ?: return Calculator.Result.Invalid
        val f2 = f(2.0) ?: return Calculator.Result.Invalid

        val c = f0
        val a = (f1 + fNeg1 - 2.0 * f0) / 2.0
        val b = (f1 - fNeg1) / 2.0
        if (abs(a * 4.0 + b * 2.0 + c - f2) > 1e-5) return Calculator.Result.Invalid

        return if (abs(a) < 1e-9) {
            if (abs(b) < 1e-9) {
                if (abs(c) < 1e-9) Calculator.Result.TextAnswer("$varName can be any number")
                else Calculator.Result.TextAnswer("That equation has no solution")
            } else {
                val root = -c / b
                Calculator.Result.TextAnswer("$varName = ${Calculator.speak(root)}", root)
            }
        } else {
            val disc = b * b - 4.0 * a * c
            when {
                disc < -1e-9 -> Calculator.Result.TextAnswer("That equation has no real solutions")
                abs(disc) <= 1e-9 -> {
                    val root = -b / (2.0 * a)
                    Calculator.Result.TextAnswer("$varName = ${Calculator.speak(root)}", root)
                }
                else -> {
                    val sq = sqrt(disc)
                    val sorted = listOf((-b - sq) / (2.0 * a), (-b + sq) / (2.0 * a)).sorted()
                    Calculator.Result.TextAnswer(
                        "$varName = ${Calculator.speak(sorted[0])} or $varName = ${Calculator.speak(sorted[1])}",
                    )
                }
            }
        }
    }

    private fun findSingleVariable(expr: String): Char? {
        val stripped = expr.replace(
            Regex("""\b(?:sqrt|cbrt|asin|acos|atan|sin|cos|tan|log|ln|abs|round|floor|ceil|pi|mod|rad)\b"""),
            "",
        )
        val vars = stripped.filter { it.isLetter() }.toSet()
        return if (vars.size == 1) vars.first() else null
    }
}
