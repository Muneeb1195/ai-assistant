package com.assistant.intent.routing

import com.assistant.common.Calculator
import com.assistant.common.Clock
import com.assistant.common.NormalizedText
import com.assistant.common.UnitConverter
import com.assistant.intent.slots.DurationParser
import com.assistant.intent.slots.TimeParser
import com.assistant.model.Arg
import com.assistant.model.ResolvedIntent
import com.assistant.model.RoutingTier
import com.assistant.model.TimePoint
import com.assistant.model.ToolCall
import com.assistant.model.ToolId

/**
 * Stage 0B of Tier 0: Pure-Kotlin natural intent-scoring & anywhere-in-sentence
 * slot extraction.
 *
 * Runs only when Stage 0A (exact + filler-stripped anchored regexes) declined.
 * Handles casual, reordered, and conversational rephrasings in <2 ms with 0 MB
 * LLM RAM while preserving strict negative guards so open-ended knowledge
 * questions still escalate cleanly to AI.
 */
internal class NaturalIntentMatcher(private val clock: Clock = Clock.SYSTEM) {

    private val timeParser = TimeParser(clock)
    private val durationParser = DurationParser()

    fun match(normalized: NormalizedText): ResolvedIntent? {
        val text = normalized.text
        if (text.isBlank()) return null
        val words = text.split(' ').filter { it.isNotEmpty() }.toSet()

        // Never hijack open-ended knowledge / creative prompts.
        if (isLikelyOpenEndedQuestion(text, words)) return null

        // 1. Embedded unit conversion ("how many miles is 15 km", "100 F to C")
        matchNaturalConversion(normalized)?.let { return it }

        // 2. Alarms ("wake me around 7:30 tomorrow morning", "I need an alarm at 6:15")
        matchAlarm(normalized, words)?.let { return it }

        // 3. Timers ("put a 5 minute countdown on", "can I get a 3 min timer for eggs")
        matchTimer(normalized, words)?.let { return it }

        // 4. Reminders ("I need to remember to buy bread at 6pm", "don't let me forget to call Ali")
        matchReminder(normalized, words)?.let { return it }

        // 5. Connectivity & Flashlight toggles ("shut off the wifi", "kill bluetooth", "turn my torch on")
        matchToggle(text, words)?.let { return it }

        // 6. Volume & Brightness ("make the sound a little lower", "turn the screen brightness up")
        matchVolume(text, words)?.let { return it }
        matchBrightness(text, words)?.let { return it }

        // 7. Media controls ("skip to the next track", "pause what's playing")
        matchMedia(text, words)?.let { return it }

        // 8. Weather ("how's the weather looking in Lahore", "is it cold in London")
        matchWeather(normalized, words)?.let { return it }

        // 9. Time / Date / Battery
        matchTimeDateBattery(normalized, words)?.let { return it }

        // 10. Messaging, Calls, Navigation, Web Search & App Launch
        matchMessage(normalized, words)?.let { return it }
        matchCall(normalized, words)?.let { return it }
        matchYouTube(normalized)?.let { return it }
        matchNearby(normalized)?.let { return it }
        matchNavigation(normalized, words)?.let { return it }
        matchDefine(normalized)?.let { return it }
        matchDateMath(normalized)?.let { return it }
        matchSearch(normalized, words)?.let { return it }
        matchOpenWebsite(normalized)?.let { return it }
        matchOpenApp(normalized, words)?.let { return it }

        // 11. Embedded arithmetic ("what's 12 times 9 plus 4")
        matchEmbeddedMath(normalized)?.let { return it }

        return null
    }

    private fun isLikelyOpenEndedQuestion(text: String, words: Set<String>): Boolean {
        val openStarters = listOf(
            "explain ", "why ", "who is ", "who was ", "who wrote ",
            "write a ", "tell me a story", "summarize ", "translate ",
            "what is the capital", "what are the ", "how does ", "how do you make ",
            "plan a trip", "help me plan",
        )
        return openStarters.any { text.startsWith(it) } ||
            ("story" in words && "write" in words)
    }

    // ---- 1. Natural unit conversion ----------------------------------------

    private val HOW_MANY_RE = Regex(
        """^how\s+many\s+([a-z°/\s]+?)\s+(?:is|are\s+in|in)\s+(-?\d+(?:\.\d+)?)\s*([a-z°/\s]+)$""",
    )

