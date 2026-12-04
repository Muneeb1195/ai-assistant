package com.assistant.llm.benchmark

import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.benchmark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * One measured backend.
 *
 * [ok] is false when the backend could not run the model at all — the common case
 * being an NPU binary that does not match the device's accelerator. Reporting
 * "0 tokens/sec" instead of "unavailable" would look like terrible throughput and
 * invite someone to "optimise" a path that simply cannot run.
 */
data class BackendResult(
    val name: String,
    val initSeconds: Double,
    val prefillTokensPerSecond: Double,
    val decodeTokensPerSecond: Double,
    val timeToFirstTokenSeconds: Double,
    val prefillTokenCount: Int,
    val decodeTokenCount: Int,
    val ok: Boolean,
    val error: String? = null,
)

data class BenchmarkReport(
    val modelPath: String,
    val prefillTokens: Int,
    val decodeTokens: Int,
    val results: List<BackendResult>,
) {
    val best: BackendResult? get() = results.filter { it.ok }.maxByOrNull { it.decodeTokensPerSecond }

    /** Sum of the per-backend peak RSS the harness could observe, if reported. */
    fun summary(): String = buildString {
        appendLine("model=$modelPath prefill=$prefillTokens decode=$decodeTokens")
        results.forEach { r ->
            if (r.ok) {
                appendLine(
                    "  ${r.name.padEnd(18)} init=${"%.2f".format(r.initSeconds)}s " +
                        "prefill=${"%.0f".format(r.prefillTokensPerSecond)} tok/s " +
                        "decode=${"%.1f".format(r.decodeTokensPerSecond)} tok/s " +
                        "ttft=${"%.2f".format(r.timeToFirstTokenSeconds)}s"
                )
            } else {
                appendLine("  ${r.name.padEnd(18)} unavailable: ${r.error ?: "unknown"}")
            }
        }
        best?.let { appendLine("  best decode: ${it.name} (${"%.1f".format(it.decodeTokensPerSecond)} tok/s)") }
    }
}

/**
 * Runs the library's own [benchmark] across the backends this device can actually
 * run, and reports them side by side.
 *
 * The point of this class is that the backend choice is **not** a decision anyone
 * should make from documentation. Every published FunctionGemma number is a
 * Snapdragon, and this is a Tensor G3 on a non-stock OS; the numbers below are the
 * only ones that count. The prefill/decode split in the report is the half of the
 * picture that matters most, because time-to-first-token is dominated by prefill
 * length — which is why the report prints it separately from decode.
 *
 * ## What the Tensor-NPU row actually means
 *
 * On this device the NPU **works**. The full sequence is observed in logcat:
 * `RegisterAccelerator: name=NpuAccelerator` → `NPU accelerator registered` →
 * `Found async dispatch capabilities` twice, once per subgraph → prefill runs →
 * decode runs → `DestroyAccelerator`.
 *
 * An earlier version of this file documented the NPU as expected to fail with
 * `Failed to get SB invocation context`. That was a **self-inflicted failure**:
 * the dispatch library had been hex-patched to flip
 * `thrVendorSetSystemAttributeStr(thr_context, "edgetpu_use_tpu_tachyon", "1")`
 * to `"0"`, forcing the modern SouthBound path, which calls `getEdgeTpuFd` and
 * is refused by the vendor service's app allowlist. Reverting the patch restores
 * the legacy Tachyon path, which never calls `getEdgeTpuFd` and therefore never
 * reaches that check. **The dispatch library must ship unpatched.**
 *
 * ⛔ **A claim in this file was measured FALSE and has been corrected.** It used to
 * say a successful NPU run reports 0 tok/s because the compiled model returns
 * `UNIMPLEMENTED: GetProfileSummary` for prefill and decode, and that a separate
 * `NpuTimingProbe` existed to stop its own clock around `runPrefill`/`runDecode`
 * because "only the probe can see the NPU's" rate. On this device the library's
 * own `benchmark()` reports **real** NPU numbers — `prefill=1639 tok/s,
 * decode=18.6 tok/s, ttft=0.13s` — so that whole rationale expired. The probe was
 * deleted rather than kept: it drove a raw `Session` API nothing else uses (Tier 1
 * goes through `createConversation`/`sendMessage`), and it threw
 * `Session is not prefilled yet` after ~47s of silence, printing a misleading
 * `Tensor-NPU unavailable` line directly beneath a correct measurement in the same
 * text block.
 *
 * The numbers that remain: the NPU is a **prefill** engine, not a decode engine.
 * Measured on this Tensor G3, the Gemma3-1B int4-hadamard bundle reaches
 * ~566 tok/s prefill but only ~11 tok/s decode; our FunctionGemma Tensor-G3 AOT
 * bundle reaches 1639-1669 tok/s prefill at 18.0-18.6 tok/s decode. Against
 * FunctionGemma's CPU 313 / 40.8 that is 5x the prefill and less than half the
 * decode. [LlmEngines] now loads accelerator-only bundles on the NPU anyway, for
 * TTFT rather than throughput — see its KDoc and plan §19.6.
 */
