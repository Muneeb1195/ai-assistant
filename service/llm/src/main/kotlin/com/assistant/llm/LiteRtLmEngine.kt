package com.assistant.llm

import com.assistant.intent.registry.ToolDefinition
import com.assistant.llm.tools.OpenApiToolBridge
import com.assistant.tools.ToolExecutor
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ToolCall
import com.google.ai.edge.litertlm.tool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * LiteRT-LM backed [LlmEngine].
 *
 * ## Backend choice is a measurement, not a preference
 *
 * The plan's acceleration note: "NPUs dominated prefill (>1,400 tokens/s),
 * while CPUs/GPUs were faster in decode." Prefill is the dominant cost and
 * TTFT is what the user feels, so NPU is the natural first guess — but the
 * Pixel 8 is a Tensor device and LiteRT-LM ships a dedicated
 * `Backend.GOOGLE_TENSOR`, so there are three credible answers and every
 * published number is a Snapdragon one.
 * [com.assistant.llm.benchmark.BenchmarkRunner] measures this on-device; this
 * class just takes the answer as a constructor parameter.
 *
 * ## maxNumTokens caps the logical sequence length, not NPU memory
 *
 * `EngineConfig` accepts it and LiteRT has a known bug where values above
 * 4096 crash on mobile. On the Tensor NPU the cap only limits the *logical*
 * limit reported by `DetermineMaxSequenceLengthStaticModel`; the KV tensor
 * buffers are sized from the TFLite graph, so this is not a memory knob.
 *
 * An earlier revision of this comment claimed the cap was what fixed a
 * `Failed to allocate tensors` failure on the Tensor NPU. That was wrong: the
 * real cause was the vendor SouthBound library (`libedgetpu_litert.so`) not
 * being dlopen-able from an app via the bare soname, because this ROM does
 * not list it in `public.libraries.txt`. Shipping it in the app's own jniLibs
 * fixed that, and five separate NPU errors disappeared with it.
 *
 * A later round of "fixes" made the NPU worse. Patching the dispatch library's
 * `edgetpu_use_tpu_tachyon` attribute from `"1"` to `"0"` forced the modern
 * SouthBound path, which calls `getEdgeTpuFd` and is refused by the vendor
 * service's app allowlist (`com.assistant is not in the EdgeTPU allowed list`).
 * Reverting to the **unpatched** library restores the legacy Tachyon path, which
 * never reaches that check, and the NPU then runs the graph end to end. **Ship
 * `libLiteRtDispatch_GoogleTensor.so` exactly as pulled from the vendor image.**
 *
 * The value below is deliberately the vendor app's (1024), not a tuning knob.
 */
