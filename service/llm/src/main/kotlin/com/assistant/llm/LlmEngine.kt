package com.assistant.llm

import com.assistant.intent.registry.ToolDefinition
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** Which execution backend is serving the active AI engine. */
enum class EngineBackendKind(val displayName: String) {
    NPU("NPU"),
    GPU("GPU"),
    CPU("CPU"),
    AICORE_GEMINI_NANO("Gemini Nano"),
    CLOUD_API("API"),
    NONE("Offline"),
}

/**
 * Narrow runtime boundary between the assistant and any language model backend
 * (LiteRT-LM GPU/CPU, ML Kit GenAI / AICore Gemini Nano, or BYO remote/local API).
 *
 * Nothing outside `:service:llm` imports LiteRT-LM or ML Kit GenAI directly.
 */
interface LlmEngine {

    /** True once the engine is initialized and ready to serve completions. */
    val isReady: Boolean

    /** Hardware or service backend backing this engine. */
    val backendKind: EngineBackendKind get() = EngineBackendKind.NONE

    /** Human-readable active model label for status pills and settings. */
    val modelLabel: String get() = backendKind.displayName

    /**
     * Streams incremental text deltas for [prompt].
     * Default implementation wraps [complete] for non-streaming fakes.
     */
    fun streamComplete(prompt: String, maxOutputTokens: Int = DEFAULT_MAX_OUTPUT_TOKENS): Flow<String> = flow {
        val text = complete(prompt, maxOutputTokens)
        if (text.isNotEmpty()) emit(text)
    }

    /** Generates a full completion for [prompt]. */
    suspend fun complete(prompt: String, maxOutputTokens: Int = DEFAULT_MAX_OUTPUT_TOKENS): String

    /** Optional tool-calling turn; defaults to plain prose answer. */
    suspend fun callTools(prompt: String, tools: List<ToolDefinition>): ToolResult =
        ToolResult.Answered(complete(prompt))

    /** Clears active multi-turn conversation history. */
    fun resetConversation() {}

    /** Best-effort cancellation of an in-flight generation. */
    fun cancelGeneration() {}

    /** Frees native or network resources. Idempotent. */
    fun close()

    companion object {
        const val DEFAULT_MAX_OUTPUT_TOKENS = 512
    }
}

sealed interface ToolResult {
    data class Called(val toolId: String, val arguments: Map<String, Any?>) : ToolResult
    data class Answered(val text: String) : ToolResult
    data class UnknownTool(val toolId: String, val arguments: Map<String, Any?>) : ToolResult
}
