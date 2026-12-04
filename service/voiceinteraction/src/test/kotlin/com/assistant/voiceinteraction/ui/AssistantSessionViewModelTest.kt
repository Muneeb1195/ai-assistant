package com.assistant.voiceinteraction.ui

import android.content.Intent
import android.os.Looper
import com.assistant.common.Clock
import com.assistant.intent.IntentResolver
import com.assistant.llm.LlmEngine
import com.assistant.model.Arg
import com.assistant.model.RoutingTier
import com.assistant.model.ToolCall
import com.assistant.model.ToolId
import com.assistant.tools.ToolExecutor
import com.assistant.tools.ToolOutcome
import com.assistant.voiceinteraction.AssistantRuntime
import com.assistant.voiceinteraction.pipeline.ChatHandler
import com.google.common.truth.Truth.assertThat
import java.time.LocalDateTime
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class AssistantSessionViewModelTest {

    private val clock: Clock = Clock.fixed(LocalDateTime.of(2026, 10, 12, 14, 30))
    private val resolver = IntentResolver(clock = clock)
    private val executor = RecordingExecutor()

    @Before
    fun installRuntime() {
        AssistantRuntime.releaseModels()
        AssistantRuntime.install(resolver = resolver, executor = executor)
    }

    @Test
    fun `chat answer reaches UI with markdown reply and chat outcome`() {
        val chat = RecordingChatEngine()
        AssistantRuntime.installAi(ChatHandler(chat), "Gemma GPU")
        val viewModel = AssistantSessionViewModel(RuntimeEnvironment.getApplication())

        viewModel.submit("what is the capital of France")
        idle()

        assertThat(chat.chats).isEqualTo(1)
        val exchange = viewModel.state.value.exchanges.last()
        assertThat(exchange.reply).isEqualTo("Paris is the capital of France.")
        assertThat(exchange.outcomeKind).isEqualTo(OutcomeKind.Chat)
        assertThat(exchange.tier).isEqualTo(RoutingTier.CHAT_MODEL)
    }

    @Test
    fun `unready AI reports escalated cleanly`() {
        AssistantRuntime.installAi(ChatHandler(RecordingChatEngine(isReady = false)), "Gemma GPU")
        val viewModel = AssistantSessionViewModel(RuntimeEnvironment.getApplication())

        viewModel.submit("explain quantum physics")
        idle()

        val exchange = viewModel.state.value.exchanges.last()
        assertThat(exchange.outcomeKind).isEqualTo(OutcomeKind.Escalated)
    }

    @Test
    fun `Tier 0 command populates rich card and never consults AI`() {
        val chat = RecordingChatEngine()
        AssistantRuntime.installAi(ChatHandler(chat), "Gemma GPU")
        val viewModel = AssistantSessionViewModel(RuntimeEnvironment.getApplication())

        viewModel.submit("set an alarm for 7am")
        idle()

        assertThat(chat.chats).isEqualTo(0)
        val exchange = viewModel.state.value.exchanges.last()
        assertThat(exchange.card).isNotNull()
        assertThat(exchange.card!!.title).isEqualTo("Alarm")
    }

    @Test
    fun `delegated tool publishes pending intent and consuming clears it`() {
        val delegating = DelegatingExecutor()
        AssistantRuntime.install(resolver = resolver, executor = delegating)
        val viewModel = AssistantSessionViewModel(RuntimeEnvironment.getApplication())

        viewModel.submit("set an alarm for 7am")
        idle()

        val pending = viewModel.state.value.pendingIntent
        assertThat(pending).isNotNull()
        assertThat(pending!!.intent.type).isEqualTo("android.intent.extra.ALARM")

        viewModel.consumePendingIntent()
        assertThat(viewModel.state.value.pendingIntent).isNull()
    }

    private fun idle() {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        Robolectric.flushForegroundThreadScheduler()
    }

    private class RecordingChatEngine(
        override val isReady: Boolean = true,
        private val reply: String = "Paris is the capital of France.",
    ) : LlmEngine {
        var chats = 0
            private set

        override suspend fun complete(prompt: String, maxOutputTokens: Int): String {
            chats++
            return reply
        }

        override fun close() = Unit
    }

    private class RecordingExecutor : ToolExecutor {
        val calls = mutableListOf<ToolCall>()
        override suspend fun execute(call: ToolCall): ToolOutcome {
            calls += call
            return ToolOutcome.Done(call.toolId.value, "done")
        }
    }

    private class DelegatingExecutor : ToolExecutor {
        override suspend fun execute(call: ToolCall): ToolOutcome {
            if (call.toolId != ToolId("time.alarm.set")) {
                return ToolOutcome.Done(call.toolId.value, "done")
            }
            val hour = (call.args["time"] as? Arg.Time)?.value?.hour ?: 7
            val intent = Intent(Intent.ACTION_INSERT).apply {
                type = "android.intent.extra.ALARM"
                putExtra(android.provider.AlarmClock.EXTRA_HOUR, hour)
            }
            return ToolOutcome.Delegate(call.toolId.value, intent, "Setting an alarm")
        }
    }
}
