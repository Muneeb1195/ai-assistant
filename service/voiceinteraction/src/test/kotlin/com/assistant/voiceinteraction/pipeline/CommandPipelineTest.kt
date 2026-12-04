package com.assistant.voiceinteraction.pipeline

import com.assistant.common.Clock
import com.assistant.intent.IntentResolver
import com.assistant.intent.registry.Catalog
import com.assistant.intent.registry.ToolDefinition
import com.assistant.llm.LlmEngine
import com.assistant.llm.ToolResult
import com.assistant.model.Arg
import com.assistant.model.ResolvedIntent
import com.assistant.model.RoutingTier
import com.assistant.model.ToolCall
import com.assistant.model.ToolId
import com.assistant.tools.ToolExecutor
import com.assistant.tools.ToolOutcome
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.time.LocalDateTime

/**
 * Ordering tests for the cascade.
 *
 * The UI renders only the winning tier's line, so "Tier 1 handled it" and
 * "Tier 0 handled it after Tier 1 gave up" look identical from a screenshot —
 * and the wrong ordering is invisible until a user notices the latency. These
 * assertions pin the three properties that the on-device runs verified by log
 * line and can no longer be re-verified without a phone:
 *
 *  1. Tier 0's answers are never bought with a model call.
 *  2. Tier 1 runs *only* where the router declined, and its win is attributed
 *     to itself (`tier = FUNCTION_CALLING`, `ruleId = "tier1/…"`) rather than
 *     impersonating a regex rule.
 *  3. A Tier 1 tool call that would arrive half-filled never executes.
 *
 * The third is the one that costs the most to get wrong: a tool fired with a
 * missing required arg does something the user did not ask for.
 */
class CommandPipelineTest {

    /**
     * An utterance Tier 0 must decline but Tier 1 can still route.
     *
     * "text mum I am on my way" is the obvious choice and is wrong: it matches
     * the `message/text-short` rule at 0.93 confidence, so Tier 0 answers and
     * these tests would be asserting Tier 1 behaviour on a turn Tier 1 never
     * sees. `signal` is a MESSAGE keyword for the [DomainClassifier] and opens
     * no routing rule, so the router declines while the slice stays scoped.
     */
    private val ESCALATING = "signal mum I am on my way"

    private val clock: Clock = Clock.fixed(LocalDateTime.of(2026, 10, 12, 14, 30))

    private val executor = RecordingExecutor()

    /** The model's answer for the next Tier 1 turn; overridden per test. */
    private class FakeEngine : LlmEngine {
        var ready: Boolean = true
        var result: ToolResult = ToolResult.Answered("I am just a language model")
        var calls: Int = 0
            private set
        var lastTools: List<ToolDefinition> = emptyList()
            private set

        override val isReady: Boolean get() = ready

        override suspend fun complete(prompt: String, maxOutputTokens: Int): String = ""

        override suspend fun callTools(
            prompt: String,
            tools: List<ToolDefinition>,
        ): ToolResult {
            calls++
            lastTools = tools
            return result
        }

        override fun close() {}
    }

    private class RecordingExecutor : ToolExecutor {
        val calls = mutableListOf<ToolCall>()

        override suspend fun execute(call: ToolCall): ToolOutcome {
            calls += call
            return ToolOutcome.Done(toolId = call.toolId.value, message = "done")
        }
    }

    private fun pipeline(tier1: Tier1Handler? = null, tier2: ChatHandler? = null) = CommandPipeline(
        resolver = IntentResolver(clock = clock),
        executor = executor,
        tier1 = { tier1 },
        tier2 = { tier2 },
    )

    /** An engine for Tier 2: never asks for tools, returns a fixed reply. */
    private class FakeChatEngine(
        override val isReady: Boolean = true,
        private val reply: String = "Paris.",
    ) : LlmEngine {
        var chats: Int = 0
            private set

        override suspend fun complete(prompt: String, maxOutputTokens: Int): String {
            chats++
            return reply
        }

        override suspend fun callTools(
            prompt: String,
            tools: List<ToolDefinition>,
        ): ToolResult = error("Tier 2 must never ask for tools")

        override fun close() {}
    }

    // ---- Tier 2 ordering -------------------------------------------------------
    // The cascade must reach the chat model LAST: only after the router declined
    // AND Tier 1 declined. A cheap win must never buy a 36 s model load.

    @Test
    fun `Tier 2 answers when both cheaper tiers decline`() = runBlockingFor {
        val chat = FakeChatEngine(reply = "The capital of France is Paris.")

        val result = pipeline(tier1 = handler(FakeEngine()), tier2 = ChatHandler(chat)).handle(ESCALATING)

        assertThat(result).isInstanceOf(CommandResult.Chat::class.java)
        assertThat((result as CommandResult.Chat).text).isEqualTo("The capital of France is Paris.")
        assertThat(result.utterance).isEqualTo(ESCALATING)
        assertThat(chat.chats).isEqualTo(1)
    }

