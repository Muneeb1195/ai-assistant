package com.assistant.intent

import com.assistant.common.Calculator
import com.assistant.common.Clock
import com.assistant.common.NormalizedText
import com.assistant.intent.registry.Catalog
import com.assistant.intent.registry.ParamType
import com.assistant.intent.routing.AssistantRules
import com.assistant.intent.routing.RoutingRule
import com.assistant.intent.routing.Tier0Router
import com.assistant.intent.slots.DurationParser
import com.assistant.intent.slots.TimeParser
import com.assistant.model.Arg
import com.assistant.model.ResolvedIntent
import com.assistant.model.RoutingTier
import com.assistant.model.ToolCall
import com.assistant.model.ToolId
import com.assistant.model.Utterance

/** Active clarification waiting for one or more missing slots from the user. */
data class PendingClarification(
    val partial: ToolCall,
    val missing: List<String>,
    val ruleId: String,
)

/** Outcome of trying to merge a user's reply into a [PendingClarification]. */
sealed interface FollowUpOutcome {
    data class Resolved(val action: ResolvedIntent.Action) : FollowUpOutcome
    data class StillNeedsInput(val clarify: ResolvedIntent.Clarify) : FollowUpOutcome
    data object Cancelled : FollowUpOutcome
    data object NotAFollowUp : FollowUpOutcome
}

/**
 * Deterministic NLU facade: resolves fresh utterances, contextual follow-ups
 * (pronouns, place/time/duration edits, toggle reversal, calculator memory),
 * and multi-turn slot-filling clarifications.
 */