    private fun matchNaturalConversion(n: NormalizedText): ResolvedIntent? {
        HOW_MANY_RE.matchEntire(n.text)?.let { m ->
            val toUnit = m.groupValues[1].trim()
            val amount = m.groupValues[2].trim()
            val fromUnit = m.groupValues[3].trim()
            val expr = "$amount $fromUnit to $toUnit"
            if (UnitConverter.convert(expr) is UnitConverter.Result.Converted) {
                return action("query.convert", "natural/convert-how-many", mapOf("expression" to Arg.Text(expr)))
            }
        }
        return null
    }

    // ---- 2. Alarms ---------------------------------------------------------

    private fun matchAlarm(n: NormalizedText, words: Set<String>): ResolvedIntent? {
        val hasAlarmCue = "alarm" in words || ("wake" in words && ("me" in words || "up" in words))
        if (!hasAlarmCue) return null
        if (words.any { it in QUESTION_ONLY_CUES }) return null

        val preferAm = "wake" in words || "morning" in words
        val time = findTimeAnywhere(n.text, preferAm)
        if (time != null) {
            return action("time.alarm.set", "natural/alarm", mapOf("time" to Arg.Time(time)))
        }
        val dur = findDurationAnywhere(n.text)
        if (dur != null) {
            return action("time.alarm.set", "natural/alarm-rel", mapOf("time" to Arg.Time(relativeTime(dur))))
        }
        return null
    }

    // ---- 3. Timers ---------------------------------------------------------

    private fun matchTimer(n: NormalizedText, words: Set<String>): ResolvedIntent? {
        val hasTimerCue = "timer" in words || "countdown" in words
        if (!hasTimerCue) return null
        val dur = findDurationAnywhere(n.text) ?: return null
        return action("time.timer.set", "natural/timer", mapOf("duration" to Arg.Duration(dur)))
    }

    // ---- 4. Reminders ------------------------------------------------------

    private val REMINDER_BODY_RE = Regex(
        """(?:remember\s+to|forget\s+to|remind\s+me\s+to|reminder\s+(?:to|for)|make\s+sure\s+i)\s+(.+)$""",
    )

    private fun matchReminder(n: NormalizedText, words: Set<String>): ResolvedIntent? {
        if ("reminders" in words && words.any { it in setOf("what", "show", "list", "have", "any", "check", "my") }) {
            return action("time.reminder.list", "natural/reminder-list", emptyMap())
        }
        val m = REMINDER_BODY_RE.find(n.text) ?: return null
        val bodySpan = m.groups[1] ?: return null
        var body = n.original(bodySpan.range.first, bodySpan.range.last + 1).trim()
        if (body.isBlank()) return null

        val args = mutableMapOf<String, Arg>()
        val atSplit = Regex("""\s+(?:at|for|around)\s+(.+)$""", RegexOption.IGNORE_CASE).find(body)
        if (atSplit != null) {
            val tm = timeParser.parse(atSplit.groupValues[1])
            if (tm != null) {
                args["time"] = Arg.Time(tm)
                body = body.substring(0, atSplit.range.first).trim()
            }
        }
        if (body.isBlank()) return null
        args["text"] = Arg.Text(body)
        return action("time.reminder.add", "natural/reminder-add", args)
    }

    // ---- 5. Connectivity & Flashlight toggles ------------------------------

    private fun matchToggle(text: String, words: Set<String>): ResolvedIntent? {
        // Avoid misreading prepositional "on the <other device>" (e.g. "turn wifi on the tv")
        // as an "on" toggle polarity.
        if (PREPOSITIONAL_ON_OTHER_RE.containsMatchIn(text)) return null
        val polarity = detectPolarity(text, words) ?: return null
        val toolId = when {
            "wifi" in words || text.contains("wi fi") -> "network.wifi"
            "bluetooth" in words -> "network.bluetooth"
            "airplane" in words || "aeroplane" in words || "flight" in words && "mode" in words -> "network.airplane"
            "dnd" in words || text.contains("do not disturb") || ("quiet" in words && "mode" in words) -> "setting.dnd"
            "flashlight" in words || "torch" in words -> "device.flashlight"
            else -> return null
        }
        return action(toolId, "natural/toggle", mapOf("enabled" to Arg.Bool(polarity)))
    }

