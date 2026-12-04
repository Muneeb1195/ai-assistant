package com.assistant.intent.tools

import com.assistant.intent.registry.ParamType
import com.assistant.intent.registry.ToolDefinition

/**
 * Exports the tool catalog as the JSON schema that LiteRT-LM sends to
 * FunctionGemma as prefill.
 *
 * ## Why this exists as a separate, hand-written thing
 *
 * Prefill length is the single biggest latency cost in the whole system
 * (see plan §7). The full 22-tool catalog serialises to roughly 2,000 prefill
 * tokens; at 1,700 tok/s on an S25 Ultra that alone is over a second of
 * time-to-first-token, and the Pixel 8's Tensor G3 is measurably slower than
 * that. So the schema is not a serialisation detail — **it is the thing we
 * tune**, and [forDomains] is the primary tuning knob.
 *
 * The JSON is hand-assembled rather than derived from a serialization
 * library for two reasons that matter:
 *
 * 1. **Byte-for-byte determinism.** Token budgets are estimated from the
 *    string length (see [estimateTokens]), so any change in pretty-printing
 *    or key ordering is a real regression we want to catch in a unit test.
 * 2. **No compact-vs-pretty ambiguity.** Newlines and indentation inside a
 *    JSON string literal are *not* whitespace to a tokenizer — they are
 *    literal tokens. Pretty-printed schema would inflate the bill for zero
 *    semantic gain.
 *
 * ## Subsetting is a correctness requirement, not an optimisation
 *
 * [Domains] produces the slice. The cascade should send FunctionGemma only
 * the domains the [com.assistant.intent.domain.DomainClassifier] believes are
 * in play. This is what keeps a function-calling turn near the 0.3 s TTFT of
 * Google's published benchmark rather than drifting into multi-second
 * territory, and it is why the plan treats it as a first-class requirement.
 */
object ToolSchema {

    /**
     * JSON type keyword for each declared parameter type.
     *
     * TIME and DURATION stay strings rather than becoming numbers or structured
     * objects on purpose. FunctionGemma is 270M — a parameterised relational
     * type ("Recurring(=|-|_|--)FREQ(TIMES|=)COUNT") is a generation trap at
     * this size, and "7:30am" / "in 20 minutes" are what people actually say.
     * Parsing them back into [com.assistant.model.TimePoint] is the tool
     * layer's job, where we have real parsers and tests.
     */
    fun jsonType(type: ParamType): String = when (type) {
        ParamType.STRING -> "string"
        ParamType.NUMBER -> "number"
        ParamType.BOOLEAN -> "boolean"
        ParamType.TIME -> "string"
        ParamType.DURATION -> "string"
        ParamType.STRING_ARRAY -> "array"
    }

    /**
     * The per-tool schema block.
     *
     * [description] is emitted verbatim because it is prompt weight, not
     * documentation — see [ParamSpec.description] in the catalog.
     */
    fun toolBlock(tool: ToolDefinition): String {
        val props = tool.params.joinToString(",") { p ->
            val base = StringBuilder()
            base.append("\"").append(p.name).append("\":{")
            base.append("\"type\":\"").append(jsonType(p.type)).append("\"")
            base.append(",\"description\":\"").append(escape(p.description)).append("\"")
            if (p.type == ParamType.STRING_ARRAY) {
                base.append(",\"items\":{\"type\":\"string\"}")
            }
            base.append("}")
            base.toString()
        }
        val required = tool.requiredParams.joinToString(",") { "\"$it\"" }

        return buildString {
            append("{")
            append("\"name\":\"").append(escape(tool.id.value)).append("\",")
            append("\"description\":\"").append(escape(tool.description)).append("\",")
            append("\"parameters\":{")
            append("\"type\":\"object\",")
            append("\"properties\":{").append(props).append("},")
            append("\"required\":[").append(required).append("]")
            append("}}")
        }
    }

    /**
     * The full tool list for [tools], in catalog order.
     *
     * Sorted deterministically by id so the same set always produces the same
     * bytes — subsetting must not perturb the ordering of the remainder, or a
     * golden test that asserts "adding a domain only adds bytes" fails.
     */
    fun forTools(tools: List<ToolDefinition>): String =
        tools.sortedBy { it.id.value }.joinToString(",", "[", "]") { toolBlock(it) }

    /** Subset for a set of domains. Empty set → empty array, not all tools. */
    fun forDomains(tools: List<ToolDefinition>, domains: Set<com.assistant.model.ToolDomain>): String =
        forTools(tools.filter { it.domain in domains })

    /**
     * Rough token estimate for [json].
     *
     * ~4 characters per token is the standard English heuristic and is good
     * enough to make a *prefill budget* decision with, which is all we need —
     * the cascade compares this against a budget, it does not bill anyone.
     *
     * Deliberately crude and public so a test can assert the budget holds
     * without pulling a tokenizer into the module.
     */
    fun estimateTokens(json: String): Int = (json.length + 3) / 4

    /**
     * Escapes a string for embedding in a JSON string literal.
     *
     * The catalog is our own source and its descriptions are hand-written, but
     * quotes and backslashes have already appeared in real parameter prose
     * ("the word \"for\""), so this is not defensive theatre — it is the
     * difference between a schema that parses and a model that silently
     * receives truncated tool descriptions.
     */
    fun escape(raw: String): String = buildString(raw.length + 8) {
        for (c in raw) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
        }
    }
}