class BenchmarkRunner {

    /**
     * @param prefillTokens prompt length to measure. Use the real schema length
     *   (see `ToolSchema`), not a round 512 — prefill cost is what the subsetting
     *   design exists to control.
     * @param cacheDir a writable directory for engine cache files, or `":nocache"`
     *   to disable caching. `:nocache` is the honest default because the tool
     *   schema is regenerated per subset in real use, so a warm cache would
     *   measure a hit that never happens.
     * @param prompt what to measure. Short prompts get zero-padded up to
     *   [prefillTokens], so the string mostly exercises tokenisation; it is kept
     *   realistic so the number is not measured on pure padding.
     */
    suspend fun run(
        modelPath: String,
        prefillTokens: Int,
        decodeTokens: Int,
        includeNpu: Boolean = false,
        cacheDir: String = NO_CACHE,
        prompt: String = "set an alarm for 7am and text mum that I am on my way",
        /** Directory holding the built `libLiteRtDispatch_GoogleTensor.so`. */
        npuLibraryDir: String = "",
    ): BenchmarkReport = withContext(Dispatchers.IO) {
        val candidates = buildList {
            add("CPU-4thread" to Backend.CPU(threadCount = 4))
            add("CPU-8thread" to Backend.CPU(threadCount = 8))
            add("GPU" to Backend.GPU())
            if (includeNpu) {
                if (npuLibraryDir.isNotBlank()) {
                    // The dispatch library is NOT in litertlm-android. It must be
                    // dlopen'd from an app-readable directory — /data/local/tmp is
                    // shell-only, so it is copied into the app's files dir first.
                    add("Tensor-NPU" to Backend.NPU(npuLibraryDir))
                } else {
                    add("Tensor-NPU" to Backend.GOOGLE_TENSOR())
                }
            }
        }

        val results = candidates.map { (name, backend) ->
            try {
                val info = @OptIn(ExperimentalApi::class)
                    benchmark(modelPath, backend, prefillTokens, decodeTokens, cacheDir, prompt)
                BackendResult(
                    name = name,
                    initSeconds = info.initTimeInSecond,
                    prefillTokensPerSecond = info.lastPrefillTokensPerSecond,
                    decodeTokensPerSecond = info.lastDecodeTokensPerSecond,
                    timeToFirstTokenSeconds = info.timeToFirstTokenInSecond,
                    prefillTokenCount = info.lastPrefillTokenCount,
                    decodeTokenCount = info.lastDecodeTokenCount,
                    ok = true,
                )
            } catch (e: Throwable) {
                // Backend construction and model load both throw on mismatch, with
                // messages that vary wildly between backends. Capture verbatim: the
                // string is the diagnostic.
                Log.w(TAG, "backend $name unavailable", e)
                BackendResult(
                    name = name,
                    initSeconds = 0.0,
                    prefillTokensPerSecond = 0.0,
                    decodeTokensPerSecond = 0.0,
                    timeToFirstTokenSeconds = 0.0,
                    prefillTokenCount = 0,
                    decodeTokenCount = 0,
                    ok = false,
                    error = e.message ?: e::class.java.simpleName,
                )
            }
        }

        BenchmarkReport(modelPath, prefillTokens, decodeTokens, results)
    }

    companion object {
        private const val TAG = "BenchmarkRunner"

        /** Disables engine cache files; see [run]'s `cacheDir` doc for why. */
        private const val NO_CACHE = ":nocache"
    }
}
