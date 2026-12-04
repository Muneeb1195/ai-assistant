package com.assistant.voiceinteraction.pipeline

import com.assistant.intent.registry.Catalog
import com.assistant.intent.IntentResolver
import com.assistant.model.ResolvedIntent
import com.assistant.model.RoutingTier
import com.assistant.model.ToolCall
import com.assistant.tools.ToolExecutor
import com.assistant.tools.ToolOutcome
import timber.log.Timber

/**
 * The outcome of one spoken command, in the only shape the UI and the TTS both need.
 *
 * [Handled] is the interesting case: it keeps the [ResolvedIntent.Action] *and*
 * the [ToolOutcome] together. Splitting them would lose the part that makes the
 * assistant debuggable — knowing that "7:30" became 19:30 came from rule
 * `alarm/verb` at confidence 0.95, not from a guess.
 */
sealed interface CommandResult {

    val utterance: String

    data class Handled(
        override val utterance: String,
        val intent: ResolvedIntent.Action,
        val outcome: ToolOutcome,
        /** What to say back. Empty when the tool [ToolOutcome.Delegate]s. */
        val spoken: String,
    ) : CommandResult

    data class NeedsInput(
        override val utterance: String,
        val partial: ToolCall,
        val missing: List<String>,
        val prompt: String,
    ) : CommandResult

    data class Escalated(
        override val utterance: String,
        val intent: ResolvedIntent.Escalate,
        val reason: String,
    ) : CommandResult

    /**
     * Tier 2 answered in prose.
     *
     * Distinct from [Handled] because nothing was *executed*: there is no
     * [ToolOutcome] and no [ResolvedIntent.Action], so the UI must not render the
     * "which rule fired" line. Keeping it a separate variant is what stops a chat
     * reply from being displayed as if a command had run.
     */
    data class Chat(
        override val utterance: String,
        val text: String,
    ) : CommandResult

    /** Nothing to do and nothing to say. */
    data class Ignored(override val utterance: String) : CommandResult
}

/**
 * Turns an utterance into a spoken reply.
 *
 * This is where the tiered cascade plugs in. Phase 3 adds a Tier 1 (FunctionGemma)
 * and Tier 2 (Gemma chat) attempt against [ResolvedIntent.Escalate] before
 * giving up, and the caller does not change, because the contract is already
 * "one utterance in, one [CommandResult] out".
 *
 * It owns no Android types beyond what [ToolExecutor] pulls in, so it stays
 * testable with fake executors once :service:voiceinteraction grows a test source
 * set (Phase 3, when there's a real cascade worth testing).
 */