    private fun detectPolarity(text: String, words: Set<String>): Boolean? {
        val hasOff = words.any { it in OFF_WORDS } || text.contains("shut off") || text.contains("cut off")
        val hasOn = words.any { it in ON_WORDS }
        return when {
            hasOff && !hasOn -> false
            hasOn && !hasOff -> true
            // "turn off" has both nothing conflicting; "switch ... off"
            text.contains(" off") -> false
            text.contains(" on") -> true
            else -> null
        }
    }

    // ---- 6. Volume & Brightness --------------------------------------------

    private fun matchVolume(text: String, words: Set<String>): ResolvedIntent? {
        val hasVolCue = words.any { it in setOf("volume", "sound", "audio", "speaker") }
        if (!hasVolCue) return null

        PERCENT_RE.find(text)?.let { m ->
            val raw = m.groupValues[1].ifBlank { m.groupValues[2] }
            val pct = raw.toDoubleOrNull()?.coerceIn(0.0, 100.0)
            if (pct != null) {
                return action("device.volume", "natural/volume-pct", mapOf("percent" to Arg.Num(pct)))
            }
        }
        return when {
            words.any { it in setOf("mute", "silent", "silence", "quiet") } ->
                action("device.volume", "natural/volume-mute", mapOf("direction" to Arg.Text("mute")))
            words.any { it in setOf("unmute") } ->
                action("device.volume", "natural/volume-unmute", mapOf("direction" to Arg.Text("unmute")))
            words.any { it in UP_WORDS } ->
                action("device.volume", "natural/volume-up", mapOf("direction" to Arg.Text("up")))
            words.any { it in DOWN_WORDS } ->
                action("device.volume", "natural/volume-down", mapOf("direction" to Arg.Text("down")))
            else -> null
        }
    }

    private fun matchBrightness(text: String, words: Set<String>): ResolvedIntent? {
        val hasBrightCue = "brightness" in words ||
            ("screen" in words && words.any { it in setOf("brighter", "dimmer", "darker", "dim", "bright") })
        if (!hasBrightCue) return null

        PERCENT_RE.find(text)?.let { m ->
            val raw = m.groupValues[1].ifBlank { m.groupValues[2] }
            val pct = raw.toDoubleOrNull()?.coerceIn(0.0, 100.0)
            if (pct != null) {
                return action("device.brightness", "natural/brightness-pct", mapOf("percent" to Arg.Num(pct)))
            }
        }
        return when {
            words.any { it in setOf("up", "higher", "brighter", "increase", "raise", "boost", "max", "full") } ->
                action("device.brightness", "natural/brightness-up", mapOf("direction" to Arg.Text("up")))
            words.any { it in setOf("down", "lower", "dimmer", "darker", "dim", "decrease", "reduce", "min") } ->
                action("device.brightness", "natural/brightness-down", mapOf("direction" to Arg.Text("down")))
            else -> null
        }
    }

    // ---- 7. Media ----------------------------------------------------------

    private fun matchMedia(text: String, words: Set<String>): ResolvedIntent? {
        val hasMediaNoun = words.any { it in setOf("song", "track", "music", "audio", "playback", "playing") }
        if (!hasMediaNoun) return null
        return when {
            words.any { it in setOf("skip", "next") } -> action("media.next", "natural/media-next", emptyMap())
            words.any { it in setOf("previous", "prev", "back", "last") } -> action("media.previous", "natural/media-prev", emptyMap())
            words.any { it in setOf("pause", "stop") } -> action("media.pause", "natural/media-pause", emptyMap())
            words.any { it in setOf("resume", "continue") } -> action("media.play", "natural/media-resume", emptyMap())
            else -> null
        }
    }

    // ---- 8. Weather --------------------------------------------------------

    private fun matchWeather(n: NormalizedText, words: Set<String>): ResolvedIntent? {
        // Keep future forecasts escalating (current weather API only returns now).
        if (words.any { it in FUTURE_WEATHER_WORDS }) return null
        val hasWeatherCue = words.any {
            it in setOf("weather", "temperature", "temp", "raining", "rain", "snowing", "sunny", "cloudy", "humid", "chilly")
        }
        if (!hasWeatherCue) return null
        val place = extractPlace(n)
        val args = if (place != null) mapOf("place" to Arg.Text(place)) else emptyMap()
        return action("query.weather", "natural/weather", args)
    }

