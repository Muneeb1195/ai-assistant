package com.assistant.voiceinteraction

import com.assistant.common.Clock
import com.assistant.intent.registry.ToolDefinition
import com.assistant.llm.LlmEngine
import com.assistant.llm.ToolResult
import com.assistant.voiceinteraction.pipeline.ChatHandler
import com.assistant.voiceinteraction.pipeline.Tier1Handler
import com.google.common.truth.Truth.assertThat
import java.time.LocalDateTime
import org.junit.Test

/**
 * Tests for [AssistantRuntime.releaseModels].
 *
 * The property: backgrounding frees both engines, and the refs read null
 * afterwards so the cascade degrades instead of touching a closed engine.
 * Model paths are kept — the files are still staged, only residents are gone.
 */
class AssistantRuntimeTest {

    private val clock: Clock = Clock.fixed(LocalDateTime.of(2026, 10, 12, 14, 30))

    private class ClosingEngine : LlmEngine {
        override val isReady: Boolean = true
        var closed = false
            private set

        override suspend fun complete(prompt: String, maxOutputTokens: Int): String = ""
        override suspend fun callTools(prompt: String, tools: List<ToolDefinition>): ToolResult =
            error("not needed here")
        override fun close() {
            closed = true
        }
    }

    @Test
    fun `releaseModels closes both engines and forgets them`() {
        val tier1Engine = ClosingEngine()
        val tier2Engine = ClosingEngine()
        AssistantRuntime.installTier1(Tier1Handler(engine = tier1Engine, clock = clock), "/models/t1.litertlm")
        AssistantRuntime.installTier2(ChatHandler(engine = tier2Engine), "/models/t2.litertlm")
        assertThat(AssistantRuntime.isTier1Ready).isTrue()
        assertThat(AssistantRuntime.tier2).isNotNull()

        AssistantRuntime.releaseModels()

        assertThat(tier1Engine.closed).isTrue()
        assertThat(tier2Engine.closed).isTrue()
        assertThat(AssistantRuntime.isTier1Ready).isFalse()
        assertThat(AssistantRuntime.tier2).isNull()
        assertThat(AssistantRuntime.tier1ModelPath).isEqualTo("/models/t1.litertlm")
        assertThat(AssistantRuntime.tier2ModelPath).isEqualTo("/models/t2.litertlm")
    }

    @Test
    fun `releaseModels with nothing installed does not fail`() {
        AssistantRuntime.releaseModels()

        assertThat(AssistantRuntime.isTier1Ready).isFalse()
        assertThat(AssistantRuntime.tier2).isNull()
    }
}
