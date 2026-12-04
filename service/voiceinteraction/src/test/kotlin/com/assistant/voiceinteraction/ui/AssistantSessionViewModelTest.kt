package com.assistant.voiceinteraction.ui

import android.app.Application
import android.os.Looper
import com.assistant.common.Clock
import com.assistant.intent.IntentResolver
import com.assistant.intent.registry.ToolDefinition
import com.assistant.llm.LlmEngine
import com.assistant.llm.ToolResult
import com.assistant.model.ToolCall
import com.assistant.tools.IntentToolExecutor
import com.assistant.tools.ToolExecutor
import com.assistant.tools.ToolOutcome
import com.assistant.voiceinteraction.AssistantRuntime
import com.assistant.voiceinteraction.pipeline.ChatHandler
import com.assistant.voiceinteraction.pipeline.Tier1Handler
import android.content.Intent
import com.assistant.model.Arg
import com.assistant.model.RoutingTier
import com.assistant.model.ToolId
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.LocalDateTime

/**
 * The regression test for the wiring gap the device found and the unit suite
 * could not.
 *
 * `CommandPipeline`'s third parameter — the Tier 1 handler — defaults to
 * `null`. A call site that forgets it compiles clean, warns about nothing, and
 * silently degrades every escalation to `Escalated`. That is exactly what
 * happened to the voice session: the typed playground passed the handler, the
 * session's own `CommandPipeline` did not, and the 198 green tests never
 * noticed because a green build says nothing about a missing argument.
 *
 * So the assertion here is not "the pipeline has a tier1 field" — it is that
 * an utterance the router declines actually reaches the model. Drop the
 * argument again and `engine.calls` stays 0.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@LooperMode(LooperMode.Mode.PAUSED)
class AssistantSessionViewModelTest {

    private val clock: Clock = Clock.fixed(LocalDateTime.of(2026, 10, 12, 14, 30))

    private val resolver = IntentResolver(clock = clock)

    private val executor = RecordingExecutor()

    private val engine = RecordingEngine()

    @Before
    fun installRuntime() {
        AssistantRuntime.install(resolver = resolver, executor = executor)
        AssistantRuntime.installTier1(
            handler = Tier1Handler(engine = engine, clock = clock),
            modelPath = "/models/mobile-actions_q8_ekv1024.litertlm",
        )
    }

    @Test
    fun `spoken escalation reaches the tier 1 model`() {
        val viewModel = AssistantSessionViewModel(RuntimeEnvironment.getApplication())

        // "signal mum I am on my way" is the shape used in CommandPipelineTest:
        // a MESSAGE keyword that opens no routing rule, so Tier 0 must decline.
        viewModel.submit("signal mum I am on my way")
        idle()

        assertThat(engine.calls).isEqualTo(1)
    }

    /**
     * Tier 2 must reach the UI as the model's own words, labelled as chat.
     *
     * Tier 2 is read from [AssistantRuntime] at ViewModel *construction*, not per
     * turn — a hazard the runtime KDoc records, because reading it late compiles
     * clean and silently degrades every answer. So the handler is installed
     * before the ViewModel is built, and the assertions are on
     * [AssistantSessionViewModel.state] rather than on any log line.
     */
    @Test
    fun `a chat answer reaches the ui labelled as tier 2`() {
        val chat = RecordingChatEngine()
        AssistantRuntime.installTier2(
            handler = ChatHandler(engine = chat),
            modelPath = "/models/Gemma3-1B-IT_int4hadamard_aot_ekv4096_G3.litertlm",
        )
        val viewModel = AssistantSessionViewModel(RuntimeEnvironment.getApplication())

        // The same utterance CommandPipelineTest uses: a MESSAGE keyword that
        // opens no routing rule, so Tier 0 declines and Tier 1 is given tools.
        viewModel.submit("signal mum I am on my way")
        idle()

        assertThat(chat.chats).isEqualTo(1)
        val exchange = viewModel.state.value.exchanges.last()
        assertThat(exchange.reply).isEqualTo("Paris is the capital of France.")
        assertThat(exchange.outcomeKind).isEqualTo(OutcomeKind.Chat)
        assertThat(exchange.tier).isEqualTo(RoutingTier.CHAT_MODEL)
        // The trace must not borrow the "rule … · confidence%" shape: no rule
        // fired and no tool ran, so claiming a rule would be a lie.
        assertThat(exchange.trace).contains("chat")
        assertThat(exchange.trace).doesNotContain("rule")
    }

    /**
     * A Tier 2 that declines must not be reported as an answer.
     *
     * Deliberately driven by a not-ready engine rather than by an absent Tier 2,
     * so the result does not depend on test order: [AssistantRuntime] is
     * process-wide and a sibling test installs a working Tier 2.
     */
    @Test
    fun `a tier 2 decline is reported as escalated, not as an answer`() {
        AssistantRuntime.installTier2(
            handler = ChatHandler(engine = RecordingChatEngine(isReady = false)),
            modelPath = "/models/Gemma3-1B-IT_int4hadamard_aot_ekv4096_G3.litertlm",
        )
        val viewModel = AssistantSessionViewModel(RuntimeEnvironment.getApplication())

        viewModel.submit("signal mum I am on my way")
        idle()

        val exchange = viewModel.state.value.exchanges.last()
        assertThat(exchange.outcomeKind).isEqualTo(OutcomeKind.Escalated)
        assertThat(exchange.reply).doesNotContain("Paris")
    }

    @Test
    fun `spoken utterance the router answers never consults the model`() {
        val viewModel = AssistantSessionViewModel(RuntimeEnvironment.getApplication())

        viewModel.submit("set an alarm for 7am")
        idle()

        assertThat(engine.calls).isEqualTo(0)
    }

    /**
     * A delegated tool must reach the UI as a launchable intent.
     *
     * This is the test that was missing while the feature was broken. The
     * pipeline correctly produced a [ToolOutcome.Delegate] carrying an
     * `AlarmClock` intent; the ViewModel read `result.spoken` and ignored
     * `result.outcome`; no Activity ever saw an intent; no alarm was ever set —
     * and the assistant spoke a success message every time.
     *
     * Asserting on `pendingIntent` rather than on the spoken text is the point:
     * the spoken text was always plausible, so testing it proved nothing.
     */
