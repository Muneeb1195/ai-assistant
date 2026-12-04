package com.assistant.intent.routing

import com.assistant.common.NormalizedText
import com.assistant.model.Arg
import com.assistant.model.ToolId

/** What a rule's extractor concluded about a match. */
sealed interface RuleOutcome {

    /** The tool call is fully specified. */
    data class Filled(
        val args: Map<String, Arg>,
        val confidence: Float,
    ) : RuleOutcome

    /**
     * The tool is identified but the utterance doesn't contain a required slot.
     * The session layer asks a follow-up; we never fill the slot ourselves.
     */
    data class Incomplete(
        val present: Map<String, Arg>,
        val missing: List<String>,
    ) : RuleOutcome
}

/**
 * One deterministic Tier 0 rule: a pattern, a target tool, and an extractor.
 *
 * Returning `null` from [extract] means "this pattern matched but the
 * utterance isn't really this" — the router then moves on to the next rule
 * rather than producing a bad call. That escape hatch is what lets rules be
 * written greedily and safely.
 */
class RoutingRule(
    val id: String,
    val regex: Regex,
    val toolId: ToolId,
    /** Higher is tried first. Specific rules must outrank generic ones. */
    val priority: Int = 0,
    /**
     * Confidence lives on [RuleOutcome.Filled], not here: an extractor knows
     * better than a pattern how sure it is once it has seen the slots. A
     * rule-level default would silently disagree with what the extractor
     * returns, so there deliberately isn't one.
     */
    val extract: (NormalizedText, MatchResult) -> RuleOutcome?,
) {
    fun match(normalized: NormalizedText): RuleOutcome? =
        regex.find(normalized.text)?.let { extract(normalized, it) }
}
