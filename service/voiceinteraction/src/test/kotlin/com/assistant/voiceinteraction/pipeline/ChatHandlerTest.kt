package com.assistant.voiceinteraction.pipeline

import com.assistant.llm.LlmEngine
import com.google.common.truth.Truth.assertThat
import java.util.concurrent.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Test

class ChatHandlerTest {

    private class FakeEngine(
        override val isReady: Boolean = true,
        val reply: String = "Paris.",
        val chunks: List<String>? = null,
        val failWith: Throwable? = null,
        var sawMaxOutputTokens: Int? = null,
    ) : LlmEngine {
        var closed = false
        var sawPrompt: String? = null

        override fun streamComplete(prompt: String, maxOutputTokens: Int): Flow<String> = flow {
            sawPrompt = prompt
            sawMaxOutputTokens = maxOutputTokens
            failWith?.let { throw it }
            val list = chunks ?: listOf(reply)
            list.forEach { emit(it) }
        }

        override suspend fun complete(prompt: String, maxOutputTokens: Int): String {
            sawPrompt = prompt
            sawMaxOutputTokens = maxOutputTokens
            failWith?.let { throw it }
            return reply
        }

        override fun close() {
            closed = true
        }
    }

    @Test
    fun `returns the model text`() = runTest {
        val handler = ChatHandler(FakeEngine(reply = "The capital of France is Paris."))
        val outcome = handler.answer("what is the capital of France")
        assertThat(outcome).isInstanceOf(ChatHandler.Outcome.Answered::class.java)
        assertThat((outcome as ChatHandler.Outcome.Answered).text).isEqualTo("The capital of France is Paris.")
    }

    @Test
    fun `streams deltas and emits final completed text`() = runTest {
        val handler = ChatHandler(FakeEngine(chunks = listOf("Hello ", "world!")))
        val events = mutableListOf<ChatHandler.StreamEvent>()
        handler.streamAnswer("hi").collect { events += it }

        assertThat(events).hasSize(3)
        assertThat((events[0] as ChatHandler.StreamEvent.Delta).accumulated).isEqualTo("Hello ")
        assertThat((events[1] as ChatHandler.StreamEvent.Delta).accumulated).isEqualTo("Hello world!")
        assertThat((events[2] as ChatHandler.StreamEvent.Completed).text).isEqualTo("Hello world!")
    }

    @Test
    fun `passes the token cap through to the engine`() = runTest {
        val engine = FakeEngine()
        ChatHandler(engine, maxOutputTokens = 37).answer("hello")
        assertThat(engine.sawMaxOutputTokens).isEqualTo(37)
    }

    @Test
    fun `declines when engine is not ready or blank utterance`() = runTest {
        assertThat(ChatHandler(FakeEngine(isReady = false)).answer("hello"))
            .isInstanceOf(ChatHandler.Outcome.Declined::class.java)

        val engine = FakeEngine()
        assertThat(ChatHandler(engine).answer("   "))
            .isInstanceOf(ChatHandler.Outcome.Declined::class.java)
        assertThat(engine.sawPrompt).isNull()
    }

    @Test
    fun `declines on native failure and rethrows cancellation`() = runTest {
        assertThat(ChatHandler(FakeEngine(failWith = IllegalStateException("boom"))).answer("hi"))
            .isInstanceOf(ChatHandler.Outcome.Declined::class.java)

        val thrown = runCatching {
            ChatHandler(FakeEngine(failWith = CancellationException("cancelled"))).answer("hi")
        }.exceptionOrNull()
        assertThat(thrown).isInstanceOf(CancellationException::class.java)
    }

    @Test
    fun `close reaches the engine`() {
        val engine = FakeEngine()
        ChatHandler(engine).close()
        assertThat(engine.closed).isTrue()
    }
}