class IntentResolver(
    private val clock: Clock = Clock.SYSTEM,
    rules: List<RoutingRule> = AssistantRules(clock).all(),
) {
    private val router = Tier0Router(rules, clock)
    private val timeParser = TimeParser(clock)
    private val durationParser = DurationParser()

    fun resolve(utterance: Utterance): ResolvedIntent = when (utterance) {
        is Utterance.Fresh -> resolve(utterance.text)
        is Utterance.FollowUp -> resolve(utterance.text)
    }

    fun resolve(text: String): ResolvedIntent = router.route(text)

    /**
     * Context-aware resolution:
     * 1. Resolves pronouns ("him"/"her"/"them" → last contact) when calling/messaging.
     * 2. Checks contextual continuations ("what about Islamabad?", "make it 7:30",
     *    "turn it off", "divide that by 3", "louder", "again").
     * 3. Falls back to standard Tier 0 routing.
     */
    fun resolveWithContext(text: String, context: ConversationContext): ResolvedIntent {
        if (context == ConversationContext.EMPTY) return resolve(text)

        val norm = NormalizedText.of(text)
        if (norm.isBlank()) return ResolvedIntent.Unhandled("empty utterance")

        // 1. Pronoun substitution for last contact ("call him", "text her I'm outside")
        val withContact = substituteContactPronoun(text, context.lastContact)
        if (withContact != null) {
            val routed = router.route(withContact)
            if (routed is ResolvedIntent.Action || routed is ResolvedIntent.Clarify) {
                return routed
            }
        }

        // 2. Explicit contextual continuations (checked before generic escalation)
        matchContextualFollowUp(norm, context)?.let { return it }

        // 3. Normal Tier 0 routing
        return router.route(text)
    }

    private fun substituteContactPronoun(raw: String, lastContact: String?): String? {
        if (lastContact.isNullOrBlank()) return null
        val lower = raw.lowercase()
        val hasCommVerb = COMM_VERB_RE.containsMatchIn(lower)
        if (!hasCommVerb) return null
        if (!PRONOUN_RE.containsMatchIn(raw)) return null
        return PRONOUN_RE.replace(raw, lastContact)
    }

    private fun matchContextualFollowUp(norm: NormalizedText, ctx: ConversationContext): ResolvedIntent? {
        val text = norm.text
        val lastTool = ctx.lastToolId?.value

        // A. Toggle reversal / pronoun "it" ("turn it off", "turn it back on", "switch it off")
        if (ctx.lastToggleToolId != null) {
            TOGGLE_IT_RE.matchEntire(text)?.let { m ->
                val word = m.groupValues[1].ifBlank { m.groupValues[2] }
                val on = word in setOf("on", "enable")
                return ctxAction(ctx.lastToggleToolId, "context/toggle-it", mapOf("enabled" to Arg.Bool(on)))
            }
        }

        // B. Place switch ("what about Islamabad?", "and in Tokyo?", "how about London?")
        if (lastTool in PLACE_TOOLS) {
            PLACE_FOLLOWUP_RE.matchEntire(text)?.let { m ->
                val g = m.groups[1] ?: return null
                val place = norm.original(g.range.first, g.range.last + 1).trim()
                if (place.isNotBlank() && place.lowercase() !in FUTURE_WORDS) {
                    return ctxAction(ToolId(lastTool!!), "context/place-switch", mapOf("place" to Arg.Text(place)))
                }
            }
        }

        // C. Alarm / Timer adjustment ("make it 7:30", "change it to 8am", "make it 10 minutes")
        if (lastTool == "time.alarm.set") {
            ADJUST_IT_RE.matchEntire(text)?.let { m ->
                val tail = m.groupValues[1]
                timeParser.parse(tail)?.let { tp ->
                    val merged = ctx.lastArgs + ("time" to Arg.Time(tp))
                    return ctxAction(ToolId("time.alarm.set"), "context/alarm-adjust", merged)
                }
            }
        }
        if (lastTool == "time.timer.set") {
            ADJUST_IT_RE.matchEntire(text)?.let { m ->
                val tail = m.groupValues[1]
                durationParser.parse(tail)?.let { dur ->
                    val merged = ctx.lastArgs + ("duration" to Arg.Duration(dur.millis))
                    return ctxAction(ToolId("time.timer.set"), "context/timer-adjust", merged)
                }
            }
        }

        // D. Volume / Brightness continuation ("more", "again", "a bit lower", "higher")
        if (lastTool == "device.volume") {
            when (text) {
                "more", "again", "higher", "a bit higher", "louder", "a bit louder" ->
                    return ctxAction(ToolId("device.volume"), "context/volume-more", mapOf("direction" to Arg.Text("up")))
                "less", "lower", "a bit lower", "quieter", "a bit quieter", "softer" ->
                    return ctxAction(ToolId("device.volume"), "context/volume-less", mapOf("direction" to Arg.Text("down")))
            }
        }
        if (lastTool == "device.brightness") {
            when (text) {
                "more", "again", "higher", "brighter", "a bit brighter" ->
                    return ctxAction(ToolId("device.brightness"), "context/brightness-more", mapOf("direction" to Arg.Text("up")))
                "less", "lower", "dimmer", "darker", "a bit dimmer" ->
                    return ctxAction(ToolId("device.brightness"), "context/brightness-less", mapOf("direction" to Arg.Text("down")))
            }
        }

        // E. Calculator continuation ("divide that by 3", "plus 50", "multiply it by 2", "times 4")
        if (ctx.lastCalcValue != null) {
            val base = Calculator.speak(ctx.lastCalcValue)
            CALC_FOLLOWUP_RE.matchEntire(text)?.let { m ->
                val op = m.groupValues[1]
                val rhs = m.groupValues[2]
                val expr = when (op) {
                    "divide", "divided" -> "$base / $rhs"
                    "multiply", "multiplied", "times" -> "$base * $rhs"
                    "add", "plus" -> "$base + $rhs"
                    "subtract", "minus" -> "$base - $rhs"
                    else -> null
                }
                if (expr != null && Calculator.evaluate(expr) !is Calculator.Result.Invalid) {
                    return ctxAction(ToolId("query.calculate"), "context/calc-chain", mapOf("expression" to Arg.Text(expr)))
                }
            }
        }

        // F. Repeat random ("again", "flip again", "roll again", "one more")
        if (lastTool == "query.random" && text in setOf("again", "flip again", "roll again", "one more", "do it again")) {
            return ctxAction(ToolId("query.random"), "context/random-repeat", ctx.lastArgs)
        }

        return null
    }

    private fun ctxAction(toolId: ToolId, ruleId: String, args: Map<String, Arg>) =
        ResolvedIntent.Action(
            call = ToolCall(toolId, args),
            tier = RoutingTier.DETERMINISTIC,
            ruleId = ruleId,
            confidence = 0.92f,
        )

    /**
     * Merges a user's reply into an active [PendingClarification].
     */
    fun resolveFollowUp(pending: PendingClarification, reply: String): FollowUpOutcome {
        val norm = NormalizedText.of(reply)
        if (norm.isBlank()) return FollowUpOutcome.NotAFollowUp

        if (norm.text in CANCEL_PHRASES) return FollowUpOutcome.Cancelled

        val slotName = pending.missing.firstOrNull() ?: return FollowUpOutcome.NotAFollowUp
        val tool = Catalog.byId[pending.partial.toolId] ?: return FollowUpOutcome.NotAFollowUp
        val spec = tool.param(slotName) ?: return FollowUpOutcome.NotAFollowUp

        val fresh = router.route(reply)
        if (fresh is ResolvedIntent.Action && fresh.call.toolId != pending.partial.toolId) {
            return FollowUpOutcome.NotAFollowUp
        }

        val parsedArg: Arg? = when (spec.type) {
            ParamType.TIME -> {
                val cleaned = norm.text.removePrefix("for ").removePrefix("at ").trim()
                timeParser.parse(cleaned)?.let { Arg.Time(it) }
                    ?: durationParser.parse(cleaned)?.let { d ->
                        val now = clock.now()
                        val fire = now.plusSeconds(d.millis / 1000)
                        val dayOffset = if (fire.toLocalDate() > now.toLocalDate()) 1 else 0
                        Arg.Time(com.assistant.model.TimePoint(fire.hour, fire.minute, fire.second, dayOffset))
                    }
            }

            ParamType.DURATION -> {
                val cleaned = norm.text.removePrefix("for ").trim()
                durationParser.parse(cleaned)?.let { Arg.Duration(it.millis) }
            }

            ParamType.BOOLEAN -> when (norm.text) {
                "on", "yes", "true", "enable", "turn on" -> Arg.Bool(true)
                "off", "no", "false", "disable", "turn off" -> Arg.Bool(false)
                else -> null
            }

            ParamType.NUMBER -> norm.text.toDoubleOrNull()?.let { Arg.Num(it) }

            ParamType.STRING -> reply.trim().takeIf { it.isNotEmpty() }?.let { Arg.Text(it) }

            ParamType.STRING_ARRAY -> reply.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                .takeIf { it.isNotEmpty() }?.let { Arg.TextList(it) }
        }

        if (parsedArg == null) {
            return FollowUpOutcome.NotAFollowUp
        }

        val mergedArgs = pending.partial.args + (slotName to parsedArg)
        val remaining = pending.missing.drop(1)
        val updatedCall = pending.partial.copy(args = mergedArgs)

        return if (remaining.isEmpty()) {
            FollowUpOutcome.Resolved(
                ResolvedIntent.Action(
                    call = updatedCall,
                    tier = RoutingTier.DETERMINISTIC,
                    ruleId = "${pending.ruleId}/followup",
                    confidence = 0.95f,
                )
            )
        } else {
            FollowUpOutcome.StillNeedsInput(
                ResolvedIntent.Clarify(
                    partial = updatedCall,
                    missing = remaining,
                    tier = RoutingTier.DETERMINISTIC,
                    ruleId = pending.ruleId,
                )
            )
        }
    }

    private companion object {
        val CANCEL_PHRASES = setOf(
            "cancel", "never mind", "nevermind", "forget it", "stop", "abort", "none", "nope",
        )
        val PLACE_TOOLS = setOf("query.weather", "query.time", "query.date")
        val FUTURE_WORDS = setOf("tomorrow", "yesterday", "tonight", "weekend", "next week")
        val COMM_VERB_RE = Regex("""\b(?:call|dial|ring|text|sms|message|whatsapp|send|tell)\b""")
        val PRONOUN_RE = Regex("""\b(?:him|her|them)\b""", RegexOption.IGNORE_CASE)
        val TOGGLE_IT_RE = Regex(
            """^(?:(?:turn|switch|put|shut)\s+it\s+(?:back\s+)?(on|off)|(enable|disable)\s+it)$""",
        )
        val PLACE_FOLLOWUP_RE = Regex(
            """^(?:what\s+about|how\s+about|and\s+in|and\s+for|in)\s+(.+)$""",
        )
        val ADJUST_IT_RE = Regex(
            """^(?:make\s+it|change\s+(?:it\s+)?to|actually(?:\s+make\s+it)?|set\s+it\s+to)\s+(.+?)(?:\s+instead)?$""",
        )
        val CALC_FOLLOWUP_RE = Regex(
            """^(divide|divided|multiply|multiplied|times|add|plus|subtract|minus)\s+(?:(?:that|it)\s+)?(?:by\s+)?(.+)$""",
        )
    }
}
