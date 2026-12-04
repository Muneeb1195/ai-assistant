package com.assistant.model

/**
 * Outcome of executing a [ToolCall].
 *
 * Lives in the shared model because the cascade reports it back to the LLM in
 * Phase 3 (LiteRT-LM's automatic tool calling sends results back into the
 * conversation), and because the session layer needs it to drive confirmation
 * prompts.
 */
@kotlinx.serialization.Serializable
sealed interface ToolResult {
    @kotlinx.serialization.Serializable
    data class Success(
        val toolId: ToolId,
        /** Human-readable outcome, e.g. "Alarm set for 7am". */
        val message: String,
    ) : ToolResult

    @kotlinx.serialization.Serializable
    data class Failure(
        val toolId: ToolId,
        val reason: String,
        /** `true` when the user can fix it (grant a permission, enable WhatsApp). */
        val recoverable: Boolean = true,
    ) : ToolResult

    /**
     * The tool ran but needs the user to pick something first — a
     * disambiguation prompt, not an error.
     */
    @kotlinx.serialization.Serializable
    data class NeedsInput(
        val toolId: ToolId,
        val prompt: String,
    ) : ToolResult
}