    // ---- 9. Time / Date / Battery ------------------------------------------

    private fun matchTimeDateBattery(n: NormalizedText, words: Set<String>): ResolvedIntent? {
        if ("battery" in words || ("charge" in words && "left" in words)) {
            return action("query.battery", "natural/battery", emptyMap())
        }
        if ("time" in words && words.any { it in setOf("what", "whats", "current", "now", "tell") } &&
            "alarm" !in words && "timer" !in words && "screen" !in words
        ) {
            val place = extractPlace(n)
            val args = if (place != null) mapOf("place" to Arg.Text(place)) else emptyMap()
            return action("query.time", "natural/time", args)
        }
        if (("date" in words || ("day" in words && "today" in words)) &&
            words.any { it in setOf("what", "whats", "today", "todays") }
        ) {
            val place = extractPlace(n)
            val args = if (place != null) mapOf("place" to Arg.Text(place)) else emptyMap()
            return action("query.date", "natural/date", args)
        }
        return null
    }

    // ---- 10. Messaging / Calls / Navigation / Search / Apps ---------------

    private fun matchMessage(n: NormalizedText, words: Set<String>): ResolvedIntent? {
        val isWa = "whatsapp" in words || "wa" in words
        val hasMsgCue = isWa || words.any { it in setOf("text", "sms", "message") }
        if (!hasMsgCue) return null

        val toolId = if (isWa) "message.whatsapp" else "message.sms"

        // "send a message to Ali saying hello" / "message Ali on whatsapp I'm outside"
        val toSaying = Regex(
            """(?:send\s+(?:a\s+)?(?:whatsapp\s+|wa\s+)?(?:message|text|sms)\s+to|(?:text|message|whatsapp)\s+)(?:my\s+)?(.+?)(?:\s+on\s+whatsapp)?\s+(?:saying|that|to\s+say)\s+(.+)$""",
        ).find(n.text)
        if (toSaying != null) {
            val rg = toSaying.groups[1] ?: return null
            val bg = toSaying.groups[2] ?: return null
            val recipient = n.original(rg.range.first, rg.range.last + 1).trim()
            val body = n.original(bg.range.first, bg.range.last + 1).trim()
            if (recipient.isNotBlank() && body.isNotBlank()) {
                return action(toolId, "natural/message", mapOf("recipient" to Arg.Text(recipient), "body" to Arg.Text(body)))
            }
        }

        // "send Ali a message" / "send a text to Ali" -> clarify body
        val recipientOnly = Regex(
            """(?:send\s+(?:a\s+)?(?:whatsapp\s+|wa\s+)?(?:message|text|sms)\s+to|send\s+(?:my\s+)?(\S+(?:\s+\S+)?)\s+a\s+(?:whatsapp\s+)?(?:message|text|sms)|(?:text|message|whatsapp)\s+(?:my\s+)?(\S+(?:\s+\S+)?))$""",
        ).find(n.text)
        if (recipientOnly != null) {
            val g = recipientOnly.groups[1] ?: recipientOnly.groups[2]
            val recipient = g?.let { n.original(it.range.first, it.range.last + 1).trim() }
                ?: n.text.substringAfter(" to ").trim()
            if (recipient.isNotBlank() && recipient.split(' ').size <= 3) {
                return ResolvedIntent.Clarify(
                    partial = ToolCall(ToolId(toolId), mapOf("recipient" to Arg.Text(recipient))),
                    missing = listOf("body"),
                    tier = RoutingTier.DETERMINISTIC,
                    ruleId = "natural/message-recipient-only",
                )
            }
        }
        return null
    }

    private fun matchOpenApp(n: NormalizedText, words: Set<String>): ResolvedIntent? {
        val m = Regex("""\b(?:open|launch|start)\s+(?:up\s+)?(?:the\s+)?(.+?)(?:\s+app)?$""").find(n.text) ?: return null
        val g = m.groups[1] ?: return null
        val app = n.original(g.range.first, g.range.last + 1).trim()
        if (app.isBlank() || app.split(' ').size > 3) return null
        return action("app.open", "natural/app-open", mapOf("appName" to Arg.Text(app)))
    }

