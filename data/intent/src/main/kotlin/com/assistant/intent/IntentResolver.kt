package com.assistant.intent

import com.assistant.common.Clock
import com.assistant.intent.routing.AssistantRules
import com.assistant.intent.routing.Tier0Router
import com.assistant.model.ResolvedIntent
import com.assistant.model.Utterance

/**
 * The entry point the app talks to.
 *
 * Today it is Tier 0 only. Phases 3 adds [Escalate] handling — a function
 * classifier, then the chat model, then the optional cloud brain — behind this
 * same method, but callers never see the change. Keeping the facade this small
 * is what keeps the cascade a `:service:llm` concern rather than something that
 * leaks into the session and UI layers.
 */
class IntentResolver(
    clock: Clock = Clock.SYSTEM,
    rules: List<com.assistant.intent.routing.RoutingRule> = AssistantRules(clock).all(),
) {
    private val router = Tier0Router(rules, clock)

    fun resolve(utterance: Utterance): ResolvedIntent = when (utterance) {
        is Utterance.Fresh -> resolve(utterance.text)
        // Follow-ups currently route unchanged. Phase 4 merges the active
        // session state here, so "make it ten minutes instead" resolves
        // against the timer that's already pending.
        is Utterance.FollowUp -> resolve(utterance.text)
    }

    fun resolve(text: String): ResolvedIntent = router.route(text)
}
