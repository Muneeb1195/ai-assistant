package com.assistant.llm

import com.assistant.tools.ToolExecutor
import com.google.ai.edge.litertlm.Backend
import kotlinx.coroutines.flow.Flow
import timber.log.Timber

enum class LocalAcceleratorPreference(val displayName: String) {
    AUTO_NPU("NPU (Auto fallback to GPU/CPU)"),
    AUTO_GPU("GPU (Auto fallback to CPU)"),
    CPU_ONLY("CPU Only (4 threads)"),
}

/**
 * Single factory for constructing any [LlmEngine] implementation.
 * Keeps LiteRT-LM and ML Kit GenAI types strictly inside `:service:llm`.
 */
object LlmEngines {

    /**
     * Loads a local `.litertlm` model targeting the preferred hardware accelerator
     * (**NPU → GPU → CPU** or **GPU → CPU**) so the assistant works across
     * NPU-compiled models as well as universal Adreno, Mali, Tensor, and Exynos devices.
     */
    fun forLocalModel(
        modelPath: String,
        executor: ToolExecutor? = null,
        cacheDir: String? = null,
        preference: LocalAcceleratorPreference = LocalAcceleratorPreference.AUTO_GPU,
    ): LlmEngine {
        if (preference == LocalAcceleratorPreference.AUTO_NPU) {
            Timber.i("Loading local model on NPU: %s", modelPath)
            val npu = runCatching {
                LiteRtLmEngine(
                    modelPath = modelPath,
                    backend = Backend.NPU(),
                    backendKind = EngineBackendKind.NPU,
                    executor = executor,
                    cacheDir = cacheDir,
                )
            }.getOrNull()
            if (npu != null && npu.isReady) return npu
            npu?.close()
            Timber.w("NPU backend unavailable for %s; falling back to GPU", modelPath)
        }

        if (preference == LocalAcceleratorPreference.AUTO_NPU || preference == LocalAcceleratorPreference.AUTO_GPU) {
            Timber.i("Loading local model on GPU: %s", modelPath)
            val gpu = LiteRtLmEngine(
                modelPath = modelPath,
                backend = Backend.GPU(),
                backendKind = EngineBackendKind.GPU,
                executor = executor,
                cacheDir = cacheDir,
            )
            if (gpu.isReady) return gpu
            gpu.close()
            Timber.w("GPU backend unavailable for %s; falling back to CPU-%dthread", modelPath, CPU_THREADS)
        }

        Timber.i("Loading local model on CPU-%dthread: %s", CPU_THREADS, modelPath)
        return LiteRtLmEngine(
            modelPath = modelPath,
            backend = Backend.CPU(threadCount = CPU_THREADS),
            backendKind = EngineBackendKind.CPU,
            executor = executor,
            cacheDir = cacheDir,
        )
    }

    /** Creates an on-device Gemini Nano engine backed by Android AICore. */
    suspend fun forAiCore(): LlmEngine {
        val engine = AiCoreGeminiNanoEngine()
        engine.refreshAvailability()
        return engine
    }

    /** Probes whether built-in Gemini Nano (AICore) is available/downloadable on this phone. */
    suspend fun checkAiCoreStatus(): AiCoreStatus = checkAiCoreDiagnostic().status

    /** Probes AICore and returns both the status and any human-readable diagnostic detail. */
    suspend fun checkAiCoreDiagnostic(): AiCoreDiagnostic {
        val probe = AiCoreGeminiNanoEngine()
        return try {
            probe.diagnoseAvailability()
        } finally {
            probe.close()
        }
    }

    /** Triggers AICore's system download for Gemini Nano. */
    fun downloadAiCore(): Flow<AiCoreDownloadEvent> {
        val client = AiCoreGeminiNanoEngine()
        return client.downloadModel()
    }

    /** Creates a streaming BYO Cloud / Local Ollama API engine. */
    fun forRemoteApi(config: RemoteApiConfig): LlmEngine = RemoteApiLlmEngine(config)

    private const val CPU_THREADS = 4
}
