package com.assistant.common

import java.time.LocalDate
import java.time.Month
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

/**
 * Pure-JVM deterministic date arithmetic for Tier 0:
 * - "how many days until December 25" / "how many days until New Year"
 * - "what date is 10 days from now" / "what day was 3 weeks ago"
 * - "how many days between May 1 and June 15"
 */
object DateMathCalculator {

    sealed interface Result {
        data class Answer(val spoken: String) : Result
        data object Invalid : Result
    }

    fun evaluate(raw: String, today: LocalDate): Result {
        val text = raw.lowercase(Locale.US).trim().trimEnd('?', '!', '.')
        if (text.isEmpty()) return Result.Invalid

        DAYS_UNTIL_RE.matchEntire(text)?.let { m ->
            val targetRaw = m.groupValues[1].trim()
            val target = resolveFutureDate(targetRaw, today) ?: return Result.Invalid
            val days = ChronoUnit.DAYS.between(today, target)
            val label = formatDate(target)
            val spoken = when (days) {
                0L -> "That's today ($label)"
                1L -> "1 day until $label"
                else -> "$days days until $label"
            }
            return Result.Answer(spoken)
        }

        OFFSET_RE.matchEntire(text)?.let { m ->
            val amount = m.groupValues[1].toLongOrNull() ?: return Result.Invalid
            val unit = m.groupValues[2].lowercase(Locale.US)
            val dir = m.groupValues[3].lowercase(Locale.US)
            val sign = if (dir == "ago") -1L else 1L
            val target = when {
                unit.startsWith("day") -> today.plusDays(sign * amount)
                unit.startsWith("week") -> today.plusWeeks(sign * amount)
                unit.startsWith("month") -> today.plusMonths(sign * amount)
                unit.startsWith("year") -> today.plusYears(sign * amount)
                else -> return Result.Invalid
            }
            val verb = if (sign < 0) "was" else "is"
            return Result.Answer("That $verb ${formatDate(target)}")
        }

        BETWEEN_RE.matchEntire(text)?.let { m ->
            val d1 = parseMonthDay(m.groupValues[1], today.year) ?: return Result.Invalid
            val d2 = parseMonthDay(m.groupValues[2], d1.year) ?: return Result.Invalid
            val days = kotlin.math.abs(ChronoUnit.DAYS.between(d1, d2))
            return Result.Answer("$days days between ${formatDate(d1)} and ${formatDate(d2)}")
        }

        return Result.Invalid
    }

    private fun resolveFutureDate(raw: String, today: LocalDate): LocalDate? {
        when (raw) {
            "christmas", "xmas" -> return nextOccurrence(Month.DECEMBER, 25, today)
            "new year", "new years", "new year's", "new years day", "new year's day" ->
                return nextOccurrence(Month.JANUARY, 1, today)
            "new years eve", "new year's eve" -> return nextOccurrence(Month.DECEMBER, 31, today)
            "halloween" -> return nextOccurrence(Month.OCTOBER, 31, today)
            "valentine", "valentines", "valentine's day", "valentines day" ->
                return nextOccurrence(Month.FEBRUARY, 14, today)
        }
        val parsed = parseMonthDay(raw, today.year) ?: return null
        return if (parsed.isBefore(today)) parsed.plusYears(1) else parsed
    }

    private fun nextOccurrence(month: Month, day: Int, today: LocalDate): LocalDate {
        val candidate = LocalDate.of(today.year, month, day)
        return if (candidate.isBefore(today)) candidate.plusYears(1) else candidate
    }

    private fun parseMonthDay(raw: String, defaultYear: Int): LocalDate? {
        val cleaned = raw.trim()
            .replace(Regex("""(\d+)(?:st|nd|rd|th)\b"""), "$1")
            .replace(",", " ")
            .replace(Regex("""\s+"""), " ")
        val parts = cleaned.split(' ')
        if (parts.size < 2) return null

        val monthFirst = MONTHS[parts[0]]
        if (monthFirst != null) {
            val day = parts[1].toIntOrNull() ?: return null
            val year = parts.getOrNull(2)?.toIntOrNull() ?: defaultYear
            return runCatching { LocalDate.of(year, monthFirst, day) }.getOrNull()
        }
        val dayFirst = parts[0].toIntOrNull()
        val monthSecond = MONTHS[parts[1]]
        if (dayFirst != null && monthSecond != null) {
            val year = parts.getOrNull(2)?.toIntOrNull() ?: defaultYear
            return runCatching { LocalDate.of(year, monthSecond, dayFirst) }.getOrNull()
        }
        return null
    }

    private fun formatDate(d: LocalDate): String {
        val dow = d.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.US)
        val mon = d.month.getDisplayName(TextStyle.FULL, Locale.US)
        return "$dow, $mon ${d.dayOfMonth}, ${d.year}"
    }

    private val DAYS_UNTIL_RE = Regex(
        """^(?:how\s+many\s+days\s+(?:until|till|to|left\s+until)\s+|days\s+(?:until|till|to)\s+)(.+)$""",
    )
    private val OFFSET_RE = Regex(
        """^(?:what\s+(?:date|day)\s+(?:is|will\s+it\s+be|was(?:\s+it)?)\s+)?(\d+)\s+(days?|weeks?|months?|years?)\s+(from\s+now|from\s+today|later|ago)$""",
    )
    private val BETWEEN_RE = Regex(
        """^(?:how\s+many\s+)?days\s+between\s+(.+?)\s+and\s+(.+)$""",
    )

    private val MONTHS = mapOf(
        "jan" to Month.JANUARY, "january" to Month.JANUARY,
        "feb" to Month.FEBRUARY, "february" to Month.FEBRUARY,
        "mar" to Month.MARCH, "march" to Month.MARCH,
        "apr" to Month.APRIL, "april" to Month.APRIL,
        "may" to Month.MAY,
        "jun" to Month.JUNE, "june" to Month.JUNE,
        "jul" to Month.JULY, "july" to Month.JULY,
        "aug" to Month.AUGUST, "august" to Month.AUGUST,
        "sep" to Month.SEPTEMBER, "sept" to Month.SEPTEMBER, "september" to Month.SEPTEMBER,
        "oct" to Month.OCTOBER, "october" to Month.OCTOBER,
        "nov" to Month.NOVEMBER, "november" to Month.NOVEMBER,
        "dec" to Month.DECEMBER, "december" to Month.DECEMBER,
    )
}
