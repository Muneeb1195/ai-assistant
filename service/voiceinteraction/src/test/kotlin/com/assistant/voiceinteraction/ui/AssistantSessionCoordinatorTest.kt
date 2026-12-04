package com.assistant.voiceinteraction.ui

import com.assistant.common.Clock
import com.assistant.intent.IntentResolver
import com.assistant.model.ToolCall
import com.assistant.tools.ToolExecutor
import com.assistant.tools.ToolOutcome
import com.assistant.voiceinteraction.pipeline.CommandPipeline
import com.assistant.voiceinteraction.speech.SpeechInputPort
import com.assistant.voiceinteraction.speech.SpeechOutputPort
import com.assistant.voiceinteraction.speech.VoiceOption
import com.google.common.truth.Truth.assertThat
import java.time.LocalDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test

class AssistantSessionCoordinatorTest {

    private class FakeSpeechInput(
        override val isAvailable: Boolean = true,
        var micGranted: Boolean = true,
    ) : SpeechInputPort {
        var started = 0
        var stopped = 0
        override fun hasMicPermission(): Boolean = micGranted
        override fun start() { started++ }
        override fun stop() { stopped++ }
        override fun release() = Unit
    }

    private class FakeSpeechOutput : SpeechOutputPort {
        val spoken = mutableListOf<String>()
        override val ready: Boolean = true
        override fun setSpeechRate(rate: Float) = Unit
        override fun applyVoicePreference(voiceName: String?, allowOnline: Boolean) = Unit
        override fun availableVoices(): List<VoiceOption> = emptyList()
        override fun previewVoice(voiceName: String?) = Unit
        override fun speak(text: String) { spoken += text }
        override fun speakAppend(text: String) { spoken += text }
        override fun stop() = Unit
        override fun release() = Unit
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `coordinator routes Tier 0, speaks reply, and attaches Google chip on Escalated`() = runBlocking {
        val speechIn = FakeSpeechInput()
        val speechOut = FakeSpeechOutput()
        val executor = object : ToolExecutor {
            override suspend fun execute(call: ToolCall): ToolOutcome =
                ToolOutcome.Done(call.toolId.value, "Torch on")
        }
        val coordinator = AssistantSessionCoordinator(
            scope = scope,
            pipeline = CommandPipeline(
                resolver = IntentResolver(Clock.fixed(LocalDateTime.of(2026, 12, 5, 10, 0))),
                executor = executor,
            ),
            speechInput = speechIn,
            speechOutput = speechOut,
        )

        coordinator.submit("turn on flashlight")
        delay(50)
        assertThat(coordinator.state.value.exchanges).hasSize(1)
        assertThat(coordinator.state.value.exchanges.last().reply).isEqualTo("Torch on")
        assertThat(speechOut.spoken).contains("Torch on")

        coordinator.submit("explain quantum tunneling")
        delay(50)
        val esc = coordinator.state.value.exchanges.last()
        assertThat(esc.outcomeKind).isEqualTo(OutcomeKind.Escalated)
        assertThat(esc.suggestions).contains("Google explain quantum tunneling")
    }
}
