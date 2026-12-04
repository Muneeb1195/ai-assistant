package com.assistant.intent.routing

import com.assistant.common.Calculator
import com.assistant.common.DateMathCalculator
import com.assistant.common.NormalizedText
import com.assistant.common.UnitConverter
import com.assistant.model.Arg
import com.assistant.model.ToolId

// ---- alarms ----------------------------------------------------------

internal fun AssistantRules.alarmRules(): List<RoutingRule> = listOf(
    RoutingRule(
        id = "alarm/wake-up",
        regex = Regex("""^wake me(?: up)?\s+(?:at|for|in)\s+(.+)$"""),
        toolId = ToolId("time.alarm.set"),
        priority = 95,
        extract = { n, m -> alarmFrom(n, m, preferAm = true) },
    ),
    RoutingRule(
        id = "alarm/verb",
        regex = Regex("""^(?:set|create|make|add|start)\s+(?:an?\s+)?alarm\s+(?:for|at|to|in)\s+(.+)$"""),
        toolId = ToolId("time.alarm.set"),
        priority = 60,
        extract = { n, m -> alarmFrom(n, m, preferAm = false) },
    ),
    RoutingRule(
        id = "alarm/time-first",
        regex = Regex("""^(?:set|create|make|add)\s+(?:an?\s+)?(.+?)\s+alarm$"""),
        toolId = ToolId("time.alarm.set"),
        priority = 55,
        extract = { n, m -> alarmFrom(n, m, preferAm = false) },
    ),
    RoutingRule(
        id = "alarm/bare",
        regex = Regex("""^(?:set|create|make|add)\s+(?:an?\s+)?alarm$"""),
        toolId = ToolId("time.alarm.set"),
        priority = 31,
        extract = { _, _ -> incomplete(listOf("time")) },
    ),
    RoutingRule(
        id = "alarm/noun",
        regex = Regex("""^alarm\s+(?:for|at|in)\s+(.+)$"""),
        toolId = ToolId("time.alarm.set"),
        priority = 30,
        extract = { n, m -> alarmFrom(n, m, preferAm = false) },
    ),
)

/**
 * `19h45` reads as a wall clock, but DurationParser's compact form
 * (`1h30`) would happily eat it first and set the alarm 19h45 from now.
 * Alarms get the clock reading; timers (which never consult this helper)
 * keep the duration reading.
 */
private val COMPACT_CLOCK = Regex("""^\d{1,2}h\s*\d{2}$""")

private fun AssistantRules.alarmFrom(n: NormalizedText, m: MatchResult, preferAm: Boolean): RuleOutcome? {
    val g = m.groups[1] ?: return null
    val start = g.range.first
    val end = g.range.last + 1
    val tail = n.text.substring(start, end)

    // "set an alarm in ten minutes" is a relative alarm, not a clock time.
    val duration = if (COMPACT_CLOCK.matches(tail)) null else durations.parse(tail)
    duration?.let { d ->
            val args = mutableMapOf<String, Arg>(timeArg(relativeTime(d.millis)))
            labelIn(n, start + d.range.last + 1, end)?.let { args["label"] = it }
            return RuleOutcome.Filled(args, 0.9f)
        }

    val tm = times.parseMatch(tail, preferAm)
        ?: return incomplete(listOf("time"))

    val args = mutableMapOf<String, Arg>(timeArg(tm.point))
    labelIn(n, start + tm.range.last + 1, end)?.let { args["label"] = it }
    return RuleOutcome.Filled(args, 0.95f)
}

// ---- timers ----------------------------------------------------------

internal fun AssistantRules.timerRules(): List<RoutingRule> = listOf(
    RoutingRule(
        id = "timer/verb",
        regex = Regex("""^(?:set|create|make|start|put|begin)\s+(?:an?\s+)?timer\s+(?:for\s+)?(.+)$"""),
        toolId = ToolId("time.timer.set"),
        priority = 80,
        extract = { n, m -> timerFrom(n, m) },
    ),
    RoutingRule(
        id = "timer/duration-first",
        regex = Regex("""^(?:(?:set|create|make|start)\s+)?(?:an?\s+)?(\d+\s*(?:seconds?|secs?|minutes?|mins?|hours?|hrs?))\s+timer(?:\s+(?:for|called|named)\s+(.+))?$"""),
        toolId = ToolId("time.timer.set"),
        priority = 78,
        extract = { n, m ->
            val d = durations.parse(m.groupValues[1]) ?: return@RoutingRule null
            val args = mutableMapOf<String, Arg>("duration" to Arg.Duration(d.millis))
            n.slice(m, 2).takeIf { it.isNotBlank() }?.let { args["label"] = Arg.Text(it) }
            RuleOutcome.Filled(args, 0.95f)
        },
    ),
    RoutingRule(
        id = "timer/countdown",
        regex = Regex("""^count\s?down\s+(?:for\s+)?(.+)$"""),
        toolId = ToolId("time.timer.set"),
        priority = 70,
        extract = { n, m -> timerFrom(n, m) },
    ),
    RoutingRule(
        id = "timer/bare",
        regex = Regex("""^(?:set|create|make|start)\s+(?:an?\s+)?timer$"""),
        toolId = ToolId("time.timer.set"),
        priority = 41,
        extract = { _, _ -> incomplete(listOf("duration")) },
    ),
    RoutingRule(
        id = "timer/noun",
        regex = Regex("""^timer\s+(?:for\s+)?(.+)$"""),
        toolId = ToolId("time.timer.set"),
        priority = 40,
        extract = { n, m -> timerFrom(n, m) },
    ),
)

