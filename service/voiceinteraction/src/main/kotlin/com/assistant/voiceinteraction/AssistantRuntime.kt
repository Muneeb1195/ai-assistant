package com.assistant.voiceinteraction

import com.assistant.intent.IntentResolver
import com.assistant.llm.EngineBackendKind
import com.assistant.llm.LlmEngine
import com.assistant.llm.config.AiProvider
import com.assistant.llm.config.AiSettingsStore
import com.assistant.tools.QuickWebClient
import com.assistant.tools.ToolExecutor
import com.assistant.tools.WebGroundingDecider
import com.assistant.tools.WebSearchClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Process-wide composition root for the assistant runtime.
 *
 * Simplified 2-tier runtime:
 * - Deterministic Tier 0 ([resolver] + [executor]) is always instant (0 MB LLM RAM).
 * - Single flexible AI tier ([ai]) is lazy-loaded on demand via [ensureAi] and
 *   released cleanly when backgrounded via [releaseModels].
 */
object AssistantRuntime {

    @Volatile
    private var resolverRef: IntentResolver? = null

    @Volatile
    private var executorRef: ToolExecutor? = null

    @Volatile
    private var settingsStoreRef: AiSettingsStore? = null

    @Volatile
    private var aiRef: LlmEngine? = null

    @Volatile
    var aiModelLabel: String? = null
        private set

    @Volatile
    var aiBackendKind: EngineBackendKind = EngineBackendKind.NONE
        private set

    @Volatile
    private var aiLoaderRef: (suspend () -> LlmEngine?)? = null

    @Volatile
    var quickAnswer: (suspend (String) -> String?)? = { query ->
        withContext(Dispatchers.IO) { QuickWebClient.instantAnswer(query) }
    }

    /**
     * Live web-search grounding hook for active LLMs (e.g. 1B local Gemma/Qwen).
     * Returns a compact grounded prompt when web grounding is enabled and the
     * question benefits from fresh online information, or `null` to answer directly.
     */
    @Volatile
    var webGrounding: (suspend (String) -> String?)? = { query ->
        val enabled = settingsStoreRef?.current()?.webGroundingEnabled ?: true
        if (!enabled || !WebGroundingDecider.shouldSearch(query)) {
            null
        } else {
            withContext(Dispatchers.IO) {
                val snippets = WebSearchClient.search(query)
                if (snippets.isEmpty()) null else WebSearchClient.buildGroundedPrompt(query, snippets)
            }
        }
    }

    private val _engineStatus = MutableStateFlow(EngineStatus())
    val engineStatus: StateFlow<EngineStatus> = _engineStatus.asStateFlow()

    data class EngineStatus(
        val provider: AiProvider = AiProvider.TIER0_ONLY,
        val backendKind: EngineBackendKind = EngineBackendKind.NONE,
        val modelLabel: String = "Fast Offline",
        val loaded: Boolean = false,
        val loading: Boolean = false,
    )

    val isInstalled: Boolean
        get() = resolverRef != null && executorRef != null

    val ai: LlmEngine?
        get() = aiRef

    val settingsStore: AiSettingsStore?
        get() = settingsStoreRef

    fun install(
        resolver: IntentResolver,
        executor: ToolExecutor,
        settingsStore: AiSettingsStore? = null,
        aiLoader: (suspend () -> LlmEngine?)? = null,
    ) {
        resolverRef = resolver
        executorRef = executor
        settingsStoreRef = settingsStore
        aiLoaderRef = aiLoader
    }

    fun installAi(engine: LlmEngine, modelLabel: String = badgeFor(engine)) {
        aiRef?.close()
        aiRef = engine
        aiModelLabel = modelLabel
        aiBackendKind = engine.backendKind
        _engineStatus.value = _engineStatus.value.copy(
            backendKind = engine.backendKind,
            modelLabel = modelLabel,
            loaded = engine.isReady,
            loading = false,
        )
    }

    fun badgeFor(engine: LlmEngine): String = when (engine.backendKind) {
        EngineBackendKind.NPU -> "${engine.modelLabel} · NPU"
        EngineBackendKind.GPU -> "${engine.modelLabel} · GPU"
        EngineBackendKind.CPU -> "${engine.modelLabel} · CPU"
        EngineBackendKind.AICORE_GEMINI_NANO -> "Gemini Nano"
        EngineBackendKind.CLOUD_API -> engine.modelLabel
        EngineBackendKind.NONE -> "Fast Offline"
    }

    fun updateStatus(
        provider: AiProvider,
        modelLabel: String,
        backendKind: EngineBackendKind = aiBackendKind,
        loaded: Boolean = aiRef?.isReady == true,
        loading: Boolean = false,
    ) {
        _engineStatus.value = EngineStatus(
            provider = provider,
            backendKind = backendKind,
            modelLabel = modelLabel,
            loaded = loaded,
            loading = loading,
        )
    }

    /** Lazy on-demand AI loader invoked by [com.assistant.voiceinteraction.pipeline.CommandPipeline]. */
    suspend fun ensureAi(): LlmEngine? {
        aiRef?.takeIf { it.isReady }?.let { return it }
        return aiLoaderRef?.invoke()
    }

    /** Closes the resident AI engine and frees its RAM; Tier 0 stays instant. */
    fun releaseModels() {
        aiRef?.close()
        aiRef = null
        _engineStatus.value = _engineStatus.value.copy(loaded = false, loading = false)
    }

    val resolver: IntentResolver
        get() = requireNotNull(resolverRef) {
            "AssistantRuntime.install() was not called — is AssistantApplication in the manifest?"
        }

    val executor: ToolExecutor
        get() = requireNotNull(executorRef) {
            "AssistantRuntime.install() was not called — is AssistantApplication in the manifest?"
        }
}

object AssistantState {
    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active.asStateFlow()

    internal fun onReady() {
        _active.value = true
    }

    internal fun onShutdown() {
        _active.value = false
    }
}
