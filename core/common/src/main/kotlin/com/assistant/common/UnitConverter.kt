package com.assistant.common

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Pure-Kotlin deterministic unit and percentage converter for Tier 0.
 * Zero ML, zero network, exact arithmetic.
 */
object UnitConverter {

    sealed interface Result {
        data class Converted(
            val value: Double,
            val unit: String,
            val expression: String,
            val spoken: String,
        ) : Result

        data object Invalid : Result
    }

    private enum class Category { LENGTH, MASS, VOLUME, SPEED, DATA }

    private data class LinearUnit(
        val category: Category,
        val toBase: Double,
        val singular: String,
        val plural: String,
        val symbol: String,
    )

    private val LINEAR_UNITS: Map<String, LinearUnit> = buildMap {
        fun add(unit: LinearUnit, vararg aliases: String) {
            for (a in aliases) put(a.lowercase(), unit)
        }

        // Length (base: meter)
        add(LinearUnit(Category.LENGTH, 0.001, "millimeter", "millimeters", "mm"), "mm", "millimeter", "millimeters", "millimetre", "millimetres")
        add(LinearUnit(Category.LENGTH, 0.01, "centimeter", "centimeters", "cm"), "cm", "centimeter", "centimeters", "centimetre", "centimetres")
        add(LinearUnit(Category.LENGTH, 1.0, "meter", "meters", "m"), "m", "meter", "meters", "metre", "metres")
        add(LinearUnit(Category.LENGTH, 1000.0, "kilometer", "kilometers", "km"), "km", "kms", "kilometer", "kilometers", "kilometre", "kilometres")
        add(LinearUnit(Category.LENGTH, 0.0254, "inch", "inches", "in"), "in", "inch", "inches")
        add(LinearUnit(Category.LENGTH, 0.3048, "foot", "feet", "ft"), "ft", "foot", "feet")
        add(LinearUnit(Category.LENGTH, 0.9144, "yard", "yards", "yd"), "yd", "yds", "yard", "yards")
        add(LinearUnit(Category.LENGTH, 1609.344, "mile", "miles", "mi"), "mi", "mile", "miles")

        // Mass (base: gram)
        add(LinearUnit(Category.MASS, 0.001, "milligram", "milligrams", "mg"), "mg", "milligram", "milligrams")
        add(LinearUnit(Category.MASS, 1.0, "gram", "grams", "g"), "g", "gram", "grams")
        add(LinearUnit(Category.MASS, 1000.0, "kilogram", "kilograms", "kg"), "kg", "kgs", "kilo", "kilos", "kilogram", "kilograms")
        add(LinearUnit(Category.MASS, 28.349523125, "ounce", "ounces", "oz"), "oz", "ounce", "ounces")
        add(LinearUnit(Category.MASS, 453.59237, "pound", "pounds", "lb"), "lb", "lbs", "pound", "pounds")

        // Volume (base: milliliter)
        add(LinearUnit(Category.VOLUME, 1.0, "milliliter", "milliliters", "ml"), "ml", "milliliter", "milliliters", "millilitre", "millilitres")
        add(LinearUnit(Category.VOLUME, 1000.0, "liter", "liters", "L"), "l", "liter", "liters", "litre", "litres")
        add(LinearUnit(Category.VOLUME, 29.5735295625, "fluid ounce", "fluid ounces", "fl oz"), "fl oz", "floz", "fluid ounce", "fluid ounces")
        add(LinearUnit(Category.VOLUME, 236.5882365, "cup", "cups", "cups"), "cup", "cups")
        add(LinearUnit(Category.VOLUME, 473.176473, "pint", "pints", "pt"), "pt", "pint", "pints")
        add(LinearUnit(Category.VOLUME, 946.352946, "quart", "quarts", "qt"), "qt", "quart", "quarts")
        add(LinearUnit(Category.VOLUME, 3785.411784, "gallon", "gallons", "gal"), "gal", "gallon", "gallons")

        // Speed (base: m/s)
        add(LinearUnit(Category.SPEED, 1.0, "meter per second", "meters per second", "m/s"), "m/s", "mps", "meters per second")
        add(LinearUnit(Category.SPEED, 1000.0 / 3600.0, "kilometer per hour", "kilometers per hour", "km/h"), "km/h", "kmh", "kph", "kmph", "kilometers per hour")
        add(LinearUnit(Category.SPEED, 1609.344 / 3600.0, "mile per hour", "miles per hour", "mph"), "mph", "miles per hour")
        add(LinearUnit(Category.SPEED, 0.514444444, "knot", "knots", "kt"), "kt", "kts", "knot", "knots")

        // Data (base: megabyte, binary 1024 steps)
        add(LinearUnit(Category.DATA, 1.0 / 1024.0, "kilobyte", "kilobytes", "KB"), "kb", "kilobyte", "kilobytes")
        add(LinearUnit(Category.DATA, 1.0, "megabyte", "megabytes", "MB"), "mb", "megabyte", "megabytes")
        add(LinearUnit(Category.DATA, 1024.0, "gigabyte", "gigabytes", "GB"), "gb", "gigabyte", "gigabytes")
        add(LinearUnit(Category.DATA, 1024.0 * 1024.0, "terabyte", "terabytes", "TB"), "tb", "terabyte", "terabytes")
    }

