package com.assistant.intent.slots

import kotlin.math.roundToLong

/** A parsed duration plus where it was found, in normalised-text coordinates. */
data class DurationMatch(
    val millis: Long,
    val range: IntRange,
)

/**
 * Parses spoken durations, including compound ones.
 *
 * Compounds matter more than they look: "one hour thirty minutes" and "1h30m"
 * are both things people say, and both total 90 minutes. The parser scans an
 * ordered list of accumulators, advancing a cursor past each one so durations
 * chain rather than overwrite.
 */
class DurationParser {

    fun parse(text: String): DurationMatch? {
        if (text.isBlank()) return null
        val t = text.lowercase()

        var total = 0L
        var found = false
        var firstStart = -1
        var lastEnd = -1
        var cursor = 0

        scan@ while (cursor <= t.length) {
            for ((regex, build) in accumulators) {
                val match = regex.find(t, cursor) ?: continue
                val millis = build(match) ?: continue
                if (!found) {
                    firstStart = match.range.first
                    found = true
                }
                lastEnd = match.range.last + 1
                total += millis
                cursor = lastEnd
                continue@scan
            }
            break
        }

        if (!found) return null
        // Exclusive-end convention, matching TimeMatch: range.last is the final
        // consumed character, so callers use range.last + 1 to find the tail.
        return DurationMatch(total, firstStart until lastEnd)
    }

    private fun unitMillis(raw: String): Double? = when {
        raw.startsWith("sec") -> 1_000.0
        raw.startsWith("min") -> 60_000.0
        raw.startsWith("hour") || raw.startsWith("hr") -> 3_600_000.0
        raw.startsWith("day") -> 86_400_000.0
        raw.startsWith("week") -> 604_800_000.0
        else -> null
    }

    private fun numberOrWord(raw: String): Double? =
        raw.toDoubleOrNull() ?: NumberWords.double(raw)

    private fun compactMillis(m: MatchResult): Long? {
        val hours = m.groupValues[1].toLongOrNull() ?: return null
        val minutes = m.groupValues[2].toLongOrNull() ?: 0L
        return hours * 3_600_000L + minutes * 60_000L
    }

    private fun andAHalfMillis(m: MatchResult): Long? {
        val count = numberOrWord(m.groupValues[1]) ?: return null
        val unit = unitMillis(m.groupValues[2]) ?: return null
        return (count * 1.5 * unit).roundToLong()
    }

    private fun halfRoundMillis(m: MatchResult): Long? {
        val unit = unitMillis(m.groupValues[1]) ?: return null
        return (unit / 2.0).roundToLong()
    }

    private fun numUnitMillis(m: MatchResult): Long? {
        val count = numberOrWord(m.groupValues[1]) ?: return null
        val unit = unitMillis(m.groupValues[2]) ?: return null
        return (count * unit).roundToLong()
    }

    // ---- accumulator table ------------------------------------------------
    //
    // Instance-level, not a companion: the millis builders are instance
    // methods, and a companion object cannot see instance state.

    private val unit = """seconds?|secs?|minutes?|mins?|hours?|hrs?|days?|weeks?"""

    /** "1h30m", "2h". Tried first so the digits don't leak into NUM_UNIT. */
    private val compact = Regex("""(\d{1,2})\s*h(?:\s*(\d{1,2})\s*m(?:in)?\b)?""")

    /** "an hour and a half", "two hours and a half". */
    private val andAHalf = Regex("""(\d+(?:\.\d+)?|[a-z]+)\s+($unit)\s+and\s+a\s+half""")

    /** "half an hour", "half the day", "half hour". */
    private val halfRound = Regex("""half\s+(?:an?\s+|the\s+)?($unit)""")

    /** "10 minutes", "a minute", "twenty seconds". */
    private val numUnit = Regex("""(\d+(?:\.\d+)?|[a-z]+)\s+($unit)""")

    private val accumulators = listOf<Pair<Regex, (MatchResult) -> Long?>>(
        compact to { compactMillis(it) },
        andAHalf to { andAHalfMillis(it) },
        halfRound to { halfRoundMillis(it) },
        numUnit to { numUnitMillis(it) },
    )
}
