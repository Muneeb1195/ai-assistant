package com.assistant.voiceinteraction.pipeline

import com.assistant.llm.EngineBackendKind
import com.assistant.llm.LlmEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import timber.log.Timber

/**
 * Single unified AI tier: reached only when Tier 0 deterministic NLU declines (~10% of turns).
 *
 * Wraps any [LlmEngine] (LiteRT-LM GPU/CPU, AICore Gemini Nano, or BYO Cloud/Ollama API)
 * with live token streaming, cancellation safety, and never-throw decline semantics.
 */
class ChatHandler(
    private val engine: LlmEngine,
    private val maxOutputTokens: Int = DEFAULT_MAX_OUTPUT_TOKENS,
) {
    val isReady: Boolean get() = engine.isReady
    val backendKind: EngineBackendKind get() = engine.backendKind
    val modelLabel: String get() = engine.modelLabel

    sealed interface Outcome {
        data class Answered(val text: String) : Outcome
        data class Declined(val reason: String) : Outcome
    }

    sealed interface StreamEvent {
        data class Delta(val chunk: String, val accumulated: String) : StreamEvent
        data class Completed(val text: String) : StreamEvent
        data class Declined(val reason: String) : StreamEvent
    }

    fun streamAnswer(utterance: String): Flow<StreamEvent> = flow {
        if (!engine.isReady) {
            emit(StreamEvent.Declined("AI model not ready"))
            return@flow
        }
        val prompt = utterance.trim()
        if (prompt.isEmpty()) {
            emit(StreamEvent.Declined("empty utterance"))
            return@flow
        }

        val accumulated = StringBuilder()
        try {
            engine.streamComplete(prompt, maxOutputTokens).collect { chunk ->
                if (chunk.isNotEmpty()) {
                    accumulated.append(chunk)
                    emit(StreamEvent.Delta(chunk, accumulated.toString()))
                }
            }
        } catch (e: CancellationException) {
            engine.cancelGeneration()
            throw e
        } catch (e: Throwable) {
            Timber.w(e, "AI stream failed")
            emit(StreamEvent.Declined(e.message ?: e::class.java.simpleName))
            return@flow
        }

        val finalText = accumulated.toString().trim()
        if (finalText.isEmpty()) {
            emit(StreamEvent.Declined("AI model returned nothing"))
            return@flow
        }
        Timber.i("AI answered (%s, %d chars)", modelLabel, finalText.length)
        emit(StreamEvent.Completed(finalText))
    }

    suspend fun answer(utterance: String): Outcome {
        if (!engine.isReady) return Outcome.Declined("AI model not ready")
        if (utterance.isBlank()) return Outcome.Declined("empty utterance")

        val text = try {
            engine.complete(utterance.trim(), maxOutputTokens)
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            return Outcome.Declined("AI engine failed: ${e.message ?: e::class.java.simpleName}")
        }

        if (text.isBlank()) return Outcome.Declined("AI model returned nothing")
        Timber.i("AI answered (%s, %d chars)", modelLabel, text.length)
        return Outcome.Answered(text)
    }

    fun resetConversation() = engine.resetConversation()

    fun cancelGeneration() = engine.cancelGeneration()

    fun close() = engine.close()

    companion object {
        const val DEFAULT_MAX_OUTPUT_TOKENS = 512
    }
}
