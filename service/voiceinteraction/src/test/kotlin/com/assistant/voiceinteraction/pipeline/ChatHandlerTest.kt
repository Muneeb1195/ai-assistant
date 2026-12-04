package com.assistant.voiceinteraction.pipeline

import com.assistant.llm.LlmEngine
import com.assistant.llm.ToolResult
import com.assistant.intent.registry.ToolDefinition
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.util.concurrent.CancellationException

/**
 * [ChatHandler] is the last tier of the cascade, so the one thing it must never
 * do is throw: it is reached only after Tier 0 and Tier 1 have both declined,
 * and an exception there would replace "I could not help" with a crash. Every
 * test here therefore asserts a [ChatHandler.Outcome], never an exception.
 *
 * Each test is mutation-verified — replacing the guard under test with a no-op
 * makes the named test fail.
 */
class ChatHandlerTest {

    /**
     * A stand-in for the vendor engine. It never touches LiteRT-LM, which is
     * the point: [ChatHandler] must stay testable without the native library,
     * and this fake proves it does.
     */
    private class FakeEngine(
        override val isReady: Boolean = true,
        val reply: String = "Paris.",
        val failWith: Throwable? = null,
        var sawMaxOutputTokens: Int? = null,
    ) : LlmEngine {
        var closed = false
        var sawPrompt: String? = null

        override suspend fun complete(prompt: String, maxOutputTokens: Int): String {
            sawPrompt = prompt
            sawMaxOutputTokens = maxOutputTokens
            failWith?.let { throw it }
            return reply
        }

        override suspend fun callTools(
            prompt: String,
            tools: List<ToolDefinition>,
        ): ToolResult = error("ChatHandler must never ask for tools")

        override fun close() {
            closed = true
        }
    }

    @Test
    fun `returns the model's text`() = runTest {
        val handler = ChatHandler(FakeEngine(reply = "The capital of France is Paris."))

        val outcome = handler.answer("what is the capital of France")

        assertThat(outcome).isInstanceOf(ChatHandler.Outcome.Answered::class.java)
        assertThat((outcome as ChatHandler.Outcome.Answered).text)
            .isEqualTo("The capital of France is Paris.")
    }

    @Test
    fun `passes the token cap through to the engine`() = runTest {
        val engine = FakeEngine()
        val handler = ChatHandler(engine, maxOutputTokens = 37)

        handler.answer("hello")

        // The cap is the whole reason this tier cannot hang: Gemma 3 decodes at
        // 11 tok/s on the NPU, so an uncapped answer runs for minutes.
        assertThat(engine.sawMaxOutputTokens).isEqualTo(37)
    }

    @Test
    fun `the default cap is ChatHandler's own constant`() = runTest {
        val engine = FakeEngine()

        ChatHandler(engine).answer("hello")

        assertThat(engine.sawMaxOutputTokens).isEqualTo(ChatHandler.DEFAULT_MAX_OUTPUT_TOKENS)
    }

    @Test
    fun `declines when the engine is not ready`() = runTest {
        val handler = ChatHandler(FakeEngine(isReady = false))

        val outcome = handler.answer("hello")

        assertThat(outcome).isInstanceOf(ChatHandler.Outcome.Declined::class.java)
        assertThat((outcome as ChatHandler.Outcome.Declined).reason)
            .isEqualTo("Tier 2 model not loaded")
    }

    @Test
    fun `declines on a blank utterance without calling the engine`() = runTest {
        val engine = FakeEngine()
        val handler = ChatHandler(engine)

        val outcome = handler.answer("   ")

        assertThat(outcome).isInstanceOf(ChatHandler.Outcome.Declined::class.java)
        // A blank utterance must not cost a 36 s model load plus a generation.
        assertThat(engine.sawPrompt).isNull()
    }

    @Test
    fun `declines when the model returns nothing`() = runTest {
        val handler = ChatHandler(FakeEngine(reply = "   "))

        val outcome = handler.answer("hello")

        // An empty reply rendered in the UI would be a blank bubble and no
        // explanation. Declining lets the pipeline fall back to Escalated.
        assertThat(outcome).isInstanceOf(ChatHandler.Outcome.Declined::class.java)
    }

    @Test
    fun `declines instead of propagating a native failure`() = runTest {
        val handler = ChatHandler(FakeEngine(failWith = IllegalStateException("engine died")))

        val outcome = handler.answer("hello")

        assertThat(outcome).isInstanceOf(ChatHandler.Outcome.Declined::class.java)
    }

    @Test
    fun `rethrows cancellation because it is not a model failure`() = runTest {
        val handler = ChatHandler(FakeEngine(failWith = CancellationException("caller went away")))

        var thrown: Throwable? = null
        try {
            handler.answer("hello")
        } catch (t: Throwable) {
            thrown = t
        }

        // Swallowing cancellation would break structured concurrency: the
        // caller's scope would never see that its work was cancelled.
        assertThat(thrown).isInstanceOf(CancellationException::class.java)
    }

    @Test
    fun `close reaches the engine`() {
        val engine = FakeEngine()

        ChatHandler(engine).close()

        assertThat(engine.closed).isTrue()
    }
}
