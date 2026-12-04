package com.assistant.voiceinteraction

import com.assistant.llm.EngineBackendKind
import com.assistant.llm.LlmEngine
import com.assistant.voiceinteraction.pipeline.ChatHandler
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class AssistantRuntimeTest {

    private class ClosingEngine : LlmEngine {
        override val isReady: Boolean = true
        override val backendKind: EngineBackendKind = EngineBackendKind.GPU
        override val modelLabel: String = "Gemma GPU"
        var closed = false
            private set

        override suspend fun complete(prompt: String, maxOutputTokens: Int): String = ""
        override fun close() {
            closed = true
        }
    }

    @Test
    fun `releaseModels closes the AI engine and clears ref`() {
        val engine = ClosingEngine()
        AssistantRuntime.installAi(ChatHandler(engine), "Gemma GPU")
        assertThat(AssistantRuntime.ai).isNotNull()

        AssistantRuntime.releaseModels()

        assertThat(engine.closed).isTrue()
        assertThat(AssistantRuntime.ai).isNull()
        assertThat(AssistantRuntime.aiModelLabel).isEqualTo("Gemma GPU")
    }

    @Test
    fun `releaseModels with nothing installed does not fail`() {
        AssistantRuntime.releaseModels()
        assertThat(AssistantRuntime.ai).isNull()
    }
}
