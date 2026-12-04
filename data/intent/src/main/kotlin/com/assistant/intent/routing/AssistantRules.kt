package com.assistant.intent.routing

import com.assistant.common.Calculator
import com.assistant.common.Clock
import com.assistant.common.NormalizedText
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
class AssistantRules(private val clock: Clock = Clock.SYSTEM) {

    private val times = TimeParser(clock)
    private val durations = DurationParser()

    fun all(): List<RoutingRule> = buildList {
        addAll(alarmRules())         // "set an alarm for 7am"
        addAll(timerRules())         // "set a timer for 10 minutes"
        addAll(messageRules())       // "text mom that dinner is ready"
        addAll(callRules())          // "call the dentist"
        addAll(navigationRules())    // "take me to the airport"
        addAll(mediaRules())         // "play some music"
        addAll(deviceRules())        // flashlight / volume / brightness
        addAll(connectivityRules())  // wifi / bluetooth / airplane / dnd
        addAll(appRules())           // "open spotify" — generic, so lowest
        addAll(queryRules())         // "whats the time"
        addAll(screenRules())        // read notifications / summarise screen
    }

    // ---- helpers --------------------------------------------------------

    private fun filled(vararg pairs: Pair<String, Arg>, confidence: Float = 0.95f) =
        RuleOutcome.Filled(mapOf(*pairs), confidence)

    private fun noArgs(confidence: Float) = RuleOutcome.Filled(emptyMap(), confidence)

    private fun incomplete(missing: List<String>, present: Map<String, Arg> = emptyMap()) =
        RuleOutcome.Incomplete(present, missing)

    private fun onOff(on: Boolean, confidence: Float = 0.95f) =
        filled("enabled" to Arg.Bool(on), confidence = confidence)

    /**
     * Optional trailing "in <place>" (capture group 1): no place means
     * here-and-now, so the call carries no args at all — every pre-place
     * test keeps passing unchanged.
     */
    private fun placeOrNothing(n: NormalizedText, m: MatchResult) =
        n.slice(m, 1).takeUnless { it.isBlank() }
            ?.let { filled("place" to Arg.Text(it)) }
            ?: noArgs(0.95f)

    /**
     * A sum is claimed only when it parses: anything else returns null and
     * the router moves on to the next rule, so the greedy what-is form can
     * never eat "what is the weather".
     */
    private fun expressionOrNothing(n: NormalizedText, m: MatchResult): RuleOutcome? {
        val raw = n.slice(m, 1)
        if (raw.isBlank()) return null
        return when (Calculator.evaluate(raw)) {
            is Calculator.Result.Invalid -> null
            else -> filled("expression" to Arg.Text(raw))
        }
    }

    private fun volumeArg(direction: String) = filled("direction" to Arg.Text(direction))

    /** Slice a capture group out of the **original** text, dropping the
     *  normaliser's lower-casing so contact and app names survive. */
    private fun NormalizedText.slice(m: MatchResult, group: Int): String {
        val g = m.groups[group] ?: return ""
        return original(g.range.first, g.range.last + 1).trim()
    }

    private fun timeArg(t: TimePoint) = "time" to Arg.Time(t)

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

