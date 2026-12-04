package com.assistant.intent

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
 * Deterministic NLU facade: resolves fresh utterances and multi-turn slot-filling follow-ups.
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
     * Merges a user's reply into an active [PendingClarification].
     *
     * Handles cancellation ("cancel", "never mind"), topic switches (if the user
     * issued a complete new command instead), and typed slot parsing (time, duration,
     * boolean, number, or free text).
     */
    fun resolveFollowUp(pending: PendingClarification, reply: String): FollowUpOutcome {
        val norm = NormalizedText.of(reply)
        if (norm.isBlank()) return FollowUpOutcome.NotAFollowUp

        if (norm.text in CANCEL_PHRASES) return FollowUpOutcome.Cancelled

        val slotName = pending.missing.firstOrNull() ?: return FollowUpOutcome.NotAFollowUp
        val tool = Catalog.byId[pending.partial.toolId] ?: return FollowUpOutcome.NotAFollowUp
        val spec = tool.param(slotName) ?: return FollowUpOutcome.NotAFollowUp

        // If the reply is a complete, distinct command (e.g. "turn on flashlight" while
        // asked for an alarm time), let the caller treat it as a fresh utterance.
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
    }
}