class LiteRtLmEngine(
    modelPath: String,
    backend: Backend = Backend.GOOGLE_TENSOR(),
    private val executor: ToolExecutor,
    private val cacheDir: String? = null,
    /**
     * Logical sequence-length budget in tokens, or null to let the model
     * define its own.
     *
     * 1024 is the vendor app's value and is well under LiteRT's 4096 crash
     * threshold. This is not a memory knob — see the class KDoc.
     */
    maxNumTokens: Int? = DEFAULT_MAX_NUM_TOKENS,
) : LlmEngine {

    private val engine: Engine = Engine(
        EngineConfig(
            modelPath = modelPath,
            backend = backend,
            cacheDir = cacheDir,
            maxNumTokens = maxNumTokens,
        )
    )

    private var conversation: com.google.ai.edge.litertlm.Conversation? = null

    /**
     * Loads the model.
     *
     * `Engine(...)` is only a shell — without this call no native weight is
     * touched, `isInitialized()` stays false, and every Tier 1 turn declines
     * with "model not loaded" even though a model is staged and installed.
     *
     * Failure here is not thrown: a staged-but-unreadable file should leave the
     * cascade on Tier 0, not crash the process that constructs the engine.
     */
    init {
        runCatching { engine.initialize() }
            .onFailure { Timber.w(it, "Tier 1 engine failed to initialize: $modelPath") }
    }

    override val isReady: Boolean
        get() = engine.isInitialized()

    /**
     * Builds (or rebuilds) the conversation for a tool subset.
     *
     * Tools must be bound at conversation creation because the schema goes
     * into the prefill that constrained decoding runs against. Re-creating the
     * conversation for a different subset is therefore a fresh prefill — which
     * is exactly why the cascade passes [tools] per turn rather than once at
     * startup, and why the subset must be *small*.
     */
    private fun session(tools: List<ToolDefinition>): com.google.ai.edge.litertlm.Conversation {
        conversation?.close()
        // ONE provider per tool. `tool(OpenApiTool)` parses the returned string
        // as a single JsonObject and reads its `name`, so a bridge describing
        // several tools throws `IllegalStateException: Not a JSON Object` and
        // takes the process down. The schema must be split before it is handed
        // over — see OpenApiToolBridge.
        val providers = tools.map { tool(OpenApiToolBridge(executor, listOf(it))) }
        val created = engine.createConversation(
            ConversationConfig(
                systemInstruction = Contents.of(SYSTEM_INSTRUCTION),
                tools = providers,
                // Manual tool calling. Automatic mode would have the library
                // run the tool and hand back only the result, which hides the
                // model's raw arguments from our trace and takes the decision
                // of *whether* to act out of the cascade's hands.
                automaticToolCalling = false,
            )
        )
        conversation = created
        return created
    }

    override suspend fun complete(prompt: String, maxOutputTokens: Int): String =
        withContext(Dispatchers.Default) {
            // `maxOutputTokens` is NOT decoration. The library exposes the cap as
            // `ConversationConfig.maxOutputToken`, and leaving it null means the
            // model generates until it emits an end token. On the NPU Gemma 3
            // decodes at 11 tok/s, so an uncapped paragraph is 20+ seconds and an
            // uncapped answer can run for minutes — the caller sees a hang, not a
            // slow model. Passing the cap here is the only place it is honoured:
            // `EngineConfig.maxNumTokens` is the *context window*, not an output
            // limit, and `SamplerConfig` has no token field at all.
            engine.createConversation(
                ConversationConfig(
                    maxOutputToken = maxOutputTokens.coerceAtLeast(1),
                )
            )
                .use { conv ->
                    val reply = conv.sendMessage(prompt)
                    reply.contents.contents.filterIsInstance<Content.Text>()
                        .joinToString("\n") { it.text }
                        .trim()
                }
        }

    override suspend fun callTools(
        prompt: String,
        tools: List<ToolDefinition>,
    ): ToolResult = withContext(Dispatchers.Default) {
        // No schema to constrain against — degrade to a plain completion so
        // the cascade still has an answer to work with.
        if (tools.isEmpty()) return@withContext ToolResult.Answered(complete(prompt))

        val conv = session(tools)
        val reply = conv.sendMessage(prompt)

        val text = reply.contents.contents.filterIsInstance<Content.Text>()
            .joinToString("\n") { it.text }
            .trim()

        // `automaticToolCalling = false` means the library does NOT populate
        // `toolCalls` — it returns the model's raw output and leaves the parsing
        // to us. Reading only `toolCalls` therefore classified every turn as prose,
        // including flawless calls like
        // `<start_function_call>call:network.wifi{enabled:<escape>true<escape>}<end_function_call>`.
        // That bug made a whole bisection campaign blame the weights, the AOT
        // compiler and the Tensor G3. Prefer the structured field when the
        // library provides it, then fall back to the markup.
        val calls: List<ToolCall> = reply.toolCalls.ifEmpty {
            FunctionCallParser.parse(text)?.let {
                listOf(ToolCall(it.name, it.arguments))
            }.orEmpty()
        }
        when {
            calls.isEmpty() -> ToolResult.Answered(text)
            calls.size == 1 -> {
                val call = calls.first()
                if (tools.any { it.id.value == call.name }) {
                    ToolResult.Called(call.name, call.arguments)
                } else {
                    ToolResult.UnknownTool(call.name, call.arguments)
                }
            }
            // A 270M model emitting several calls at once is a decode failure,
            // not a genuinely multi-step instruction. Taking the first keeps
            // the turn cheap; the router has the deterministic path for real
            // multi-command input.
            else -> {
                val first = calls.first()
                if (tools.any { it.id.value == first.name }) {
                    ToolResult.Called(first.name, first.arguments)
                } else {
                    ToolResult.UnknownTool(first.name, first.arguments)
                }
            }
        }
    }

    /**
     * Releases the engine and any open conversation.
     *
     * **Closing must never throw.** `engine.close()` on a handle that never
     * finished `initialize()` raises `RuntimeException`, and the constructor
     * deliberately swallows initialization failure so a bad model degrades the
     * cascade to Tier 0 instead of crashing. A `close()` that throws undoes that:
     * the failure resurfaces later, in `Application.onCreate`, where it kills the
     * process before any UI exists — which is exactly what happened when
     * [LlmEngines.forTier1] started discarding the engine that failed to load.
     */
    override fun close() {
        conversation?.close()
        conversation = null
        runCatching { engine.close() }
    }

    /** Latest benchmark numbers from the live conversation, for the Phase 3 harness. */
    @OptIn(com.google.ai.edge.litertlm.ExperimentalApi::class)
    fun benchmarkInfo(): com.google.ai.edge.litertlm.BenchmarkInfo? =
        conversation?.getBenchmarkInfo()

    private companion object {
        /**
         * KV cache budget applied when the caller does not specify one.
         *
         * 1024 is the same ceiling the prebuilt FunctionGemma model declares,
         * and it is well under the 4096-above-which LiteRT crashes on mobile.
         * It is also comfortably larger than anything a single tool call
         * needs: ~700 tokens of schema plus a short utterance.
         *
         * This is not a preference — it is the measured amount that lets the
         * Tensor NPU actually allocate its static cache.
         */
        const val DEFAULT_MAX_NUM_TOKENS = 1024

        /**
         * System instruction for tool-calling turns.
         *
         * **EMPTY ON PURPOSE — do not "improve" this without re-running the
         * quality gate.** Supplying a custom `systemInstruction` *replaces*
         * LiteRT-LM's native function-calling preamble, and that preamble is
         * what the model was trained and QAT'd on: the 1320-example corpus is
         * rendered through litert_lm's own `render_message_to_string`, not
         * through this string.
         *
         * This cost an entire bisection campaign to find. With a bespoke
         * instruction here, every one of our int4-HR bundles declined
         * tool-calling on-device — the QAT bundle, the non-QAT bundle, the
         * pre-AOT bundle, the CPU-layout bundle, all of them — while
         * `q_qathr_wi4c` scored **6/6 exact** through the host gate, which uses
         * the native rendering and sends no custom instruction at all.
         * Google's shipped int8 `mobile-actions_q8` tolerates the substitution;
         * our fine-tuned weights do not. They answer in prose instead of calling.
         *
         * Tempting to write a terse instruction here ("use only the provided
         * tools…") because prefill is the budget and the preamble is prefill on
         * every call. It is not free: it moves the model off-distribution.
         */
        const val SYSTEM_INSTRUCTION = ""
    }
}
