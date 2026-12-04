package com.assistant.llm

import com.assistant.tools.ToolExecutor
import timber.log.Timber
import com.google.ai.edge.litertlm.Backend

/**
 * The one place that decides which LiteRT-LM backend to run on.
 *
 * ## Why this exists as a function and not a constructor argument
 *
 * `LlmEngine`'s KDoc promises that nothing outside `:service:llm` imports
 * LiteRT-LM, but the first cut of Tier 1 wiring had `:app` pass
 * `Backend.CPU(threadCount = 4)` straight into `LiteRtLmEngine` — which does
 * not compile, because the library is an `implementation` dependency here and
 * `implementation` does not travel to a consumer's compile classpath.
 *
 * That is the intended shape, not a defect: `api` would leak a 0.18 API whose
 * constructor arguments have already changed once, into a module that has no
 * business knowing they exist. So the decision lives here, next to the
 * measurement that justifies it, and `:app` asks for a `LlmEngine` by name.
 *
 * ## Why the accelerator is the default, and what it costs
 *
 * Prefill is the dominant cost and TTFT is what a user actually feels, so the NPU
 * is the right first call — and on the Tensor G3 it loads. The community G3 Gemma
 * bundle runs end to end on it: `NPU accelerator registered` →
 * `Found async dispatch capabilities` → prefill → decode → `DestroyAccelerator`.
 * There is no runtime-side lever needed any more; an earlier diagnosis blamed
 * `thrInvocationContextGet`, but that failure was self-inflicted by a one-byte
 * patch to `edgetpu_use_tpu_tachyon` in the dispatch library, which forced the
 * modern SouthBound path into the app-allowlisted `getEdgeTpuFd`. Shipping the
 * vendor library unpatched uses the legacy Tachyon path instead. Plan §17.1.
 *
 * Measured on the Pixel 8's Tensor G3, FunctionGemma 270M int4-HR:
 *
 * | | CPU-4thread | Tensor G3 |
 * |---|---|---|
 * | prefill | 313 tok/s | **1639–1669 tok/s** |
 * | decode | **40.8 tok/s** | 18.0–18.6 tok/s |
 * | TTFT | 0.43 s | **0.13 s** |
 *
 * **The NPU wins prefill by ~5× and loses decode by ~2×, and this default is a
 * deliberate trade, not a claim that it wins everywhere.** At Tier 1's realistic
 * ~350-token prompt and a ~20-token tool call that works out to roughly 1.3 s per
 * turn on the NPU against 1.6 s on the CPU — a modest win — and it widens with
 * longer prompts. The decisive factor is that the CPU build is not a *better*
 * model, only a slower one, so there is no quality cost to preferring it.
 *
 * ⚠️ **Decode is still the weak axis.** For a long free-form answer — which is
 * exactly what Tier 2 chat produces — 18 tok/s against 40.8 is a real regression,
 * and a Tier 2 that streams paragraphs will feel slower on the accelerator than
 * on the CPU. If that shows up, the fix is a per-tier backend decision, not
 * undoing this one: [withBackend] already takes the thread count and the bundle's
 * shape as parameters, so Tier 2 can be moved to CPU-first without touching
 * Tier 1.
 *
 * On CPU-capable bundles 4 threads is still the best CPU setting, and it was
 * measured rather than assumed: 4 scored 40.8 tok/s where 8 scored 40.4, because
 * at this model size the extra workers contend instead of computing.
 */
object LlmEngines {

    /**
     * The measured-best engine for Tier 1 function calling on this device.
     *
     * Falls back to null-free construction: if the file at [modelPath] is
     * missing the engine is still built, because `Engine` defers its native
     * load until first use and [LlmEngine.isReady] reports the failure there
     * rather than crashing at composition. The caller checks [LlmEngine.isReady]
     * before trusting the handler, which is what makes a cold install without
     * a staged model a plain "Tier 0 only" state.
     *
     * @param cacheDir writable dir for engine cache files, or null for none.
     */
    fun forTier1(
        modelPath: String,
        executor: ToolExecutor,
        cacheDir: String?,
        npuLibraryDir: String? = null,
        acceleratorOnly: Boolean = false,
    ): LlmEngine = withBackend(
        label = "Tier 1",
        modelPath = modelPath,
        executor = executor,
        cacheDir = cacheDir,
        npuLibraryDir = npuLibraryDir,
        acceleratorOnly = acceleratorOnly,
        threadCount = TIER1_THREADS,
    )