    private fun labelIn(n: NormalizedText, from: Int, to: Int): Arg.Text? {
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
    private fun relativeTime(millis: Long): TimePoint {
        val now = clock.now()
        val fire = now.plusSeconds(millis / 1000)
        val dayOffset = if (fire.toLocalDate() > now.toLocalDate()) 1 else 0
        return TimePoint(fire.hour, fire.minute, fire.second, dayOffset)
    }

    // ---- alarms ----------------------------------------------------------

    private fun alarmRules(): List<RoutingRule> = listOf(
        RoutingRule(
            id = "alarm/wake-up",
            regex = Regex("""^wake me up\s+(?:at|for|in)\s+(.+)$"""),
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

    private fun alarmFrom(n: NormalizedText, m: MatchResult, preferAm: Boolean): RuleOutcome? {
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

    private fun timerRules(): List<RoutingRule> = listOf(
        RoutingRule(
            id = "timer/verb",
            regex = Regex("""^(?:set|create|make|start|put|begin)\s+(?:an?\s+)?timer\s+(?:for\s+)?(.+)$"""),
            toolId = ToolId("time.timer.set"),
            priority = 80,
            extract = { n, m -> timerFrom(n, m) },
        ),
        RoutingRule(
            id = "timer/countdown",
            regex = Regex("""^count\s?down\s+(?:for\s+)?(.+)$"""),
            toolId = ToolId("time.timer.set"),
            priority = 70,
            extract = { n, m -> timerFrom(n, m) },
        ),
        RoutingRule(
            id = "timer/noun",
            regex = Regex("""^timer\s+(?:for\s+)?(.+)$"""),
            toolId = ToolId("time.timer.set"),
            priority = 40,
            extract = { n, m -> timerFrom(n, m) },
        ),
    )

    private fun timerFrom(n: NormalizedText, m: MatchResult): RuleOutcome? {
        val g = m.groups[1] ?: return null
        val start = g.range.first
        val end = g.range.last + 1
        val d = durations.parse(n.text.substring(start, end))
            ?: return incomplete(listOf("duration"))

        val args = mutableMapOf<String, Arg>("duration" to Arg.Duration(d.millis))
        labelIn(n, start + d.range.last + 1, end)?.let { args["label"] = it }
        return RuleOutcome.Filled(args, 0.95f)
    }

    // ---- messages --------------------------------------------------------

    // WhatsApp first: "message X on whatsapp ..." must not fall through to the
    // generic SMS verb and send a real text.
    private fun messageRules(): List<RoutingRule> = listOf(
        RoutingRule(
            id = "message/whatsapp-on",
            regex = Regex("""^(?:message|text|send)\s+(.+?)\s+on\s+whatsapp\s+(?:that|saying)?\s*(.+)$"""),
            toolId = ToolId("message.whatsapp"),
            priority = 93,
            extract = { n, m -> messageFrom(n, m) },
        ),
        RoutingRule(
            id = "message/whatsapp-send",
            regex = Regex("""^send\s+(?:a\s+)?(?:whatsapp|wa)\s+(?:message\s+)?(?:to\s+)?(.+?)\s+(?:that|saying|to say)\s+(.+)$"""),
            toolId = ToolId("message.whatsapp"),
            priority = 92,
            extract = { n, m -> messageFrom(n, m) },
        ),
        RoutingRule(
            id = "message/whatsapp-direct",
            regex = Regex("""^whatsapp\s+(.+?)\s+(?:that|saying|to say)\s+(.+)$"""),
            toolId = ToolId("message.whatsapp"),
            priority = 91,
            extract = { n, m -> messageFrom(n, m) },
        ),
        RoutingRule(
            id = "message/whatsapp-indirect",
            regex = Regex("""^send\s+(.+?)\s+(?:a\s+)?(?:whatsapp|wa)\s+(?:message\s+)?(?:that|saying)\s+(.+)$"""),
            toolId = ToolId("message.whatsapp"),
            priority = 90,
            extract = { n, m -> messageFrom(n, m) },
        ),

        RoutingRule(
            id = "message/sms-send",
            regex = Regex("""^(?:send|shoot)\s+(?:a\s+)?(?:text|sms|message)\s+to\s+(.+?)\s+(?:that|saying|to say)\s+(.+)$"""),
            toolId = ToolId("message.sms"),
            priority = 85,
            extract = { n, m -> messageFrom(n, m) },
        ),
        RoutingRule(
            id = "message/text-that",
            regex = Regex("""^text\s+(.+?)\s+(?:that|saying|to say)\s+(.+)$"""),
            toolId = ToolId("message.sms"),
            priority = 84,
            extract = { n, m -> messageFrom(n, m) },
        ),
        RoutingRule(
            id = "message/tell-that",
            regex = Regex("""^tell\s+(.+?)\s+(?:that|saying)\s+(.+)$"""),
            toolId = ToolId("message.sms"),
            priority = 83,
            extract = { n, m -> messageFrom(n, m) },
        ),
        RoutingRule(
            id = "message/text-short",
            regex = Regex("""^text\s+(\S+)\s+(.+)$"""),
            toolId = ToolId("message.sms"),
            priority = 81,
            extract = { n, m -> messageFrom(n, m) },
        ),
        // Generic "message X that Y" sits below every WhatsApp variant.
        RoutingRule(
            id = "message/bare-that",
            regex = Regex("""^message\s+(.+?)\s+(?:that|saying|to say)\s+(.+)$"""),
            toolId = ToolId("message.sms"),
            priority = 50,
            extract = { n, m -> messageFrom(n, m) },
        ),

        // Recipient with no body — ask, never guess.
        RoutingRule(
            id = "message/whatsapp-recipient-only",
            regex = Regex("""^(?:send\s+(?:a\s+)?(?:whatsapp|wa)\s+(?:message\s+)?(?:to\s+)?|whatsapp\s+)(\S+)$"""),
            toolId = ToolId("message.whatsapp"),
            priority = 45,
            extract = { n, m -> messageRecipientOnly(n, m) },
        ),
        RoutingRule(
            id = "message/recipient-only",
            regex = Regex("""^(?:text|message)\s+(\S+)$"""),
            toolId = ToolId("message.sms"),
            priority = 44,
            extract = { n, m -> messageRecipientOnly(n, m) },
        ),
    )

    private fun messageFrom(n: NormalizedText, m: MatchResult): RuleOutcome {
        val recipient = n.slice(m, 1)
        val body = n.slice(m, 2)
        val missing = listOfNotNull(
            "recipient".takeIf { recipient.isBlank() },
            "body".takeIf { body.isBlank() },
        )
        if (missing.isNotEmpty()) return RuleOutcome.Incomplete(emptyMap(), missing)

        return RuleOutcome.Filled(
            mapOf(
                "recipient" to Arg.Text(recipient),
                "body" to Arg.Text(body),
            ),
            0.93f,
        )
    }

    private fun messageRecipientOnly(n: NormalizedText, m: MatchResult): RuleOutcome {
        val recipient = n.slice(m, 1)
        return if (recipient.isBlank()) {
            incomplete(listOf("recipient", "body"))
        } else {
            RuleOutcome.Incomplete(mapOf("recipient" to Arg.Text(recipient)), listOf("body"))
        }
    }

    // ---- calls -----------------------------------------------------------

    private fun callRules(): List<RoutingRule> = listOf(
        RoutingRule(
            id = "call/give",
            regex = Regex("""^give\s+(.+?)\s+a\s+(?:call|ring|phone call)$"""),
            toolId = ToolId("call.dial"),
            priority = 78,
            extract = { n, m -> filled("recipient" to Arg.Text(n.slice(m, 1))) },
        ),
        RoutingRule(
            id = "call/make",
            regex = Regex("""^make\s+(?:a\s+)?(?:phone\s+)?call\s+to\s+(.+)$"""),
            toolId = ToolId("call.dial"),
            priority = 76,
            extract = { n, m -> filled("recipient" to Arg.Text(n.slice(m, 1))) },
        ),
        RoutingRule(
            id = "call/verb",
            regex = Regex("""^(?:call|dial|phone|ring)\s+(.+)$"""),
            toolId = ToolId("call.dial"),
            priority = 75,
            extract = { n, m -> filled("recipient" to Arg.Text(n.slice(m, 1))) },
        ),
    )

    // ---- navigation ------------------------------------------------------

    private val navSuffixes = mapOf(
        "on foot" to "walking", "by walking" to "walking", "by foot" to "walking",
        "on a bike" to "cycling", "by bike" to "cycling", "by cycling" to "cycling",
        "by transit" to "transit", "by bus" to "transit", "by train" to "transit",
    )

    private fun navigationRules(): List<RoutingRule> = listOf(
        RoutingRule(
            id = "nav/saved",
            regex = Regex("""^(?:go\s+to|navigate\s+to|drive\s+to|take\s+me\s+to|take\s+me|head\s+to)\s+(home|work)$"""),
            toolId = ToolId("navigation.start"),
            priority = 74,
            extract = { n, m -> filled("destination" to Arg.Text(n.slice(m, 1))) },
        ),
        RoutingRule(
            id = "nav/take-me",
            regex = Regex("""^take\s+me\s+to\s+(.+)$"""),
            toolId = ToolId("navigation.start"),
            priority = 73,
            extract = { n, m -> navFrom(n, m) },
        ),
        RoutingRule(
            id = "nav/navigate-to",
            regex = Regex("""^(?:navigate|directions?)\s+(?:to|me to|for)\s+(.+)$"""),
            toolId = ToolId("navigation.start"),
            priority = 72,
            extract = { n, m -> navFrom(n, m) },
        ),
    )

    private fun navFrom(n: NormalizedText, m: MatchResult): RuleOutcome {
        var destination = n.slice(m, 1)
        var mode: String? = null
        for ((suffix, value) in navSuffixes) {
            if (destination.endsWith(suffix)) {
                mode = value
                destination = destination.removeSuffix(suffix).trim()
                break
            }
        }
        val args = mutableMapOf<String, Arg>("destination" to Arg.Text(destination))
        mode?.let { args["mode"] = Arg.Text(it) }
        return RuleOutcome.Filled(args, 0.93f)
    }

    // ---- media -----------------------------------------------------------

    private val APP_SUFFIX = Regex("""(?:on|in|with|using)\s+(\S+)$""")

    private fun mediaRules(): List<RoutingRule> = listOf(
        RoutingRule(
            id = "media/pause",
            regex = Regex("""^(?:pause|stop)\s+(?:the\s+)?(?:music|song|video|playback|audio|it)$"""),
            toolId = ToolId("media.pause"),
            priority = 68,
            extract = { _, _ -> noArgs(0.95f) },
        ),
        RoutingRule(
            id = "media/resume",
            regex = Regex("""^resume(?:\s+(?:the\s+)?(?:music|playback))?$"""),
            toolId = ToolId("media.play"),
            priority = 67,
            extract = { _, _ -> noArgs(0.9f) },
        ),
        RoutingRule(
            id = "media/play-something",
            regex = Regex("""^(?:play|put\s+on)\s+(?:some\s+)?(?:music|something|anything|it|a\s+song)$"""),
            toolId = ToolId("media.play"),
            priority = 66,
            extract = { _, _ -> noArgs(0.9f) },
        ),
        RoutingRule(
            id = "media/play-verb",
            regex = Regex("""^(?:play|put\s+on|listen\s+to)\s+(.+)$"""),
            toolId = ToolId("media.play"),
            priority = 64,
            extract = { n, m ->
                var query = n.slice(m, 1)
                val args = mutableMapOf<String, Arg>()

                APP_SUFFIX.find(query)?.let { appMatch ->
                    args["app"] = Arg.Text(appMatch.groupValues[1])
                    query = query.substring(0, appMatch.range.first).trim()
                }

                if (query.isNotBlank()) args["query"] = Arg.Text(query)
                RuleOutcome.Filled(args, 0.9f)
            },
        ),
        RoutingRule(
            id = "media/pause-bare",
            regex = Regex("""^(?:pause|stop|halt)$"""),
            toolId = ToolId("media.pause"),
            priority = 12,
            extract = { _, _ -> noArgs(0.75f) },
        ),
    )

    // ---- device ----------------------------------------------------------

    private fun deviceRules(): List<RoutingRule> = listOf(
        RoutingRule(
            id = "device/volume-noun-first",
            regex = Regex("""^(?:volume|sound)\s+(up|down)$"""),
            toolId = ToolId("device.volume"),
            priority = 60,
            extract = { _, m -> volumeArg(m.groupValues[1]) },
        ),
        RoutingRule(
            id = "device/brightness-set",
            regex = Regex("""^(?:set\s+|put\s+|make\s+)?(?:the\s+)?brightness\s+(?:to\s+)?(\d{1,3})\s*(?:%|percent)?$"""),
            toolId = ToolId("device.brightness"),
            priority = 61,
            extract = { _, m ->
                val pct = (m.groupValues[1].toDoubleOrNull() ?: 50.0).coerceIn(0.0, 100.0)
                filled("percent" to Arg.Num(pct))
            },
        ),
        RoutingRule(
            id = "device/brightness-noun-first",
            regex = Regex("""^brightness\s+(up|down|brighter|dimmer|darker)$"""),
            toolId = ToolId("device.brightness"),
            priority = 59,
            extract = { _, m ->
                val d = m.groupValues[1]
                filled(
                    "direction" to Arg.Text(
                        when (d) {
                            "up", "brighter" -> "up"
                            else -> "down"
                        },
                    ),
                )
            },
        ),
        RoutingRule(
            id = "device/volume-turn",
            regex = Regex("""^turn\s+(up|down)\s+(?:the\s+)?volume$"""),
            toolId = ToolId("device.volume"),
            priority = 59,
            extract = { _, m -> volumeArg(m.groupValues[1]) },
        ),
        RoutingRule(
            id = "device/volume-the",
            regex = Regex("""^(?:turn\s+)?(?:the\s+)?volume\s+(up|down)$"""),
            toolId = ToolId("device.volume"),
            priority = 58,
            extract = { _, m -> volumeArg(m.groupValues[1]) },
        ),
        RoutingRule(
            id = "device/torch-turn",
            regex = Regex("""^(?:turn|switch|put)\s+(on|off)\s+(?:the\s+)?(?:flashlight|torch|light)$"""),
            toolId = ToolId("device.flashlight"),
            priority = 58,
            extract = { _, m -> onOff(m.groupValues[1] == "on") },
        ),
        RoutingRule(
            id = "device/mute",
            regex = Regex("""^(mute|unmute|silence)$"""),
            toolId = ToolId("device.volume"),
            priority = 55,
            extract = { _, m -> volumeArg(if (m.groupValues[1] == "unmute") "up" else "mute") },
        ),
        RoutingRule(
            id = "device/louder",
            regex = Regex("""^(?:make\s+it\s+)?(louder|quieter)$"""),
            toolId = ToolId("device.volume"),
            priority = 54,
            extract = { _, m -> volumeArg(if (m.groupValues[1] == "louder") "up" else "down") },
        ),
        RoutingRule(
            id = "device/torch-noun-first",
            regex = Regex("""^(?:flashlight|torch|light)\s+(on|off)$"""),
            toolId = ToolId("device.flashlight"),
            priority = 57,
            extract = { _, m -> onOff(m.groupValues[1] == "on") },
        ),
        RoutingRule(
            id = "device/torch-enable",
            regex = Regex("""^((?:enable|disable))\s+(?:the\s+)?(?:flashlight|torch|light)$"""),
            toolId = ToolId("device.flashlight"),
            priority = 56,
            extract = { _, m -> onOff(m.groupValues[1] == "enable") },
        ),
        RoutingRule(
            id = "device/brightness-up",
            regex = Regex("""^make\s+it\s+(brighter|dimmer|darker)$"""),
            toolId = ToolId("device.brightness"),
            priority = 53,
            extract = { _, m ->
                filled("direction" to Arg.Text(if (m.groupValues[1] == "brighter") "up" else "down"))
            },
        ),
        RoutingRule(
            id = "device/dim-screen",
            regex = Regex("""^dim\s+(?:the\s+)?(?:screen|display)$"""),
            toolId = ToolId("device.brightness"),
            priority = 52,
            extract = { _, _ -> filled("direction" to Arg.Text("down")) },
        ),
        RoutingRule(
            id = "device/torch-bare",
            regex = Regex("""^(?:flashlight|torch)$"""),
            toolId = ToolId("device.flashlight"),
            priority = 10,
            // A bare noun is a guess, not an instruction: "on" is the likely
            // intent but we refuse to claim high confidence for it.
            extract = { _, _ -> onOff(true, confidence = 0.8f) },
        ),
    )

    // ---- connectivity ----------------------------------------------------

    private fun connectivityRules(): List<RoutingRule> =
        toggleRules("network/wifi", """wi\s*fi""", ToolId("network.wifi"), 50) +
            toggleRules("network/bluetooth", """bluetooth""", ToolId("network.bluetooth"), 50) +
            toggleRules("network/airplane", """(?:airplane|aeroplane)\s+mode""", ToolId("network.airplane"), 50) +
            toggleRules("setting/dnd", """(?:do\s+not\s+disturb|dnd)""", ToolId("setting.dnd"), 48) +
            listOf(
                // "silence my phone" names no setting, so [toggleRules] cannot see it:
                // every generated form requires the literal noun do-not-disturb or
                // dnd. The phrase reached Tier 1, and on device the 270M model
                // answered `call:network.dial` — the wrong TOOL, not a wrong
                // argument. Tier 1 is offered every escalated utterance, so an
                // unmapped everyday phrase is exactly where it invents.
                //
                // Do-not-disturb is the reading taken here and the user chose it.
                // It is a judgement call — "silence" could mean mute the ringer,
                // which would be device.volume — so this is recorded rather than
                // buried. Only the affirmative is claimed; "unsilence my phone"
                // and friends are not guessed at, because guessing polarity on a
                // phrase with no noun is how a toggle rule gets inverted.
                RoutingRule(
                    id = "setting/dnd/silence",
                    regex = Regex("""^(?:please\s+)?silence\s+(?:my|the)\s+phone$"""),
                    toolId = ToolId("setting.dnd"),
                    priority = 52,
                    extract = { _, _ -> onOff(true) },
                ),
            )

    /**
     * Builds the standard surface forms for an on/off system setting.
     * Generated rather than hand-written because getting these subtly
     * inconsistent is how you end up with "turn off wifi" silently failing.
     *
     * ⛔ The `noun-last` form exists because its absence was a measured bug, not a
     * hypothetical one. [verb-polarity-noun] requires the polarity to come *immediately*
     * after the verb, so it cannot read the equally natural verb-noun-polarity order.
     * On the shipped INT4 bundle, `switch wifi off` and `turn the wifi off` both fell
     * through to Tier 1, which got their polarity **wrong** (`enabled=true`), while
     * `turn off wifi` and `disable wifi` were answered correctly. Tier 0 and Tier 1
     * failing on exactly the same two word orders is what identified this as a
     * phrasing-coverage gap rather than a quantization problem.
     */
    private fun toggleRules(prefix: String, noun: String, toolId: ToolId, priority: Int) = listOf(
        RoutingRule(
            id = "$prefix/turn",
            regex = Regex("""^(?:turn|switch|put)\s+(on|off)\s+(?:the\s+)?$noun$"""),
            toolId = toolId,
            priority = priority,
            extract = { _, m -> onOff(m.groupValues[1] == "on") },
        ),
        RoutingRule(
            id = "$prefix/noun-last",
            regex = Regex("""^(?:turn|switch|put)\s+(?:the\s+)?$noun\s+(on|off)$"""),
            toolId = toolId,
            priority = priority - 1,
            extract = { _, m -> onOff(m.groupValues[1] == "on") },
        ),
        RoutingRule(
            id = "$prefix/noun-first",
            regex = Regex("""^$noun\s+(on|off)$"""),
            toolId = toolId,
            priority = priority - 2,
            extract = { _, m -> onOff(m.groupValues[1] == "on") },
        ),
        RoutingRule(
            id = "$prefix/enable",
            regex = Regex("""^((?:enable|disable))\s+(?:the\s+)?$noun$"""),
            toolId = toolId,
            priority = priority - 4,
            extract = { _, m -> onOff(m.groupValues[1] == "enable") },
        ),
        RoutingRule(
            id = "$prefix/enable-last",
            regex = Regex("""^(?:enable|disable)\s+(?:the\s+)?$noun\s+(on|off)$"""),
            toolId = toolId,
            priority = priority - 5,
            extract = { _, m -> onOff(m.groupValues[1] == "enable") },
        ),
    )

    // ---- apps ------------------------------------------------------------

    private fun appRules(): List<RoutingRule> = listOf(
        RoutingRule(
            id = "app/open",
            regex = Regex("""^(?:open|launch|start|run)\s+(?:the\s+)?(.+)$"""),
            toolId = ToolId("app.open"),
            priority = 20,
            extract = { n, m ->
                val app = n.slice(m, 1)
                if (app.isBlank()) incomplete(listOf("appName"))
                else RuleOutcome.Filled(mapOf("appName" to Arg.Text(app)), 0.9f)
            },
        ),
        // The verb alone means "…something". Ask which, never guess.
        RoutingRule(
            id = "app/open-bare",
            regex = Regex("""^(?:open|launch|start|run)$"""),
            toolId = ToolId("app.open"),
            priority = 19,
            extract = { _, _ -> incomplete(listOf("appName")) },
        ),
    )

    // ---- queries ---------------------------------------------------------

    private fun queryRules(): List<RoutingRule> = listOf(
        RoutingRule(
            id = "query/time",
            regex = Regex("""^(?:what|whats)\s+(?:is\s+)?(?:the\s+)?(?:current\s+)?time(?:\s+in\s+(.+))?$"""),
            toolId = ToolId("query.time"),
            priority = 40,
            extract = { n, m -> placeOrNothing(n, m) },
        ),
        RoutingRule(
            id = "query/time-it",
            regex = Regex("""^what\s+time\s+is\s+it(?:\s+in\s+(.+))?$"""),
            toolId = ToolId("query.time"),
            priority = 39,
            extract = { n, m -> placeOrNothing(n, m) },
        ),
        RoutingRule(
            id = "query/date",
            regex = Regex("""^(?:what|whats)\s+(?:is\s+)?(?:today'?s?\s+)?(?:the\s+)?date(?:\s+in\s+(.+))?$"""),
            toolId = ToolId("query.date"),
            priority = 38,
            extract = { n, m -> placeOrNothing(n, m) },
        ),
        RoutingRule(
            id = "query/day",
            regex = Regex("""^what\s+day\s+is\s+(?:it|today)(?:\s+in\s+(.+))?$"""),
            toolId = ToolId("query.date"),
            priority = 37,
            extract = { n, m -> placeOrNothing(n, m) },
        ),
        RoutingRule(
            id = "query/battery",
            regex = Regex("""^(?:what|whats)\s+(?:is\s+)?(?:my\s+)?battery(?:\s+(?:level|status|life|percentage))?$"""),
            toolId = ToolId("query.battery"),
            priority = 36,
            extract = { _, _ -> noArgs(0.95f) },
        ),
        RoutingRule(
            id = "query/battery-bare",
            regex = Regex("""^battery(?:\s+(?:level|status|percentage))?$"""),
            toolId = ToolId("query.battery"),
            priority = 11,
            extract = { _, _ -> noArgs(0.85f) },
        ),
        // A sum is claimed only when it parses: anything else returns null
        // and the router moves on, so "what is the weather" can never be
        // eaten by the greedy what-is form below.
        RoutingRule(
            id = "query/calculate",
            regex = Regex("""^(?:calculate|compute|solve)\s+(.+)$"""),
            toolId = ToolId("query.calculate"),
            priority = 33,
            extract = { n, m -> expressionOrNothing(n, m) },
        ),
        RoutingRule(
            id = "query/calculate-what-is",
            regex = Regex("""^(?:what(?:'s| is)?|how\s+much\s+is)\s+(.+)$"""),
            toolId = ToolId("query.calculate"),
            priority = 32,
            extract = { n, m -> expressionOrNothing(n, m) },
        ),
        RoutingRule(
            id = "query/search",
            regex = Regex("""^(?:search|google|look\s+up)\s+(?:for\s+)?(.+)$"""),
            toolId = ToolId("query.search"),
            priority = 35,
            extract = { n, m ->
                val query = n.slice(m, 1)
                if (query.isBlank()) incomplete(listOf("query"))
                else RuleOutcome.Filled(mapOf("query" to Arg.Text(query)), 0.9f)
            },
        ),
        // The verb alone means "…something". Ask which, never guess.
        RoutingRule(
            id = "query/search-bare",
            regex = Regex("""^(?:search|google)$"""),
            toolId = ToolId("query.search"),
            priority = 10,
            extract = { _, _ -> incomplete(listOf("query")) },
        ),
        RoutingRule(
            id = "query/weather",
            regex = Regex("""^(?:what|whats)\s+(?:is\s+)?(?:the\s+)?weather(?:\s+like)?(?:\s+(?:outside|today|now|here))?(?:\s+in\s+(.+))?$"""),
            toolId = ToolId("query.weather"),
            priority = 34,
            // A named place is the difference between answering for New York
            // and silently answering for home: without this slot the executor
            // can only ever use the device fix, and the city name dies here.
            extract = { n, m ->
                val place = n.slice(m, 1)
                if (place.isBlank()) noArgs(0.95f)
                else RuleOutcome.Filled(mapOf("place" to Arg.Text(place)), 0.95f)
            },
        ),
        // Bare "weather" names no time or place, but the answer is always
        // "here, now" — there is nothing to ask, unlike a bare "search".
        RoutingRule(
            id = "query/weather-bare",
            regex = Regex("""^weather$"""),
            toolId = ToolId("query.weather"),
            priority = 9,
            extract = { _, _ -> noArgs(0.85f) },
        ),
    )

    // ---- notifications / screen -------------------------------------------

    private fun screenRules(): List<RoutingRule> = listOf(
        RoutingRule(
            id = "notification/read",
            regex = Regex("""^(?:read|show|check|any)\s+(?:my\s+|the\s+)?(?:new\s+)?(?:notifications|notifs)$"""),
            toolId = ToolId("notification.read"),
            priority = 35,
            extract = { _, _ -> noArgs(0.95f) },
        ),
        RoutingRule(
            id = "notification/read-any",
            regex = Regex("""^(?:any|what|got)\s+(?:new\s+)?(?:notifications|notifs)$"""),
            toolId = ToolId("notification.read"),
            priority = 34,
            extract = { _, _ -> noArgs(0.95f) },
        ),
        RoutingRule(
            id = "notification/read-what",
            regex = Regex("""^what(?:s|\s+are|\s+is)\s+(?:my\s+|the\s+)?(?:new\s+)?(?:notifications|notifs)$"""),
            toolId = ToolId("notification.read"),
            priority = 33,
            extract = { _, _ -> noArgs(0.95f) },
        ),
        RoutingRule(
            id = "screen/summarize",
            regex = Regex(
                """^(?:what(?:s|\s+is)?\s+on\s+(?:my\s+|the\s+)?screen|""" +
                    """summar(?:ise|ize)\s+(?:the\s+|this\s+|my\s+)?screen|""" +
                    """describe\s+(?:this|the)\s+screen)$""",
            ),
            toolId = ToolId("screen.summarize"),
            priority = 32,
            extract = { _, _ -> noArgs(0.95f) },
        ),
    )
}
