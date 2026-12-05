package com.assistant.voiceinteraction.pipeline

import com.assistant.common.Clock
import com.assistant.intent.IntentResolver
import com.assistant.llm.LlmEngine
import com.assistant.model.Arg
import com.assistant.model.RoutingTier
import com.assistant.model.ToolCall
import com.assistant.tools.ToolExecutor
import com.assistant.tools.ToolOutcome
import com.google.common.truth.Truth.assertThat
import java.time.LocalDateTime
import kotlinx.coroutines.runBlocking
import org.junit.Test

/**
 * Verifies the clean 2-Tier cascade:
 * 1. Tier 0 deterministic routing (plus multi-turn clarification follow-up) never consults AI.
 * 2. Open-ended escalations stream through the single unified AI tier (with lazy loading).
 */
class CommandPipelineTest {

    private val clock: Clock = Clock.fixed(LocalDateTime.of(2026, 10, 12, 14, 30))
    private val executor = RecordingExecutor()

    private class RecordingExecutor : ToolExecutor {
        val calls = mutableListOf<ToolCall>()
        override suspend fun execute(call: ToolCall): ToolOutcome {
            calls += call
            return ToolOutcome.Done(call.toolId.value, "done")
        }
    }

    private class FakeChatEngine(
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

    private fun pipeline(ai: LlmEngine? = null, ensureAi: (suspend () -> LlmEngine?)? = null) =
        CommandPipeline(
            resolver = IntentResolver(clock = clock),
            executor = executor,
            ai = { ai },
            ensureAi = ensureAi,
        )

    @Test
    fun `Tier 0 hit never consults AI`() = runBlocking {
        val engine = FakeChatEngine()
        val result = pipeline(engine).handle("Hey can you please set an alarm for 7am")

        assertThat(result).isInstanceOf(CommandResult.Handled::class.java)
        assertThat((result as CommandResult.Handled).intent.tier).isEqualTo(RoutingTier.DETERMINISTIC)
        assertThat(engine.chats).isEqualTo(0)
        assertThat(executor.calls).hasSize(1)
    }

    @Test
    fun `multi-turn clarification resolves on follow-up without touching AI`() = runBlocking {
        val engine = FakeChatEngine()
        val p = pipeline(engine)

        val first = p.handle("set an alarm")
        assertThat(first).isInstanceOf(CommandResult.NeedsInput::class.java)
        assertThat((first as CommandResult.NeedsInput).suggestions).isNotEmpty()

        val second = p.handle("7:30am")
        assertThat(second).isInstanceOf(CommandResult.Handled::class.java)
        val time = ((second as CommandResult.Handled).intent.call.args["time"] as Arg.Time).value
        assertThat(time.hour).isEqualTo(7)
        assertThat(time.minute).isEqualTo(30)
        assertThat(engine.chats).isEqualTo(0)
    }

    @Test
    fun `cancel clears pending clarification`() = runBlocking {
        val p = pipeline()
        assertThat(p.handle("set a timer")).isInstanceOf(CommandResult.NeedsInput::class.java)
        assertThat(p.handle("cancel")).isInstanceOf(CommandResult.Cancelled::class.java)
    }

    @Test
    fun `escalation uses single AI tier and supports lazy loader`() = runBlocking {
        val engine = FakeChatEngine(reply = "Paris.")
        var lazyLoaded = false
        val p = pipeline(
            ai = null,
            ensureAi = {
                lazyLoaded = true
                engine
            },
        )

        val result = p.handle("what is the capital of France")
        assertThat(lazyLoaded).isTrue()
        assertThat(result).isInstanceOf(CommandResult.Chat::class.java)
        assertThat((result as CommandResult.Chat).text).isEqualTo("Paris.")
        assertThat(engine.chats).isEqualTo(1)
    }

    @Test
    fun `unready or absent AI falls through cleanly to Escalated`() = runBlocking {
        assertThat(pipeline(ai = null).handle("explain quantum physics"))
            .isInstanceOf(CommandResult.Escalated::class.java)

        assertThat(pipeline(FakeChatEngine(isReady = false)).handle("explain quantum physics"))
            .isInstanceOf(CommandResult.Escalated::class.java)
    }

    @Test
    fun `empty utterance is ignored`() = runBlocking {
        val engine = FakeChatEngine()
        assertThat(pipeline(engine).handle("   ")).isEqualTo(CommandResult.Ignored("   "))
        assertThat(engine.chats).isEqualTo(0)
    }

    @Test
    fun `disambiguation outcome turns into NeedsInput and resolves on selection`() = runBlocking {
        val calls = mutableListOf<ToolCall>()
        val disambiguatingExecutor = object : ToolExecutor {
            override suspend fun execute(call: ToolCall): ToolOutcome {
                calls += call
                val recipient = (call.args["recipient"] as? Arg.Text)?.value
                return if (recipient == "Ali") {
                    ToolOutcome.Disambiguate(
                        toolId = call.toolId.value,
                        slotName = "recipient",
                        prompt = "Which Ali did you want to message?",
                        options = listOf("Ali Khan", "Ali Raza", "Cancel"),
                    )
                } else {
                    ToolOutcome.Done(call.toolId.value, "Messaged $recipient")
                }
            }
        }
        val p = CommandPipeline(
            resolver = IntentResolver(clock = clock),
            executor = disambiguatingExecutor,
        )

        val first = p.handle("text Ali I am on my way")
        assertThat(first).isInstanceOf(CommandResult.NeedsInput::class.java)
        val needs = first as CommandResult.NeedsInput
        assertThat(needs.suggestions).containsExactly("Ali Khan", "Ali Raza", "Cancel").inOrder()

        val second = p.handle("Ali Raza")
        assertThat(second).isInstanceOf(CommandResult.Handled::class.java)
        val resolved = (second as CommandResult.Handled).intent.call
        assertThat((resolved.args["recipient"] as Arg.Text).value).isEqualTo("Ali Raza")
        assertThat((resolved.args["body"] as Arg.Text).value).isEqualTo("I am on my way")
    }

    @Test
    fun `multi-turn conversation context resolves follow-up pronouns and toggles`() = runBlocking {
        val p = pipeline()

        val first = p.handle("turn on flashlight")
        assertThat(first).isInstanceOf(CommandResult.Handled::class.java)

        val second = p.handle("turn it off")
        assertThat(second).isInstanceOf(CommandResult.Handled::class.java)
        val call = (second as CommandResult.Handled).intent.call
        assertThat(call.toolId.value).isEqualTo("device.flashlight")
        assertThat((call.args["enabled"] as Arg.Bool).enabled).isFalse()
    }

    @Test
    fun `quickAnswer fallback answers factual question when no AI is active, and yields to AI when ready`() = runBlocking {
        val noAi = CommandPipeline(
            resolver = IntentResolver(clock = clock),
            executor = executor,
            ai = { null },
            quickAnswer = { "Nikola Tesla was an inventor." },
        )
        val webResult = noAi.handle("who is Nikola Tesla")
        assertThat(webResult).isInstanceOf(CommandResult.Chat::class.java)
        assertThat((webResult as CommandResult.Chat).text).isEqualTo("Nikola Tesla was an inventor.")

        val withAi = CommandPipeline(
            resolver = IntentResolver(clock = clock),
            executor = executor,
            ai = { FakeChatEngine(reply = "AI answer") },
            quickAnswer = { "Web fallback" },
        )
        val aiResult = withAi.handle("who is Nikola Tesla")
        assertThat(aiResult).isInstanceOf(CommandResult.Chat::class.java)
        assertThat((aiResult as CommandResult.Chat).text).isEqualTo("AI answer")
    }

    @Test
    fun `webGrounding feeds grounded prompt to LLM and tags reply with Web`() = runBlocking {
        var receivedPrompt = ""
        val recordingEngine = object : LlmEngine {
            override val isReady: Boolean = true
            override val modelLabel: String = "Gemma 1B"
            override suspend fun complete(prompt: String, maxOutputTokens: Int): String {
                receivedPrompt = prompt
                return "Summarized live web answer."
            }
            override fun close() = Unit
        }
        val p = CommandPipeline(
            resolver = IntentResolver(clock = clock),
            executor = executor,
            ai = { recordingEngine },
            webGrounding = { q -> "Web results: Pixel 10 launched.\nUser question: $q" },
        )

        val result = p.handle("what is the latest Pixel phone?") as CommandResult.Chat
        assertThat(receivedPrompt).contains("Web results: Pixel 10 launched.")
        assertThat(result.text).isEqualTo("Summarized live web answer.")
        assertThat(result.modelLabel).isEqualTo("Gemma 1B · Web")
    }
}