    /**
     * Tier 2's engine: plain chat, no tool schema.
     *
     * Shares [forTier1]'s backend decision because the question is identical — a
     * dispatch bundle can run *only* on the accelerator, and a CPU-capable bundle
     * should start on the CPU. The [executor] is still supplied because
     * [LlmEngine] carries one method for both shapes; a chat tier simply never
     * calls [LlmEngine.callTools].
     *
     * Note that the cascade has no Tier 2 *stage* yet, so nothing routes here
     * today. This exists so the tier's backend and bundle are decided in one place
     * when that stage lands, rather than being re-derived at the call site.
     */
    fun forChat(
        modelPath: String,
        executor: ToolExecutor,
        cacheDir: String?,
        npuLibraryDir: String? = null,
        acceleratorOnly: Boolean = false,
    ): LlmEngine = withBackend(
        label = "Tier 2",
        modelPath = modelPath,
        executor = executor,
        cacheDir = cacheDir,
        npuLibraryDir = npuLibraryDir,
        acceleratorOnly = acceleratorOnly,
        threadCount = TIER2_THREADS,
    )

    private fun withBackend(
        label: String,
        modelPath: String,
        executor: ToolExecutor,
        cacheDir: String?,
        npuLibraryDir: String?,
        acceleratorOnly: Boolean,
        threadCount: Int,
    ): LlmEngine {
        val cpuBackend = Backend.CPU(threadCount = threadCount)
        val npuBackend = npuLibraryDir?.takeIf { it.isNotBlank() }?.let { Backend.NPU(it) }

        // An AOT dispatch bundle has *no* CPU or GPU graph at all — Section 3 is a
        // `prefill_decode` AOT graph that only the Tensor NPU can execute. Asking for
        // CPU on one fails with `!model_signatures.input_positions.empty(): Input
        // positions not found`, which is a capability mismatch, not a corrupt file.
        //
        // When the caller *knows* the bundle is that shape, skip the doomed attempt
        // instead of discovering it: it costs a failed init and an alarming error
        // line on every cold start of every process.
        if (acceleratorOnly && npuBackend != null) {
            Timber.i("%s: %s is an accelerator-only bundle; loading it on the Tensor NPU", label, modelPath)
            return LiteRtLmEngine(modelPath, npuBackend, executor, cacheDir)
        }

        val cpu = LiteRtLmEngine(modelPath, cpuBackend, executor, cacheDir)
        if (cpu.isReady) return cpu

        // Otherwise it may still be a dispatch bundle we did not recognise — a file
        // named by something other than us, for instance. Fall back and let the
        // caller see which backend it ended up with.
        //
        // The CPU engine is closed first: holding two engines over one 376 MB bundle
        // is both wasteful and, on the NPU path, a second accelerator registration.
        cpu.close()
        if (npuBackend == null) {
            Timber.w("%s: %s did not come up on CPU-%dthread and no NPU library dir was given",
                label, modelPath, threadCount)
            return cpu
        }

        Timber.i(
            "%s: %s did not come up on CPU-%dthread (expected for an AOT dispatch " +
                "bundle, which has no CPU graph); retrying on the Tensor NPU",
            label, modelPath, threadCount,
        )
        return LiteRtLmEngine(modelPath, npuBackend, executor, cacheDir)
    }

    /**
     * 4 threads, from on-device measurement of FunctionGemma 270M.
     *
     * Higher counts are slower at this model size, so this is deliberately not
     * `Runtime.getRuntime().availableProcessors()` — which on a Tensor G3 is
     * 8 and would pick the losing configuration.
     */
    private const val TIER1_THREADS = 4

    /**
     * 4 threads for Tier 2 too, though it is barely used today: no pipeline stage
     * routes to chat yet, so this only governs the fallback path if a CPU-capable
     * Gemma 3 build is ever staged.
     */
    private const val TIER2_THREADS = 4
}
