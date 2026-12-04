package com.assistant.intent.routing

import com.assistant.common.Clock
import com.assistant.common.NormalizedText
import com.assistant.intent.domain.DomainClassifier
import com.assistant.intent.registry.Catalog
import com.assistant.model.ResolvedIntent
import com.assistant.model.RoutingTier
import com.assistant.model.ToolCall

/**
 * Tier 0: the deterministic NLU layer.
 *
 * No model, no ML, no I/O. Given an utterance it either produces a call, asks
 * for a missing slot, or declines with a domain hint so the next tier can work
 * with a small tool schema. Milliseconds per call, zero RAM.
 *
 * Everything it can handle — which is the ~70% of commands that recur daily —
 * never touches Tier 1, so no 288 MB model gets loaded to answer "set an alarm
 * for 7am".
 */
class Tier0Router(
    rules: List<RoutingRule>,
    private val clock: Clock = Clock.SYSTEM,
    private val domainClassifier: DomainClassifier = DomainClassifier(),
) {
    private val ordered: List<RoutingRule> =
        rules.sortedWith(compareByDescending<RoutingRule> { it.priority }.thenBy { it.id })

    fun route(utterance: String): ResolvedIntent {
        val normalized = NormalizedText.of(utterance)
        if (normalized.isBlank()) return ResolvedIntent.Unhandled("empty utterance")

        for (rule in ordered) {
            val outcome = rule.match(normalized) ?: continue
            return when (outcome) {
                is RuleOutcome.Filled -> ResolvedIntent.Action(
                    call = ToolCall(rule.toolId, outcome.args),
                    tier = RoutingTier.DETERMINISTIC,
                    ruleId = rule.id,
                    confidence = outcome.confidence,
                )

                is RuleOutcome.Incomplete -> ResolvedIntent.Clarify(
                    partial = ToolCall(rule.toolId, outcome.present),
                    missing = outcome.missing,
                    tier = RoutingTier.DETERMINISTIC,
                    ruleId = rule.id,
                )
            }
        }

        val domains = domainClassifier.classify(normalized.text)
        return ResolvedIntent.Escalate(
            reason = if (domains.isEmpty()) {
                "no deterministic rule matched"
            } else {
                "no deterministic rule matched; likely domains: " +
                    domains.joinToString { it.name.lowercase() }
            },
            domains = domains,
        )
    }

    /** Exposed for observability — the debug overlay shows this count. */
    fun ruleCount(): Int = ordered.size

    /** Sanity check used by tests: every rule targets a tool that exists. */
    fun danglingToolIds(): List<String> =
        ordered.map { it.toolId }.distinct().filter { Catalog.byId[it] == null }.map { it.value }
}