@Test
    fun `delegated tool publishes its intent for the activity to launch`() {
        val delegating = DelegatingExecutor()
        AssistantRuntime.install(resolver = resolver, executor = delegating)
        val viewModel = AssistantSessionViewModel(RuntimeEnvironment.getApplication())

        viewModel.submit("set an alarm for 7am")
        idle()

        assertThat(delegating.calls).isNotEmpty()
        val pending = viewModel.state.value.pendingIntent
        assertThat(pending).isNotNull()
        assertThat(pending!!.intent.type).isEqualTo("android.intent.extra.ALARM")
    }

    /**
     * The intent is a one-shot event: it must not survive consumption, or a
     * recomposition after rotation would relaunch the Clock app again.
     */
    @Test
    fun `consuming the pending intent clears it`() {
        val delegating = DelegatingExecutor()
        AssistantRuntime.install(resolver = resolver, executor = delegating)
        val viewModel = AssistantSessionViewModel(RuntimeEnvironment.getApplication())

        viewModel.submit("set an alarm for 7am")
        idle()
        assertThat(viewModel.state.value.pendingIntent).isNotNull()

        viewModel.consumePendingIntent()

        assertThat(viewModel.state.value.pendingIntent).isNull()
    }

    /**
     * Each delegate gets a fresh id, so the Activity's `LaunchedEffect` fires
     * again for a second alarm rather than being deduplicated against the first.
     */
    @Test
    fun `successive delegates carry distinct ids`() {
        val delegating = DelegatingExecutor()
        AssistantRuntime.install(resolver = resolver, executor = delegating)
        val viewModel = AssistantSessionViewModel(RuntimeEnvironment.getApplication())

        viewModel.submit("set an alarm for 7am")
        idle()
        val first = viewModel.state.value.pendingIntent?.id
        viewModel.consumePendingIntent()

        viewModel.submit("set an alarm for 9am")
        idle()
        val second = viewModel.state.value.pendingIntent?.id

        assertThat(first).isNotNull()
        assertThat(second).isNotNull()
        assertThat(second).isNotEqualTo(first)
    }

    /**
     * A non-delegating tool must not leave an intent behind — including after a
     * delegating one. A stale intent would launch the previous tool's screen on
     * an unrelated command.
     */
    @Test
    fun `a locally handled tool clears a previously delegated intent`() {
        val delegating = DelegatingExecutor()
        AssistantRuntime.install(resolver = resolver, executor = delegating)
        val viewModel = AssistantSessionViewModel(RuntimeEnvironment.getApplication())
        viewModel.submit("set an alarm for 7am")
        idle()
        assertThat(viewModel.state.value.pendingIntent).isNotNull()

        // Torch is Done, not Delegate: no intent should survive this turn.
        viewModel.submit("turn on the torch")
        idle()

        assertThat(viewModel.state.value.pendingIntent).isNull()
    }

    /**
     * `handleUtterance` dispatches into `viewModelScope`, so the assertion
     * needs the dispatcher to run before it can see anything. Nothing here
     * waits on real time — the model is a fake.
     */
    private fun idle() {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        org.robolectric.Robolectric.flushForegroundThreadScheduler()
    }

    /**
     * A stand-in for the Gemma 3 chat engine.
     *
     * [callTools] throws on purpose: Tier 2 is a chat tier, so asking it for a
     * tool call would mean the two tiers had been wired the wrong way round.
     */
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

        override suspend fun callTools(
            prompt: String,
            tools: List<ToolDefinition>,
        ): ToolResult = error("Tier 2 must never ask for tools")

        override fun close() = Unit
    }

    /** Records what the model was asked, so the test can see it was asked. */
    private class RecordingEngine : LlmEngine {
        var calls = 0
            private set

        override val isReady: Boolean = true

        override suspend fun complete(prompt: String, maxOutputTokens: Int): String {
            calls++
            return ""
        }

        override suspend fun callTools(
            prompt: String,
            tools: List<ToolDefinition>,
        ): ToolResult {
            calls++
            return ToolResult.Answered("I am just a language model")
        }

        override fun close() = Unit
    }

    private class RecordingExecutor : ToolExecutor {
        val calls = mutableListOf<ToolCall>()

        override suspend fun execute(call: ToolCall): ToolOutcome {
            calls += call
            return ToolOutcome.Done(toolId = call.toolId.value, message = "done")
        }
    }

    /**
     * Returns a [ToolOutcome.Delegate] the way [IntentToolExecutor] does for
     * alarms, timers, calls and SMS.
     *
     * The regression this guards is the reason it exists: for as long as the
     * ViewModel ignored the outcome, `set an alarm for 7am` spoke
     * "Setting an alarm for 7am" and did absolutely nothing. Every test above
     * still passed, because a `Done` outcome and a dropped `Delegate` are
     * indistinguishable from outside — the reply text looked right either way.
     */
    private class DelegatingExecutor : ToolExecutor {
        val calls = mutableListOf<ToolCall>()
        val intents = mutableListOf<Intent>()

        override suspend fun execute(call: ToolCall): ToolOutcome {
            calls += call
            // Only alarms delegate; everything else is local. That mirrors
            // IntentToolExecutor, and keeps the "stale intent" test honest:
            // `CommandPipeline` captures its executor at construction, so
            // swapping one in mid-test would not actually change behaviour.
            if (call.toolId != ToolId("time.alarm.set")) {
                return ToolOutcome.Done(call.toolId.value, "done")
            }
            val hour = (call.args["time"] as? Arg.Time)?.value?.hour ?: 7
            val intent = Intent(Intent.ACTION_INSERT).apply {
                type = "android.intent.extra.ALARM"
                putExtra(android.provider.AlarmClock.EXTRA_HOUR, hour)
            }
            intents += intent
            return ToolOutcome.Delegate(call.toolId.value, intent, "Setting an alarm")
        }
    }
}
