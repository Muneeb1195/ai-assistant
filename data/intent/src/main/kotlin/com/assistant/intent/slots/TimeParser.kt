package com.assistant.intent.slots

import com.assistant.common.Clock
import com.assistant.common.NormalizedText
import com.assistant.model.TimePoint
import java.time.LocalTime

/**
 * A parsed wall-clock time plus where it was found.
 *
 * [range] is a span in the **normalised** text, so a rule can slice the
 * normalised utterance around the time and treat whatever's left as a label:
 * "set an alarm for 7am for the gym" must not store "for the gym" as the time.
 */
data class TimeMatch(
    val point: TimePoint,
    val range: IntRange,
)

/**
 * Parses spoken times of day.
 *
 * Deliberately **not** a NLP component: it's an ordered list of regexes, most
 * specific first. That's fast (microseconds), fully testable, and — crucially —
 * it means Tier 0 stays free of any model dependency, which is what lets the
 * app answer in milliseconds before a single .litertlm byte is downloaded.
 *
 * Ambiguity is resolved by a single rule: an unqualified "7" means the soonest
 * occurrence of 7 in the future, unless [preferAm] is set ("wake me up at
 * six" at 10 am should be tomorrow's 6 am, not tonight's 6 pm).
 */
class TimeParser(private val clock: Clock = Clock.SYSTEM) {

    fun parse(text: String, preferAm: Boolean = false): TimePoint? =
        parseMatch(text, preferAm)?.point

    fun parseMatch(text: String, preferAm: Boolean = false): TimeMatch? {
        if (text.isBlank()) return null

        // Normalise here rather than trusting the caller. The router hands us
        // an already-normalised substring, but tests (and any future caller)
        // pass raw speech text where "7:30" still has its colon — and
        // NormalizedText is exactly what turns that into the "7 30" these
        // patterns expect. Normalising is idempotent, so double-normalising
        // through the router costs nothing and changes no indices.
        val t = NormalizedText.of(text).text

        for ((regex, build) in patterns) {
            val match = regex.find(t) ?: continue
            val point = build(match, preferAm) ?: continue
            return TimeMatch(point, match.range)
        }
        return null
    }

    // ---- resolution ----------------------------------------------------

    /**
     * [pm] is the explicit am/pm reading, `null` when the utterance left it out.
     * [preferAm] only matters in that `null` case.
     */
    private fun resolve(hour12: Int, minute: Int, pm: Boolean?, preferAm: Boolean): TimePoint {
        require(hour12 in 1..12) { "not a 12-hour clock hour: $hour12" }

        // An explicit am/pm settles the reading but not the day: "set an alarm
        // for 7am" said at 10am means tomorrow, not a moment already gone.
        if (pm != null) return future(to24(hour12, pm), minute)

        if (preferAm) return future(to24(hour12, false), minute)

        val am = to24(hour12, false)
        val pmHour = to24(hour12, true)
        val later = listOf(am, pmHour).filter { isFutureToday(it, minute) }
        return if (later.isNotEmpty()) TimePoint(later.first(), minute)
        else TimePoint(minOf(am, pmHour), minute, dayOffset = 1)
    }

    /** A reading that is still ahead today, or tomorrow's equivalent. */
    private fun future(hour24: Int, minute: Int): TimePoint =
        if (isFutureToday(hour24, minute)) TimePoint(hour24, minute)
        else TimePoint(hour24, minute, dayOffset = 1)

    private fun isFutureToday(hour24: Int, minute: Int): Boolean =
        clock.now().toLocalTime() <= LocalTime.of(hour24, minute)

    private fun to24(hour12: Int, pm: Boolean): Int = when {
        hour12 == 12 && pm -> 12
        hour12 == 12 -> 0
        pm -> hour12 + 12
        else -> hour12
    }

    /**
     * Hours arrive as digits or words ("seven", "half past six"). The
     * indefinite articles are deliberately excluded: "an alarm" must not
     * become 1 o'clock.
     */
    private fun hourOf(raw: String): Int? {
        val digits = raw.toIntOrNull()
        if (digits != null) return digits.takeIf { it in 1..12 }
        val word = raw.trim().lowercase()
        if (word == "a" || word == "an") return null
        return NumberWords.int(word)?.takeIf { it in 1..12 }
    }

    private fun periodToPm(raw: String): Boolean? {
        val s = raw.replace(" ", "").lowercase()
        return when {
            s.isEmpty() -> null
            "morning" in s -> false
            "afternoon" in s || "evening" in s -> true
            s == "am" -> false
            s == "pm" -> true
            // Unknown marker. Returning null is safer than guessing pm: the
            // caller then falls back to "soonest future".
            else -> null
        }
    }

    // ---- pattern table ---------------------------------------------------
    //
    // Instance-level, not a companion: the extractors above take `clock`, and a
    // companion object has no access to instance state. One TimeParser per
    // resolver, so building this once per instance is free.