    private fun matchCall(n: NormalizedText, words: Set<String>): ResolvedIntent? {
        val m = Regex("""\b(?:call|dial|ring)\s+(?:my\s+)?(.+)$""").find(n.text) ?: return null
        if ("back" in words && m.groupValues[1].trim() == "back") return null
        val g = m.groups[1] ?: return null
        val recipient = n.original(g.range.first, g.range.last + 1).trim()
        if (recipient.isBlank() || recipient.split(' ').size > 4) return null
        return action("call.dial", "natural/call", mapOf("recipient" to Arg.Text(recipient)))
    }

    private fun matchNavigation(n: NormalizedText, words: Set<String>): ResolvedIntent? {
        if (!words.any { it in setOf("directions", "navigate", "navigation", "route", "maps") } &&
            !n.text.contains("get to ")
        ) return null
        val m = Regex("""(?:directions?\s+to|navigate\s+to|route\s+to|get\s+to)\s+(.+)$""").find(n.text) ?: return null
        val g = m.groups[1] ?: return null
        val dest = n.original(g.range.first, g.range.last + 1).trim()
        if (dest.isBlank()) return null
        return action("navigation.start", "natural/nav", mapOf("destination" to Arg.Text(dest)))
    }

    private fun matchSearch(n: NormalizedText, words: Set<String>): ResolvedIntent? {
        val m = Regex("""(?:search\s+(?:the\s+web\s+|google\s+|online\s+)?for|google\s+(?:for\s+)?|look\s+up|find\s+(.+?)\s+on\s+google)\s*(.*)$""")
            .find(n.text) ?: return null
        val g = m.groups[1]?.takeIf { it.value.isNotBlank() } ?: m.groups[2] ?: return null
        val query = n.original(g.range.first, g.range.last + 1).trim()
            .removeSuffix(" online").trim()
        if (query.isBlank()) return null
        return action("query.search", "natural/search", mapOf("query" to Arg.Text(query)))
    }

    private fun matchDefine(n: NormalizedText): ResolvedIntent? {
        val m = Regex("""^(?:define|definition\s+of)\s+([a-z][a-z\-]{1,32})$|\bwhat\s+does\s+([a-z][a-z\-]{1,32})\s+mean$""")
            .find(n.text) ?: return null
        val g = m.groups[1] ?: m.groups[2] ?: return null
        val word = n.original(g.range.first, g.range.last + 1).trim()
        if (word.isBlank()) return null
        return action("query.define", "natural/define", mapOf("word" to Arg.Text(word)))
    }

    private fun matchDateMath(n: NormalizedText): ResolvedIntent? {
        val raw = n.original.trim()
        return when (com.assistant.common.DateMathCalculator.evaluate(raw, clock.now().toLocalDate())) {
            is com.assistant.common.DateMathCalculator.Result.Answer ->
                action("query.datemath", "natural/date-math", mapOf("expression" to Arg.Text(raw)))
            is com.assistant.common.DateMathCalculator.Result.Invalid -> null
        }
    }

    private fun matchYouTube(n: NormalizedText): ResolvedIntent? {
        val m = Regex("""(?:search\s+youtube\s+for|play\s+(.+?)\s+on\s+youtube|youtube\s+(?:for\s+)?(.+))$""")
            .find(n.text) ?: return null
        val g = m.groups[1] ?: m.groups[2] ?: return null
        val query = n.original(g.range.first, g.range.last + 1).trim()
        if (query.isBlank()) return null
        return action("media.youtube", "natural/youtube", mapOf("query" to Arg.Text(query)))
    }

    private fun matchNearby(n: NormalizedText): ResolvedIntent? {
        val m = Regex("""(?:find|show\s+me|any)\s+(.+?)\s+(?:near\s+me|nearby|around\s+here|close\s+by)$""")
            .find(n.text) ?: return null
        val g = m.groups[1] ?: return null
        val query = n.original(g.range.first, g.range.last + 1).trim()
        if (query.isBlank()) return null
        return action("navigation.nearby", "natural/nearby", mapOf("query" to Arg.Text(query)))
    }

