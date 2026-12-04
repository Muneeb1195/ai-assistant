package com.assistant.llm.benchmark

import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.benchmark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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

    fun summary(): String = buildString {
        appendLine("model=${java.io.File(modelPath).name} prefill=$prefillTokens decode=$decodeTokens")
        results.forEach { r ->
            if (r.ok) {
                appendLine(
                    "  ${r.name.padEnd(14)} init=${"%.2f".format(r.initSeconds)}s " +
                        "prefill=${"%.0f".format(r.prefillTokensPerSecond)} tok/s " +
                        "decode=${"%.1f".format(r.decodeTokensPerSecond)} tok/s " +
                        "ttft=${"%.2f".format(r.timeToFirstTokenSeconds)}s"
                )
            } else {
                appendLine("  ${r.name.padEnd(14)} unavailable: ${r.error ?: "unknown"}")
            }
        }
        best?.let { appendLine("  fastest decode: ${it.name} (${"%.1f".format(it.decodeTokensPerSecond)} tok/s)") }
    }
}

/**
 * Benchmarks universal Android backends (GPU, CPU-4thread, CPU-8thread) on any
 * `.litertlm` model staged on the device.
 */
class BenchmarkRunner {

    suspend fun run(
        modelPath: String,
        prefillTokens: Int = 128,
        decodeTokens: Int = 32,
        cacheDir: String = NO_CACHE,
        prompt: String = "Explain in two sentences why the sky appears blue.",
    ): BenchmarkReport = withContext(Dispatchers.IO) {
        val candidates = listOf(
            "GPU" to Backend.GPU(),
            "CPU-4thread" to Backend.CPU(threadCount = 4),
            "CPU-8thread" to Backend.CPU(threadCount = 8),
        )

        val results = candidates.map { (name, backend) ->
            try {
                val info = @OptIn(ExperimentalApi::class)
                    benchmark(
                        modelPath = modelPath,
                        backend = backend,
                        prefillTokens = prefillTokens,
                        decodeTokens = decodeTokens,
                        cacheDir = cacheDir,
                    )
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
        private const val NO_CACHE = ":nocache"
    }
}