    private val hour = """(\d{1,2}|[a-z]+)"""

    private val noon = Regex("""\bnoon\b""")
    private val midnight = Regex("""\bmidnight\b""")
    private val halfPast = Regex("""half\s+past\s+$hour""")
    private val quarterPast = Regex("""(?:quarter|15)\s+past\s+$hour""")
    private val quarterTo = Regex("""(?:quarter|15)\s+to\s+$hour""")

    // "a m"/"p m" survives normalisation from "a.m." because the dots are
    // dropped as separators, leaving a gap between the letters.
    private val ampmToken = """a\s*m|p\s*m|am|pm"""

    // NormalizedText drops punctuation, so "7:30" arrives here as "7 30" —
    // the colon never survives. These patterns therefore separate the hour and
    // minute with whitespace, which is what the normalised text actually
    // contains. Writing them with a literal ':' would silently never match.
    private val hmsAmpm = Regex("""(\d{1,2})\s+(\d{2})(?:\s*(\d{2}))?\s*($ampmToken)""")

    // Plain "14 30" / "7 30" / "6 30 in the morning". Must come after the
    // am/pm form, otherwise the marker is silently dropped and 7:30 becomes
    // 7:30am.
    private val hms =
        Regex("""(\d{1,2})\s+(\d{2})(?:\s*(\d{2}))?(?:\s+(in\s+the\s+(?:morning|afternoon|evening)))?$""")

    private val hAmpm = Regex("""(\d{1,2})\s*($ampmToken)""")
    private val oclock = Regex("""$hour\s*o['\s]?clock(?:\s+in\s+the\s+(morning|afternoon|evening))?""")
    private val hPeriod = Regex("""$hour\s+in\s+the\s+(morning|afternoon|evening)""")
    private val compact24 = Regex("""(\d{1,2})h(?:\s*(\d{2}))?""")
    private val bareHour = Regex("""\b$hour\b""")

    private val patterns: List<Pair<Regex, (MatchResult, Boolean) -> TimePoint?>> = listOf(
        // Noon and midnight go through `future` like everything else: "midnight"
        // said at 10am is tomorrow's midnight, not one that already happened.
        noon to { _, _ -> future(12, 0) },
        midnight to { _, _ -> future(0, 0) },

        halfPast to { m, preferAm ->
            hourOf(m.groupValues[1])?.let { resolve(it, 30, null, preferAm) }
        },
        quarterPast to { m, preferAm ->
            hourOf(m.groupValues[1])?.let { resolve(it, 15, null, preferAm) }
        },
        quarterTo to { m, preferAm ->
            hourOf(m.groupValues[1])?.let { h ->
                // "quarter to one" is 12:45, not 00:45
                val shifted = if (h == 1) 12 else h - 1
                resolve(shifted, 45, null, preferAm)
            }
        },

        hmsAmpm to { m, _ ->
            parseColon(m.groupValues[1], m.groupValues[2], periodToPm(m.groupValues[4]), preferAm = false)
        },
        hms to { m, preferAm ->
            parseColon(
                m.groupValues[1],
                m.groupValues[2],
                periodToPm(m.groupValues.getOrElse(4) { "" }),
                preferAm,
            )
        },
        hAmpm to { m, _ ->
            hourOf(m.groupValues[1])?.let {
                resolve(it, 0, periodToPm(m.groupValues[2]), preferAm = false)
            }
        },
        oclock to { m, preferAm ->
            hourOf(m.groupValues[1])?.let { h ->
                resolve(h, 0, periodToPm(m.groupValues[2]), preferAm)
            }
        },
        hPeriod to { m, preferAm ->
            hourOf(m.groupValues[1])?.let { resolve(it, 0, periodToPm(m.groupValues[2]), preferAm) }
        },
        compact24 to { m, _ ->
            future24(m.groupValues[1], m.groupValues[2])
        },
        bareHour to { m, preferAm ->
            hourOf(m.groupValues[1])?.let { resolve(it, 0, null, preferAm) }
        },
    )

    /**
     * Shared "h:mm" handling. Hours past 12 are already 24-hour readings and
     * need no am/pm; the 1–12 range stays ambiguous.
     */
    private fun parseColon(rawHour: String, rawMinute: String, pm: Boolean?, preferAm: Boolean): TimePoint? {
        val hour = rawHour.toIntOrNull() ?: return null
        val minute = rawMinute.toIntOrNull() ?: 0
        return when {
            hour in 13..23 -> future(hour, minute)
            hour in 1..12 -> resolve(hour, minute, pm, preferAm)
            else -> null
        }
    }

    private fun future24(rawHour: String, rawMinute: String): TimePoint? {
        val hour = rawHour.toIntOrNull() ?: return null
        val minute = rawMinute.toIntOrNull() ?: 0
        return if (hour in 0..23) future(hour, minute) else null
    }
}