class CommandPipeline(
    private val resolver: IntentResolver,
    private val executor: ToolExecutor,
    /**
     * Tier 1: the offline function-calling model, tried only where the
     * deterministic router declined. Null in tests and in the pre-model build,
     * which keeps [handle]'s behaviour identical to Phase 2 when it is absent.
     *
     * A provider, not a value: the app offloads both models when it goes to
     * the background and reloads them on return, so a handler captured at
     * construction would go stale (closed engine) after one background cycle.
     * Reading live per turn means an existing pipeline survives eviction.
     */
    private val tier1: () -> Tier1Handler? = { null },
    /**
     * Tier 2: the general chat model, tried only after Tier 0 and Tier 1 have both
     * declined. Nullable for the same reason [tier1] is — with no chat model
     * installed the pipeline returns [CommandResult.Escalated] exactly as it did
     * before Tier 2 existed, so the cascade degrades in one step at a time.
     *
     * A provider for the same background-offload reason as [tier1].
     */
    private val tier2: () -> ChatHandler? = { null },
) {

    suspend fun handle(utterance: String): CommandResult {
        val text = utterance.trim()
        if (text.isEmpty()) return CommandResult.Ignored(utterance)

        return when (val intent = resolver.resolve(text)) {
            is ResolvedIntent.Action -> {
                val outcome = executor.execute(intent.call)
                CommandResult.Handled(
                    utterance = text,
                    intent = intent,
                    outcome = outcome,
                    spoken = spoken(intent.call, outcome),
                )
            }

            is ResolvedIntent.Clarify -> CommandResult.NeedsInput(
                utterance = text,
                partial = intent.partial,
                missing = intent.missing,
                prompt = promptFor(intent),
            )

            is ResolvedIntent.Escalate -> escalate(text, intent)

            is ResolvedIntent.Unhandled -> CommandResult.Ignored(text)
        }
    }

    /**
     * Tier 1's one chance. The router declined, so the utterance is worth a model
     * call — but only when a model is actually installed, which [Tier1Handler]
     * checks itself and reports as [Tier1Handler.Outcome.Declined].
     *
     * A Tier 1 hit is dressed as a [ResolvedIntent.Action] purely so it reuses
     * [CommandResult.Handled], whose [ResolvedIntent.Action] field is what the
     * transcript renders for "which rule fired". `ruleId = "tier1/…"` makes the
     * provenance obvious in the UI instead of impersonating a regex rule.
     *
     * Both outcomes are logged, because the only other signal is the UI's
     * summary string — which drops the arguments and the decline reason. Those
     * two fields are the difference between "Tier 1 works" and "Tier 1 works
     * badly", and neither is recoverable after the fact.
     */
    private suspend fun escalate(text: String, intent: ResolvedIntent.Escalate): CommandResult {
        val handler = tier1()
        if (handler != null) {
            when (val outcome = handler.attempt(text, intent)) {
                is Tier1Handler.Outcome.Action -> {
                    val call = outcome.call
                    Timber.i(
                        "Tier 1 called ${call.toolId.value} with ${call.args.keys} " +
                            "for domains ${intent.domains}"
                    )
                    val toolOutcome = executor.execute(call)
                    return CommandResult.Handled(
                        utterance = text,
                        intent = ResolvedIntent.Action(
                            call = call,
                            tier = RoutingTier.FUNCTION_CALLING,
                            ruleId = TIER1_RULE_ID,
                            confidence = TIER1_CONFIDENCE,
                        ),
                        outcome = toolOutcome,
                        spoken = spoken(call, toolOutcome),
                    )
                }

                is Tier1Handler.Outcome.Declined -> {
                    Timber.i("Tier 1 declined (${outcome.reason}) for domains ${intent.domains}")
                }
            }
        } else {
            Timber.d("Tier 1 not installed; escalating %s", text)
        }

        // Tier 2: the last tier. Reached only now, because it is both the most
        // expensive thing in the cascade and the least constrained. Nothing was
        // executed above, so this is a plain answer, not a tool result.
        val chat = tier2()
        if (chat != null) {
            when (val outcome = chat.answer(text)) {
                is ChatHandler.Outcome.Answered -> {
                    Timber.i("Tier 2 answered %s after both cheaper tiers declined", text)
                    return CommandResult.Chat(utterance = text, text = outcome.text)
                }
                is ChatHandler.Outcome.Declined -> {
                    Timber.i("Tier 2 declined (%s) for domains %s", outcome.reason, intent.domains)
                }
            }
        }

        return CommandResult.Escalated(utterance = text, intent = intent, reason = intent.reason)
    }

    private fun spoken(call: ToolCall, outcome: ToolOutcome): String = when (outcome) {
        is ToolOutcome.Done -> outcome.message
        is ToolOutcome.Delegate -> outcome.message
        is ToolOutcome.Failed -> "I couldn't do that — ${outcome.reason}"
        is ToolOutcome.NotImplemented -> "I can't do that yet — ${outcome.reason}"
    }

    /** "What time should I set the alarm for?" rather than "missing slot: time". */
    private fun promptFor(intent: ResolvedIntent.Clarify): String {
        val title = Catalog.require(intent.partial.toolId).title.lowercase()
        val slots = intent.missing.joinToString(" and ") { slotPhrase(it) }
        return "What $slots for the $title?"
    }

    private fun slotPhrase(param: String): String = when (param) {
        "time" -> "time"
        "duration" -> "length of time"
        "label" -> "label"
        "recipient" -> "recipient"
        "body" -> "message"
        "destination" -> "destination"
        "appName" -> "app name"
        "enabled" -> "on or off"
        else -> param
    }

    companion object {
        /**
         * Provenance label for a Tier 1 hit, kept distinct from any regex rule id
         * so the transcript never implies the deterministic router made the call.
         */
        const val TIER1_RULE_ID = "tier1/function-calling"

        /**
         * No honest confidence is available from a 270M model, and inventing one
         * would make the trace misleading. This is a floor, not a measurement:
         * anything showing in the UI as "95%" would be a lie.
         */
        const val TIER1_CONFIDENCE = 0.5f
    }
}