    /**
     * The domain gate, measured on device 2026-10-15.
     *
     * "what is the capital of France" escalates with an EMPTY domain set - the
     * router matched nothing. Tier 1 was previously handed a broad default
     * slice, hallucinated `time.alarm.set {time=24h}` (24h appears nowhere in
     * the utterance; it came from the tool's own parameter description), and
     * because `Tier1Handler.Outcome.Action` is terminal Tier 2 was never
     * consulted. The assistant set a 24-hour alarm instead of answering.
     *
     * The assertion that matters is `calls == 0`: it proves Tier 1 was not
     * merely overruled, it was never given the opportunity.
     */
    @Test
    fun `an escalation with no domain never reaches Tier 1`() = runBlockingFor {
        val engine = FakeEngine()
        val chat = FakeChatEngine(reply = "Paris.")

        val result = pipeline(tier1 = handler(engine), tier2 = ChatHandler(chat))
            .handle("what is the capital of France")

        assertThat(engine.calls).isEqualTo(0)
        assertThat(result).isInstanceOf(CommandResult.Chat::class.java)
        assertThat(chat.chats).isEqualTo(1)
    }

    /** With no Tier 2 to catch it, an empty-domain escalation must still not call a tool. */
    @Test
    fun `an escalation with no domain and no chat still ends at Escalated`() = runBlockingFor {
        val engine = FakeEngine()

        val result = pipeline(tier1 = handler(engine), tier2 = null)
            .handle("what is the capital of France")

        assertThat(engine.calls).isEqualTo(0)
        assertThat(result).isInstanceOf(CommandResult.Escalated::class.java)
    }

    @Test
    fun `no Tier 2 means the cascade still ends at Escalated`() = runBlockingFor {
        val engine = FakeEngine()

        val result = pipeline(tier1 = handler(engine), tier2 = null).handle(ESCALATING)

        assertThat(result).isInstanceOf(CommandResult.Escalated::class.java)
    }

    @Test
    fun `a Tier 0 hit never reaches the chat model`() = runBlockingFor {
        val chat = FakeChatEngine()

        // "what time is it" is a deterministic query.time rule.
        val result = pipeline(tier2 = ChatHandler(chat)).handle("what time is it")

        assertThat(result).isInstanceOf(CommandResult.Handled::class.java)
        assertThat(chat.chats).isEqualTo(0)
    }

    @Test
    fun `a Tier 1 tool call never reaches the chat model`() = runBlockingFor {
        val chat = FakeChatEngine()
        val engine = FakeEngine().apply {
            // Tier 1 WINS here. The point of the test is that a winning
            // Tier 1 must never buy a chat call, so the fake has to actually
            // call a tool - a prose answer would decline and let Tier 2 run,
            // which is the other test's subject.
            result = ToolResult.Called("message.sms", mapOf("recipient" to "mum", "body" to "on my way"))
        }

        val result = pipeline(tier1 = handler(engine), tier2 = ChatHandler(chat)).handle(ESCALATING)

        assertThat(result).isInstanceOf(CommandResult.Handled::class.java)
        assertThat((result as CommandResult.Handled).intent.tier).isEqualTo(RoutingTier.FUNCTION_CALLING)
        assertThat(chat.chats).isEqualTo(0)
    }

    @Test
    fun `a Tier 2 decline falls through to Escalated rather than claiming an answer`() = runBlockingFor {
        val chat = FakeChatEngine(isReady = false)

        val result = pipeline(tier1 = handler(FakeEngine()), tier2 = ChatHandler(chat)).handle(ESCALATING)

        assertThat(result).isInstanceOf(CommandResult.Escalated::class.java)
    }

    private fun handler(engine: FakeEngine) = Tier1Handler(engine = engine, clock = clock)

    @Test
    fun `empty utterance is ignored before any tier runs`() = runBlockingFor {
        val engine = FakeEngine()

        assertThat(pipeline(handler(engine)).handle("   ")).isEqualTo(CommandResult.Ignored("   "))
        assertThat(engine.calls).isEqualTo(0)
        assertThat(executor.calls).isEmpty()
    }

