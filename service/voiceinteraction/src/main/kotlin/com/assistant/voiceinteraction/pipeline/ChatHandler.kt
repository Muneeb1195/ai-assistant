package com.assistant.voiceinteraction.pipeline

import com.assistant.llm.LlmEngine
import timber.log.Timber

/**
 * Tier 2 of the cascade: the general chat model, reached only when the
 * deterministic router declines *and* [Tier1Handler] declines too.
 *
 * Tier 2 runs last on purpose. The tiers above it are cheap, deterministic and
 * exact — a regex router costs microseconds and never invents a tool, and a 270M
 * function-calling model constrained to a 6-tool slice answers in about a second.
 * A chat model is the most expensive thing in the cascade and the least
 * constrained, so it must not be reached until both cheaper tiers have declined.
 *
 * This class deliberately holds an [LlmEngine] and nothing else. It must not
 * import `com.google.ai.edge.litertlm` — that is [com.assistant.llm]'s job, and
 * keeping the vendor library behind the interface is what lets the whole tier be
 * tested on a fake engine.
 *
 * Streaming is deliberately **not** offered. [LlmEngine] has no streaming API, and
 * adding one would mean widening the interface for a single caller. The
 * consequence is that the UI shows nothing until the answer is complete; at the
 * default cap that is a few seconds, and the cap is the reason it is not minutes.
 */
class ChatHandler(
    private val engine: LlmEngine,
    private val maxOutputTokens: Int = DEFAULT_MAX_OUTPUT_TOKENS,
) {
    /** A resolved substitute for the router's escalation. */
    sealed interface Outcome {
        data class Answered(val text: String) : Outcome
        data class Declined(val reason: String) : Outcome
    }

    /**
     * One chat attempt.
     *
     * Never throws. A missing model, a blank utterance, a native failure and an
     * empty reply all arrive as [Outcome.Declined] with a reason, so the caller
     * can fall through to "I can't help with that" instead of unwinding a
     * coroutine out of the pipeline.
     */
    suspend fun answer(utterance: String): Outcome {
        if (!engine.isReady) return Outcome.Declined("Tier 2 model not loaded")
        if (utterance.isBlank()) return Outcome.Declined("empty utterance")

        val text = try {
            engine.complete(utterance.trim(), maxOutputTokens)
        } catch (e: Throwable) {
            // Cancellation must propagate; everything else is a decline.
            if (e is kotlinx.coroutines.CancellationException) throw e
            return Outcome.Declined("chat engine failed: ${e.message ?: e::class.java.simpleName}")
        }

        if (text.isBlank()) return Outcome.Declined("chat model returned nothing")

        // Log the answer, not just the fact that one arrived. An empty or
        // off-distribution reply looks identical to a good one from the outside,
        // and this is the only place the text is visible.
        Timber.i("Tier 2 answered (%d chars, cap %d tokens): %s", text.length, maxOutputTokens, text)
        return Outcome.Answered(text)
    }

    /**
     * Releases the engine's native handle. Safe to call more than once, and safe
     * on a handler whose model never loaded — [LlmEngine.close] is written to
     * tolerate that.
     */
    fun close() {
        engine.close()
    }

    companion object {
        /**
         * Cap on generated tokens.
         *
         * This number is arithmetic, not taste. The NPU decode rate for Gemma 3 is
         * **11.0 tok/s**, so every token costs ~90 ms of waiting:
         * 64 → ~6 s · 128 → ~12 s · 256 → ~23 s · uncapped → minutes, and an
         * uncapped generation looks exactly like a hung app.
         *
         * 128 tokens is roughly two short paragraphs, which is enough for "what is
         * the capital of France" and for the follow-ups a voice user actually
         * asks. Callers that want a longer answer pass a bigger cap and accept a
         * longer wait; see [ChatHandler].
         */
        const val DEFAULT_MAX_OUTPUT_TOKENS = 128
    }
}
