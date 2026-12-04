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
 * No model, no ML, no I/O. Two-pass matching:
 * 1. Exact [NormalizedText] match (preserves literal message bodies and exact golden behavior).
 * 2. Filler-stripped [UtterancePreprocessor.strip] match (handles conversational wrappers like
 *    "hey can you please set an alarm for 7am for me").
 */
class Tier0Router(
    rules: List<RoutingRule>,
    private val clock: Clock = Clock.SYSTEM,
    private val domainClassifier: DomainClassifier = DomainClassifier(),
) {
    private val ordered: List<RoutingRule> =
        rules.sortedWith(compareByDescending<RoutingRule> { it.priority }.thenBy { it.id })
    private val naturalMatcher = NaturalIntentMatcher(clock)

    fun route(utterance: String): ResolvedIntent {
        val normalized = NormalizedText.of(utterance)
        if (normalized.isBlank()) return ResolvedIntent.Unhandled("empty utterance")

        // Stage 0A — Pass 1: exact normalized rules
        matchFirst(normalized)?.let { return it }

        // Stage 0A — Pass 2: conversational filler-stripped rules
        val stripped = UtterancePreprocessor.strip(normalized)
        if (stripped != null) {
            matchFirst(stripped)?.let { return it }
        }

        // Stage 0B — Pass 3: natural intent-scoring & anywhere-in-sentence slot extraction
        val naturalTarget = stripped ?: normalized
        naturalMatcher.match(naturalTarget)?.let { return it }

        val probeText = naturalTarget.text
        val domains = domainClassifier.classify(probeText)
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

    private fun matchFirst(normalized: NormalizedText): ResolvedIntent? {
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
        return null
    }

    fun ruleCount(): Int = ordered.size

    fun danglingToolIds(): List<String> =
        ordered.map { it.toolId }.distinct().filter { Catalog.byId[it] == null }.map { it.value }
}