    @Test
    fun `tier 0 answer never consults tier 1`() = runBlockingFor {
        val engine = FakeEngine()
        val utterance = "set an alarm for 7am"

        val result = pipeline(handler(engine)).handle(utterance)

        // The whole point of Tier 0's 65 rules is that they answer without
        // paying for a model call. A single engine call here is a regression.
        assertThat(engine.calls).isEqualTo(0)
        assertThat(executor.calls.map { it.toolId.value }).contains("time.alarm.set")
        val handled = assertHandled(result)
        assertThat(handled.intent.tier).isEqualTo(RoutingTier.DETERMINISTIC)
    }

    @Test
    fun `router decline escalates when tier 1 is not installed`() = runBlockingFor {
        val utterance = "what is the capital of France"

        val result = pipeline(tier1 = null).handle(utterance)

        // Phase 2 behaviour, unchanged: nothing to run, nothing to execute.
        assertThat(result).isInstanceOf(CommandResult.Escalated::class.java)
        assertThat(executor.calls).isEmpty()
    }

    @Test
    fun `unready engine declines and escalates instead of guessing`() = runBlockingFor {
        val engine = FakeEngine().apply { ready = false }

        val result = pipeline(handler(engine)).handle(ESCALATING)

        assertThat(result).isInstanceOf(CommandResult.Escalated::class.java)
        assertThat(executor.calls).isEmpty()
    }

    @Test
    fun `tier 1 action executes the tool and reports its own tier`() = runBlockingFor {
        val engine = FakeEngine()
        val sms = requireNotNull(Catalog.byId[ToolId("message.sms")])
        engine.result = ToolResult.Called(
            toolId = sms.id.value,
            arguments = sms.requiredParams.associateWith { name ->
                when (name) {
                    "recipient" -> "mum"
                    "body" -> "I am on my way"
                    else -> "x"
                }
            },
        )
        val utterance = ESCALATING

        val result = pipeline(handler(engine)).handle(utterance)
        val handled = assertHandled(result)

        // Provenance: Tier 1 must not impersonate a regex rule. The UI shows
        // `rule tier1/function-calling · 50%`, and that string is the only
        // place a user can see which tier answered.
        assertThat(handled.intent.tier).isEqualTo(RoutingTier.FUNCTION_CALLING)
        assertThat(handled.intent.ruleId).isEqualTo(CommandPipeline.TIER1_RULE_ID)
        assertThat(handled.spoken).isNotEmpty()

        // Exactly one execution, carrying the model's parsed arguments.
        assertThat(executor.calls).hasSize(1)
        val call = executor.calls.single()
        assertThat(call.toolId).isEqualTo(ToolId("message.sms"))
        assertThat(call.args.keys).containsExactlyElementsIn(sms.requiredParams)
        val recipient = call.args["recipient"]
        assertThat(recipient).isInstanceOf(Arg.Text::class.java)
        assertThat((recipient as Arg.Text).value).isEqualTo("mum")
    }

    @Test
    fun `tier 1 decline on a missing param escalates rather than half-running`() = runBlockingFor {
        val engine = FakeEngine()
        val sms = requireNotNull(Catalog.byId[ToolId("message.sms")])
        // The model names the tool but supplies only a recipient — the classic
        // 270M-shape mistake. Executing this would send an empty body.
        engine.result = ToolResult.Called(
            toolId = sms.id.value,
            arguments = mapOf("recipient" to "mum"),
        )

        val result = pipeline(handler(engine)).handle(ESCALATING)

        assertThat(result).isInstanceOf(CommandResult.Escalated::class.java)
        assertThat(executor.calls).isEmpty()
    }

    @Test
    fun `tier 1 slice is scoped to the routed domains`() = runBlockingFor {
        val engine = FakeEngine()
        val utterance = ESCALATING

        pipeline(handler(engine)).handle(utterance)

        // Prefill *is* the tool schema, so a broad schema is a latency bug.
        // The slice must be the routed MESSAGE domain, not all 22 tools.
        assertThat(engine.calls).isEqualTo(1)
        val ids = engine.lastTools.map { it.id.value }.toSet()
        assertThat(ids).contains("message.sms")
        assertThat(ids).doesNotContain("navigation.directions")
        assertThat(engine.lastTools.size).isAtMost(Tier1Handler.DEFAULT_MAX_TOOLS)
    }

    private fun assertHandled(result: CommandResult): CommandResult.Handled {
        assertThat(result).isInstanceOf(CommandResult.Handled::class.java)
        val handled = result as CommandResult.Handled
        require(handled.intent is ResolvedIntent.Action) {
            "expected a resolved action, got ${handled.intent}"
        }
        return handled
    }

    /**
     * `handle` is suspend, and `runBlocking` keeps these tests free of a
     * TestScope/lifecycle dependency.
     */
    private fun <T> runBlockingFor(block: suspend () -> T): T =
        kotlinx.coroutines.runBlocking { block() }
}
