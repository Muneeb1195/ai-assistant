package com.assistant.llm

/**
 * What the assistant needs from a language model.
 *
 * ## This interface exists because of plan risk "LiteRT-LM API churn"
 *
 * The library is at v0.18 and has already shipped two generations of API in
 * the same artifact — a blocking `Engine`/`Session` pair
 * (`runPrefill`/`runDecode`/`generateContentStream`) and a newer
 * `Engine`/`Conversation` pair (`sendMessage`/`ToolManager`/
 * `automaticToolCalling`). Both compile into one jar. There is no guarantee
 * the one we pick is the one that survives.
 *
 * So nothing in `:service:voiceinteraction` or `:app` imports LiteRT-LM.
 * They talk to this. When the library moves, one file changes.
 *
 * ## The contract is narrow on purpose
 *
 * [complete] returns the full text, not a token stream. Token streaming is a
 * *presentation* feature and the cascade does not need it: Tier 1 returns a
 * tool call, not prose that a user is waiting to read. Adding a streaming
 * method later costs nothing at this boundary.
 */
interface LlmEngine {

    /** True once a model is loaded and [complete] can be called. */
    val isReady: Boolean

    /**
     * Generates a completion for [prompt], with the given generation limits.
     *
     * @param maxOutputTokens hard cap on generated tokens. Tier 1 emits a
     *   short tool call, so this is small; Tier 2 chat needs more.
     */
    suspend fun complete(prompt: String, maxOutputTokens: Int = 256): String

    /**
     * Runs a tool-calling turn: the model is given [tools] as its schema and
     * asked to respond to [prompt]. Implementations are free to use the
     * runtime's constrained decoding, but must return the model's raw output
     * text so the caller can log exactly what came back.
     */
    suspend fun callTools(prompt: String, tools: List<com.assistant.intent.registry.ToolDefinition>): ToolResult

    /** Frees native memory. Idempotent. */
    fun close()
}

/**
 * Outcome of a tool-calling turn.
 *
 * [arguments] is the model's raw argument JSON — deliberately *not* parsed
 * here. The tool layer owns parsing because it owns the validators; the
 * engine owns "what did the model say".
 */
sealed interface ToolResult {
    /**
     * The model chose a tool and emitted arguments for it.
     *
     * [arguments] is the model's parsed argument map (values nullable, because a
         * JSON null is a legal value and the library types it that way), kept as-is rather
     * than re-serialised to a JSON string — [OpenApiToolBridge.toArgs] owns
     * turning it into `Arg`s so the engine never sees tool internals.
     */
    data class Called(val toolId: String, val arguments: Map<String, Any?>) : ToolResult

    /** The model answered in prose instead of calling a tool. */
    data class Answered(val text: String) : ToolResult

    /** The model called a tool that was not in the supplied schema. */
    data class UnknownTool(val toolId: String, val arguments: Map<String, Any?>) : ToolResult
}