    private enum class TempUnit(val label: String, val symbol: String) {
        C("degrees Celsius", "°C"),
        F("degrees Fahrenheit", "°F"),
        K("Kelvin", "K"),
    }

    private fun parseTemp(raw: String): TempUnit? = when (raw.lowercase().trim()) {
        "c", "°c", "deg c", "degrees c", "celsius", "centigrade" -> TempUnit.C
        "f", "°f", "deg f", "degrees f", "fahrenheit" -> TempUnit.F
        "k", "kelvin" -> TempUnit.K
        else -> null
    }

    private val PERCENT_RE = Regex(
        """^(\d+(?:\.\d+)?)\s*(?:%|percent)\s+(?:of|tip\s+on)\s+(\d+(?:\.\d+)?)$""",
        RegexOption.IGNORE_CASE,
    )

    private val CONVERT_RE = Regex(
        """^(-?\d+(?:\.\d+)?)\s*([a-z°/\s]+?)\s+(?:to|in|into)\s+([a-z°/\s]+)$""",
        RegexOption.IGNORE_CASE,
    )

    fun convert(rawExpression: String): Result {
        val cleaned = rawExpression
            .trim()
            .trimEnd('?', '!', '.', ' ')
            .replace(Regex("[$£€]"), "")
            .replace(Regex("""(\d),(\d{3})"""), "$1$2")
            .replace(Regex("""(\d),(\d{3})"""), "$1$2")
        if (cleaned.isEmpty()) return Result.Invalid

        PERCENT_RE.matchEntire(cleaned)?.let { m ->
            val pct = m.groupValues[1].toDoubleOrNull() ?: return Result.Invalid
            val base = m.groupValues[2].toDoubleOrNull() ?: return Result.Invalid
            val ans = (pct / 100.0) * base
            val formatted = formatNumber(ans)
            return Result.Converted(
                value = ans,
                unit = "",
                expression = "${formatNumber(pct)}% of ${formatNumber(base)}",
                spoken = "${formatNumber(pct)}% of ${formatNumber(base)} is $formatted",
            )
        }

        val match = CONVERT_RE.matchEntire(cleaned) ?: return Result.Invalid
        val amount = match.groupValues[1].toDoubleOrNull() ?: return Result.Invalid
        val fromRaw = match.groupValues[2].trim().replace(Regex("\\s+"), " ")
        val toRaw = match.groupValues[3].trim().replace(Regex("\\s+"), " ")

        val fromTemp = parseTemp(fromRaw)
        val toTemp = parseTemp(toRaw)
        if (fromTemp != null && toTemp != null) {
            val celsius = when (fromTemp) {
                TempUnit.C -> amount
                TempUnit.F -> (amount - 32.0) * 5.0 / 9.0
                TempUnit.K -> amount - 273.15
            }
            val result = when (toTemp) {
                TempUnit.C -> celsius
                TempUnit.F -> celsius * 9.0 / 5.0 + 32.0
                TempUnit.K -> celsius + 273.15
            }
            val formatted = formatNumber(result)
            return Result.Converted(
                value = result,
                unit = toTemp.symbol,
                expression = "${formatNumber(amount)}${fromTemp.symbol} → ${toTemp.symbol}",
                spoken = "${formatNumber(amount)} ${fromTemp.label} is $formatted ${toTemp.label}",
            )
        }

        val fromUnit = LINEAR_UNITS[fromRaw.lowercase()] ?: return Result.Invalid
        val toUnit = LINEAR_UNITS[toRaw.lowercase()] ?: return Result.Invalid
        if (fromUnit.category != toUnit.category) return Result.Invalid

        val converted = amount * fromUnit.toBase / toUnit.toBase
        val formatted = formatNumber(converted)
        val fromWord = if (abs(amount - 1.0) < 1e-9) fromUnit.singular else fromUnit.plural
        val toWord = if (abs(converted - 1.0) < 1e-9) toUnit.singular else toUnit.plural
        return Result.Converted(
            value = converted,
            unit = toUnit.symbol,
            expression = "${formatNumber(amount)} ${fromUnit.symbol} → ${toUnit.symbol}",
            spoken = "${formatNumber(amount)} $fromWord is $formatted $toWord",
        )
    }

    internal fun formatNumber(n: Double): String {
        val rounded = n.roundToLong()
        if (abs(n - rounded.toDouble()) < 1e-6) return rounded.toString()
        val s = "%.2f".format(java.util.Locale.US, n)
        return s.trimEnd('0').trimEnd('.')
    }
}
