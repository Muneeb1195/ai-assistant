package com.assistant.model

/**
 * What the router said, one step at a time.
 *
 * The router is an **advisory** component, not a command parser: it either
 * produces a call, asks for a missing slot, or hands the utterance upward.
 * It never invents a slot and never blocks an utterance — [Escalate] exists so
 * Tier 0 can decline cheaply and let Tier 1 take it.
 */
@kotlinx.serialization.Serializable
sealed interface ResolvedIntent {
    /**
     * A tool call is ready to execute.
     *
     * @param confidence Tier 0's own certainty, used downstream to decide
     *   whether to speak a confirmation or just act.
     */
    @kotlinx.serialization.Serializable
    data class Action(
        val call: ToolCall,
        val tier: RoutingTier,
        val ruleId: String,
        val confidence: Float,
    ) : ResolvedIntent

    /**
     * The right tool was identified but a required slot is missing or
     * unparseable — e.g. "text mom" with no body. The session layer owes the
     * user a follow-up question; it must not guess.
     */
    @kotlinx.serialization.Serializable
    data class Clarify(
        val partial: ToolCall,
        val missing: List<String>,
        val tier: RoutingTier,
        val ruleId: String,
    ) : ResolvedIntent

    /** Tier 0 declined — hand to the next tier. Not a failure. */
    @kotlinx.serialization.Serializable
    data class Escalate(
        val reason: String,
        /**
         * Which tool domains the classifier thinks this touches.
         *
         * This is the hand-off to Phase 3: the cascade uses it to send
         * FunctionGemma only the relevant slice of the catalog, which is what
         * keeps prefill tokens — and therefore TTFT — inside budget.
         */
        val domains: Set<ToolDomain> = emptySet(),
    ) : ResolvedIntent

    /** Recognised as outside the assistant's catalog. */
    @kotlinx.serialization.Serializable
    data class Unhandled(
        val reason: String,
    ) : ResolvedIntent
}