    private fun matchOpenWebsite(n: NormalizedText): ResolvedIntent? {
        val m = Regex("""\b(?:open|go\s+to|visit)\s+([a-z0-9-]+(?:\.[a-z0-9-]+)+(?:/\S*)?)$""")
            .find(n.original.trim().lowercase()) ?: return null
        val url = m.groupValues[1].trim()
        if (url.isBlank()) return null
        return action("web.open", "natural/web-open", mapOf("url" to Arg.Text(url)))
    }

    // ---- 11. Embedded math -------------------------------------------------

    private fun matchEmbeddedMath(n: NormalizedText): ResolvedIntent? {
        val raw = n.original.trim()
        val m = Regex("""(?:what(?:'s|\s+is)|how\s+much\s+is|calculate|compute|solve)\s+(.+?)[\?!.]*$""", RegexOption.IGNORE_CASE)
            .find(raw) ?: return null
        val expr = m.groupValues[1].trim()
        val hasMathCue = expr.any { it in "+-*/×÷%^√!=" } ||
            Regex(
                """\b(?:plus|minus|times|multiplied|divided|percent|sqrt|cbrt|square\s+root|cube\s+root|squared|cubed|power|sin|cos|tan|log|ln|factorial|mod|modulo|half\s+of|quarter\s+of|double|triple)\b""",
                RegexOption.IGNORE_CASE,
            ).containsMatchIn(expr)
        if (!hasMathCue) return null
        return when (Calculator.evaluate(expr)) {
            is Calculator.Result.Invalid -> null
            else -> action("query.calculate", "natural/calc", mapOf("expression" to Arg.Text(expr)))
        }
    }

    // ---- Slot scanners -----------------------------------------------------

    private fun findTimeAnywhere(text: String, preferAm: Boolean): TimePoint? {
        val tokens = text.split(' ')
        for (start in tokens.indices) {
            val tail = tokens.subList(start, tokens.size).joinToString(" ")
            timeParser.parseMatch(tail, preferAm)?.let { return it.point }
        }
        return null
    }

    private fun findDurationAnywhere(text: String): Long? {
        val tokens = text.split(' ')
        for (start in tokens.indices) {
            val tail = tokens.subList(start, tokens.size).joinToString(" ")
            durationParser.parse(tail)?.let { return it.millis }
        }
        return null
    }

    private fun extractPlace(n: NormalizedText): String? {
        val m = Regex("""\b(?:in|for)\s+([a-z][a-z\s]{1,28})$""").find(n.text) ?: return null
        val g = m.groups[1] ?: return null
        val candidate = n.original(g.range.first, g.range.last + 1).trim()
        val lower = candidate.lowercase()
        if (lower in setOf("here", "now", "today", "outside", "right now", "the morning", "the evening")) return null
        return candidate
    }

    private fun relativeTime(millis: Long): TimePoint {
        val now = clock.now()
        val fire = now.plusSeconds(millis / 1000)
        val dayOffset = if (fire.toLocalDate() > now.toLocalDate()) 1 else 0
        return TimePoint(fire.hour, fire.minute, fire.second, dayOffset)
    }

    private fun action(toolId: String, ruleId: String, args: Map<String, Arg>) =
        ResolvedIntent.Action(
            call = ToolCall(ToolId(toolId), args),
            tier = RoutingTier.DETERMINISTIC,
            ruleId = ruleId,
            confidence = 0.88f,
        )

    private companion object {
        val ON_WORDS = setOf("on", "enable", "activate", "start")
        val OFF_WORDS = setOf("off", "disable", "deactivate", "kill", "shut", "cut", "stop")
        val UP_WORDS = setOf("up", "louder", "higher", "raise", "increase", "boost", "crank", "max")
        val DOWN_WORDS = setOf("down", "lower", "quieter", "softer", "decrease", "reduce", "less")
        val FUTURE_WEATHER_WORDS = setOf("tomorrow", "weekend", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday", "week")
        val QUESTION_ONLY_CUES = setOf("explain", "why", "how")
        val PERCENT_RE = Regex("""\b(\d{1,3})\s*(?:%|percent)\b|\b(?:to|at)\s+(\d{1,3})\b""")
        val PREPOSITIONAL_ON_OTHER_RE = Regex(
            """\bon\s+the\s+(?!wi\s*fi\b|bluetooth\b|airplane\b|aeroplane\b|flight\b|flashlight\b|torch\b|do\s+not\s+disturb\b|dnd\b|quiet\b)""",
        )
    }
}