// ---- reminders & calendar --------------------------------------------

internal fun AssistantRules.reminderRules(): List<RoutingRule> = listOf(
    RoutingRule(
        id = "reminder/add-in",
        regex = Regex("""^remind\s+me\s+in\s+(.+?)\s+to\s+(.+)$"""),
        toolId = ToolId("time.reminder.add"),
        priority = 88,
        extract = { n, m ->
            val dur = durations.parse(m.groupValues[1]) ?: return@RoutingRule null
            val text = n.slice(m, 2)
            if (text.isBlank()) return@RoutingRule incomplete(listOf("text"))
            filled("text" to Arg.Text(text), timeArg(relativeTime(dur.millis)))
        },
    ),
    RoutingRule(
        id = "reminder/add-at",
        regex = Regex("""^(?:remind\s+me(?:\s+to)?|(?:add|set|create)\s+(?:a\s+)?reminder(?:\s+to|\s+for)?)\s+(.+?)\s+(?:at|for)\s+(.+)$"""),
        toolId = ToolId("time.reminder.add"),
        priority = 87,
        extract = { n, m ->
            val tm = times.parseMatch(m.groupValues[2], preferAm = false) ?: return@RoutingRule null
            val text = n.slice(m, 1)
            if (text.isBlank()) return@RoutingRule incomplete(listOf("text"))
            filled("text" to Arg.Text(text), timeArg(tm.point))
        },
    ),
    RoutingRule(
        id = "reminder/add-to",
        regex = Regex("""^(?:remind\s+me\s+to|(?:add|set|create)\s+(?:a\s+)?reminder(?:\s+to|\s+for)?)\s+(.+)$"""),
        toolId = ToolId("time.reminder.add"),
        priority = 86,
        extract = { n, m ->
            val text = n.slice(m, 1)
            if (text.isBlank()) incomplete(listOf("text"))
            else filled("text" to Arg.Text(text), confidence = 0.92f)
        },
    ),
    RoutingRule(
        id = "reminder/add-bare",
        regex = Regex("""^(?:add|set|create)\s+(?:a\s+)?reminder$"""),
        toolId = ToolId("time.reminder.add"),
        priority = 42,
        extract = { _, _ -> incomplete(listOf("text")) },
    ),
    RoutingRule(
        id = "reminder/list",
        regex = Regex("""^(?:(?:show|read|list|check|what\s+are)\s+(?:my\s+|all\s+)?reminders|my\s+reminders)$"""),
        toolId = ToolId("time.reminder.list"),
        priority = 43,
        extract = { _, _ -> noArgs(0.95f) },
    ),
)

internal fun AssistantRules.calendarRules(): List<RoutingRule> = listOf(
    RoutingRule(
        id = "calendar/add-at",
        regex = Regex("""^(?:add|create|schedule|put)\s+(?:an?\s+)?(?:calendar\s+)?(?:event|meeting|appointment)\s+(?:called\s+|named\s+|for\s+|titled\s+)?(.+?)\s+(?:at|for)\s+(.+)$"""),
        toolId = ToolId("calendar.add"),
        priority = 79,
        extract = { n, m ->
            val tm = times.parseMatch(m.groupValues[2], preferAm = false) ?: return@RoutingRule null
            val title = n.slice(m, 1)
            if (title.isBlank()) incomplete(listOf("title"))
            else filled("title" to Arg.Text(title), timeArg(tm.point))
        },
    ),
    RoutingRule(
        id = "calendar/add",
        regex = Regex("""^(?:add|create|schedule|put)\s+(?:an?\s+)?(?:calendar\s+)?(?:event|meeting|appointment)\s+(?:called\s+|named\s+|for\s+|titled\s+)?(.+)$"""),
        toolId = ToolId("calendar.add"),
        priority = 78,
        extract = { n, m ->
            val title = n.slice(m, 1)
            if (title.isBlank()) incomplete(listOf("title"))
            else filled("title" to Arg.Text(title), confidence = 0.9f)
        },
    ),
)

private fun AssistantRules.timerFrom(n: NormalizedText, m: MatchResult): RuleOutcome? {
    val g = m.groups[1] ?: return null
    val start = g.range.first
    val end = g.range.last + 1
    val d = durations.parse(n.text.substring(start, end))
        ?: return incomplete(listOf("duration"))

    val args = mutableMapOf<String, Arg>("duration" to Arg.Duration(d.millis))
    labelIn(n, start + d.range.last + 1, end)?.let { args["label"] = it }
    return RuleOutcome.Filled(args, 0.95f)
}

