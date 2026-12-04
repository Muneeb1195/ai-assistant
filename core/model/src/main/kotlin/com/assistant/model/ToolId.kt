package com.assistant.model

/**
 * Strongly-typed identifier for a tool in the catalog.
 *
 * Kept as an inline value class so call sites can't accidentally swap a tool
 * name for a slot name or an utterance, while still being zero-cost at the
 * call boundary and trivially serialisable for the Phase 3 JSON schemas.
 */
@kotlinx.serialization.Serializable
@JvmInline
value class ToolId(val value: String) {
    override fun toString(): String = value
}

/**
 * The coarse domain a tool belongs to.
 *
 * This taxonomy exists for one specific reason: **tool-schema subsetting**.
 * The prebuilt FunctionGemma model has a 1024-token KV cache, and a full
 * ~25-tool schema would blow the prefill budget (see the plan's prefill-cost
 * table). Grouping by domain lets Phase 3 send only the ~5–10 tools relevant
 * to an utterance, keeping TTFT near the published 0.3 s benchmark instead of
 * the 2–5 s it would otherwise take.
 */
@kotlinx.serialization.Serializable
enum class ToolDomain {
    TIME,
    MESSAGE,
    CALL,
    NAVIGATION,
    MEDIA,
    APP,
    DEVICE,
    CONNECTIVITY,
    NOTIFICATIONS,
    QUERY,
}

/** Which tier of the cascade produced a resolution. */
@kotlinx.serialization.Serializable
enum class RoutingTier {
    /** Tier 0 — deterministic regex/grammar router. No ML, sub-50 ms. */
    DETERMINISTIC,

    /** Tier 1 — FunctionGemma 270M INT8 function calling. */
    FUNCTION_CALLING,

    /** Tier 2 — Gemma chat model. */
    CHAT_MODEL,

    /** Tier 3 — cloud brain, only when the user opts in. */
    CLOUD,
}
