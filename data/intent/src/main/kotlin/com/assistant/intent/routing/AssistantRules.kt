package com.assistant.intent.routing

import com.assistant.common.Calculator
import com.assistant.common.Clock
import com.assistant.common.NormalizedText
import com.assistant.common.UnitConverter
import com.assistant.intent.slots.DurationParser
import com.assistant.intent.slots.TimeParser
import com.assistant.model.Arg
import com.assistant.model.TimePoint
import com.assistant.model.ToolId

/**
 * Every deterministic Tier 0 rule in the assistant.
 *
 * Deliberately organised by *capability*, not by grammar school: each function
 * is one tool's worth of surface forms, so when "set alarm" gets a new
 * phrasing it's a one-line change with an obvious test to add next to it.
 *
 * Priorities matter and are the main source of subtle bugs. The rules of thumb
 * used below:
 *
 * - **More specific outranks more generic.** "start a timer for 5 minutes"
 *   must never reach the generic `app.open` rule, so timer beats open.
 * - **Channel qualifiers outrank generic verbs.** "on whatsapp" must beat a
 *   bare "message X", or every WhatsApp instruction goes out as an SMS.
 * - **Verbed forms outrank bare nouns.** "set an alarm for 7" beats "alarm at
 *   7", because the latter is the riskier guess.
 *
 * The one place this list is intentionally thin: labels and destination modes.
 * Both work, both are lossy, and both are cheaply improvable when the golden
 * suite shows a real phrasing failing.
 */
class AssistantRules(internal val clock: Clock = Clock.SYSTEM) {

    internal val times = TimeParser(clock)
    internal val durations = DurationParser()

    fun all(): List<RoutingRule> = buildList {
        addAll(alarmRules())         // "set an alarm for 7am"
        addAll(timerRules())         // "set a timer for 10 minutes"
        addAll(reminderRules())      // "remind me to buy milk at 6pm"
        addAll(calendarRules())      // "add a calendar event dentist at 3pm"
        addAll(messageRules())       // "text mom that dinner is ready"
        addAll(callRules())          // "call the dentist"
        addAll(navigationRules())    // "take me to the airport"
        addAll(mediaRules())         // "play some music" / next / previous
        addAll(deviceRules())        // flashlight / volume / brightness / settings
        addAll(connectivityRules())  // wifi / bluetooth / airplane / dnd
        addAll(cameraRules())        // open camera / selfie
        addAll(appRules())           // "open spotify" — generic, so lowest
        addAll(queryRules())         // time / date / weather / convert / calc / random / search
        addAll(screenRules())        // read notifications / summarise screen
    }

    // ---- helpers --------------------------------------------------------

    internal fun filled(vararg pairs: Pair<String, Arg>, confidence: Float = 0.95f) =
        RuleOutcome.Filled(mapOf(*pairs), confidence)

    internal fun noArgs(confidence: Float) = RuleOutcome.Filled(emptyMap(), confidence)

    internal fun incomplete(missing: List<String>, present: Map<String, Arg> = emptyMap()) =
        RuleOutcome.Incomplete(present, missing)

    internal fun onOff(on: Boolean, confidence: Float = 0.95f) =
        filled("enabled" to Arg.Bool(on), confidence = confidence)

    /**
     * Optional trailing "in <place>" (capture group 1): no place means
     * here-and-now, so the call carries no args at all — every pre-place
     * test keeps passing unchanged.
     */
    internal fun placeOrNothing(n: NormalizedText, m: MatchResult) =
        n.slice(m, 1).takeUnless { it.isBlank() }
            ?.let { filled("place" to Arg.Text(it)) }
            ?: noArgs(0.95f)

    /**
     * A sum is claimed only when it parses: anything else returns null and
     * the router moves on to the next rule, so the greedy what-is form can
     * never eat "what is the weather".
     */
    internal fun expressionOrNothing(n: NormalizedText, m: MatchResult): RuleOutcome? {
        val raw = n.slice(m, 1)
        if (raw.isBlank()) return null
        return when (Calculator.evaluate(raw)) {
            is Calculator.Result.Invalid -> null
            else -> filled("expression" to Arg.Text(raw))
        }
    }

    internal fun conversionOrNothing(n: NormalizedText, m: MatchResult): RuleOutcome? {
        val raw = n.slice(m, 1)
        if (raw.isBlank()) return null
        return when (UnitConverter.convert(raw)) {
            is UnitConverter.Result.Invalid -> null
            is UnitConverter.Result.Converted -> filled("expression" to Arg.Text(raw))
        }
    }

    internal fun volumeArg(direction: String) = filled("direction" to Arg.Text(direction))

    /** Slice a capture group out of the **original** text, dropping the
     *  normaliser's lower-casing so contact and app names survive. */
    internal fun NormalizedText.slice(m: MatchResult, group: Int): String {
        val g = m.groups[group] ?: return ""
        return original(g.range.first, g.range.last + 1).trim()
    }

    internal fun timeArg(t: TimePoint) = "time" to Arg.Time(t)

    // ---- label extraction -------------------------------------------------

    private val LABEL_JUNK = setOf(
        "for now", "from now", "from today", "please", "thanks", "now",
        "today", "tomorrow", "in the morning", "in the evening",
    )
    private val ARTICLE = Regex("""^(?:a|an|the)\s+""")

    /**
     * Whatever the user said after the time or duration is usually a label.
     * Only used to make alarms readable, so it stays deliberately lenient —
     * a slightly wrong label beats asking a follow-up question.
     *
     * Leaders are matched with a trailing space, not `startsWith`: a bare
     * prefix match strips the "to" out of "tomorrow" and hands back "morrow".
     */
    private val LABEL_LEADER = Regex("""^(?:labeled|labelled|called|named|for|to|as)\s+""")

    internal fun labelIn(n: NormalizedText, from: Int, to: Int): Arg.Text? {
        if (from >= to) return null
        var s = n.original(from, to).lowercase().trim()
        while (true) {
            val stripped = LABEL_LEADER.replace(s, "")
            if (stripped == s) break
            s = stripped.trim()
        }
        s = ARTICLE.replace(s, "").trim()
        if (s.isBlank() || s in LABEL_JUNK) return null
        return Arg.Text(s)
    }

    /** Lands a relative duration on an absolute wall-clock time. */
    internal fun relativeTime(millis: Long): TimePoint {
        val now = clock.now()
        val fire = now.plusSeconds(millis / 1000)
        val dayOffset = if (fire.toLocalDate() > now.toLocalDate()) 1 else 0
        return TimePoint(fire.hour, fire.minute, fire.second, dayOffset)
    }


    internal companion object {
        val MATH_WORD_RE = Regex(
            """\b(?:plus|minus|times|multiplied|divided|percent|sqrt|cbrt|square\s+root|cube\s+root|squared|cubed|power|sin|cos|tan|log|ln|factorial|mod|modulo|half\s+of|quarter\s+of|double|triple)\b""",
            RegexOption.IGNORE_CASE,
        )
    }
}
