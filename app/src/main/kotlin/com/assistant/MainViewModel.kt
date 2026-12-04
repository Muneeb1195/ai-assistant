package com.assistant

import android.app.Application
import android.app.role.RoleManager
import android.content.Intent
import android.os.Environment
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.assistant.intent.IntentResolver
import com.assistant.intent.registry.Catalog
import com.assistant.intent.routing.AssistantRules
import com.assistant.platform.AndroidClock
import com.assistant.tools.IntentToolExecutor
import com.assistant.tools.ToolOutcome
import com.assistant.voiceinteraction.AssistantRuntime
import com.assistant.voiceinteraction.pipeline.CommandPipeline
import com.assistant.voiceinteraction.pipeline.CommandResult
import com.assistant.llm.benchmark.BenchmarkRunner
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One-shot event: a delegated tool's intent plus an id the Activity uses to avoid
 * relaunching the same one on recomposition.
 */
data class PendingIntentLaunch(
    val intent: Intent,
    val id: Long,
)

data class MainUiState(
    val roleGranted: Boolean = false,
    val roleAvailable: Boolean = true,
    val resolverInstalled: Boolean = false,
    /** Tools the router can dispatch — [com.assistant.intent.registry.Catalog.size]. */
    val toolCount: Int = 0,
    /** Tier-0 grammar rules carrying those tools — a separate number, not the tool count. */
    val ruleCount: Int = 0,
    /**
     * Intent for another app, waiting for [MainActivity] to start it.
     *
     * Delegated tools have no API the assistant can call, so [ToolOutcome.Delegate]
     * hands back an intent. A ViewModel must not launch one — it outlives the
     * Activity — so it publishes it and the Activity fires it.
     */
    val pendingIntent: PendingIntentLaunch? = null,
    /** Last typed command and how Tier 0 answered it. */
    val lastTrace: String = "",
    val lastReply: String = "",
    /**
     * Display name of the Tier 1 model loaded by [AssistantRuntime], or null.
     *
     * Distinct from [benchResult]: this is the engine that answers commands,
     * while [benchResult] is a measurement nobody asked a question. The two
     * used to be conflated, which made the screen claim "none loaded" while
     * Tier 1 was live and answering.
     */
    val tier1Model: String? = null,
    /** Phase 3 backend measurement, in progress or complete. */
    val benchBusy: Boolean = false,
    val benchResult: String = "",
)

/**
 * State for the launcher screen.
 *
 * Keeps a *private* resolver and executor rather than reading them from
 * [com.assistant.voiceinteraction.AssistantRuntime] on purpose: this screen
 * exists to demonstrate the brain works, and the brain must not depend on
 * `Application.onCreate` having run.
 */
class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val resolver: IntentResolver = IntentResolver(clock = AndroidClock)

    private val pipeline = CommandPipeline(
        resolver = resolver,
        executor = IntentToolExecutor(application, AndroidClock),
        // Live reads: the app offloads both models in the background, so
        // captured handlers would go stale after one background cycle.
        // Null until a chat bundle is staged, in which case the pipeline keeps
        // returning Escalated exactly as it did before Tier 2 existed.
        tier1 = { AssistantRuntime.tier1 },
        tier2 = { AssistantRuntime.tier2 },
    )

    /** Monotonic id for [PendingIntentLaunch]; see the voice ViewModel for why. */
    private var nextIntentId = 0L

    private val _state = MutableStateFlow(
        MainUiState(
            toolCount = Catalog.size,
            ruleCount = AssistantRules(AndroidClock).all().size,
            tier1Model = AssistantRuntime.tier1ModelPath?.let {
                java.io.File(it).name
            },
        )
    )
    val state: StateFlow<MainUiState> = _state.asStateFlow()

    fun refreshRole() {
        val roleManager = getApplication<Application>()
            .getSystemService(RoleManager::class.java)
        _state.value = _state.value.copy(
            roleGranted = roleManager?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true,
            roleAvailable = roleManager?.isRoleAvailable(RoleManager.ROLE_ASSISTANT) == true,
        )
    }

    fun run(text: String) {
        if (text.isBlank()) return
        viewModelScope.launch {
            val result = withContext(Dispatchers.Default) { pipeline.handle(text) }
            _state.value = when (result) {
                is CommandResult.Handled -> {
                    // Same fix as the voice path: a Delegate outcome carries an
                    // intent for another app, and it has to reach an Activity or
                    // the tool silently does nothing.
                    val delegate = result.outcome as? ToolOutcome.Delegate
                    if (delegate != null) {
                        _state.value = _state.value.copy(
                            pendingIntent = PendingIntentLaunch(
                                intent = delegate.intent,
                                id = nextIntentId++,
                            ),
                        )
                    }
                    _state.value.copy(
                        lastReply = result.spoken,
                        lastTrace = "rule ${result.intent.ruleId} · " +
                            "%.0f%%".format(result.intent.confidence * 100f) +
                            " · " + result.intent.call.args.keys.joinToString(", ") +
                            if (delegate != null) " · delegated" else "",
                    )
                }

                is CommandResult.NeedsInput ->
                    _state.value.copy(lastReply = result.prompt, lastTrace = "clarify")

                is CommandResult.Chat ->
                    // Tier 2 answered. No rule fired and no tool ran, so the trace
                    // must not borrow the "rule … · confidence%" shape - that line
                    // is what tells the user which tier decided, and here the honest
                    // answer is "the chat model, with no tool involved".
                    _state.value.copy(
                        lastReply = result.text.ifBlank { "I don't know how to do that yet" },
                        lastTrace = "tier 2 · chat · ${result.text.length} chars",
                    )

                is CommandResult.Escalated ->
                    _state.value.copy(
                        lastReply = if (AssistantRuntime.isTier1Ready) {
                            // Tier 1 ran and declined: the model was asked and
                            // chose not to call a tool. That is a real answer
                            // from the cascade, not a missing feature.
                            "Tier 1 saw this and could not call a tool"
                        } else {
                            "Not handled offline — no chat model installed"
                        },
                        lastTrace = "escalated · ${result.intent.domains}",
                    )

                is CommandResult.Ignored ->
                    _state.value.copy(lastReply = "", lastTrace = "ignored")
            }
        }
    }

    fun installed() {
        // Kept as a one-liner so the screen can show it; no side effects.
        _state.value = _state.value.copy(resolverInstalled = true)
    }

    /** Called by the Activity *after* a delegated intent has been started. */
    fun consumePendingIntent() {
        _state.value = _state.value.copy(pendingIntent = null)
    }

    /**
     * Device gate. Loads a `.litertlm` from the sandbox, runs the library's own
     * benchmark across every backend this device might support, and reports
     * which one actually works.
     *
     * This exists because every published FunctionGemma number is a Snapdragon.
     * Nothing about a Tensor G3 can be inferred from them, so the only honest way
     * to pick a backend is to load the file and measure. [LlmEngines] encodes
     * the conclusion this button produced.
     */
    fun benchmarkModel(fileName: String = DEFAULT_MODEL_FILE) {
        if (_state.value.benchBusy) return
        _state.value = _state.value.copy(
            benchBusy = true,
            benchResult = "loading $fileName…",
        )
        viewModelScope.launch {
            val result = runCatching {
                var ambiguityNote = ""
                val cached = withContext(Dispatchers.IO) {
                    val sandbox = File(getApplication<Application>().filesDir, "models")
                    // Prefer the sandbox copy: /sdcard/Download is unreadable under scoped
                    // storage, and shell-pushed models land in files/models/ directly.
                    // ModelResolver names whichever bundle it skipped — it used to take
                    // the *smallest* one silently, which benchmarked the wrong target and
                    // reported success.
                    ModelResolver.resolve(sandbox, fileName, DEFAULT_MODEL_FILE)
                        ?.also { ambiguityNote = it.ambiguityNote() }
                        ?.file
                        ?: stageModel(getApplication(), fileName)
                }
                "loaded ${cached.name} (${cached.length() / (1024 * 1024)} MiB)"
                    .plus(if (ambiguityNote.isEmpty()) "" else "\n$ambiguityNote")
                    .also { msg -> _state.value = _state.value.copy(benchResult = msg) }
                val npuDir =
                    File(getApplication<Application>().filesDir, "npu").absolutePath
                BenchmarkRunner().run(
                    modelPath = cached.absolutePath,
                    prefillTokens = BENCH_PREFILL_TOKENS,
                    decodeTokens = BENCH_DECODE_TOKENS,
                    includeNpu = true,
                    // The Tensor NPU dispatch library is NOT in litertlm-android; it
                    // is built from source and staged into files/npu/ so that
                    // Backend.NPU(dir) can dlopen it. /data/local/tmp is shell-only
                    // and unreadable by the app, hence the sandbox copy.
                    npuLibraryDir = npuDir,
                ).summary()
            }
            _state.value = _state.value.copy(
                benchBusy = false,
                benchResult = result.getOrElse { "failed: ${it.message ?: it::class.java.simpleName}" },
            )
        }
    }

    private fun stageModel(app: Application, fileName: String): File {
        val source = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            fileName,
        )
        require(source.exists()) { "$fileName is not in Downloads" }
        val target = File(app.cacheDir, "models/$fileName")
        target.parentFile?.mkdirs()
        if (target.length() != source.length()) {
            source.inputStream().use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
        }
        return target
    }

    companion object {
        private const val DEFAULT_MODEL_FILE = "functiongemma-mobile-actions.litertlm"
        /**
         * 128 prefill tokens — what a *subsetted* tool schema actually costs, not
         * the 512 the published TTFT numbers assume. Measuring 512 would paint a
         * prettier picture than the thing we ship.
         */
        private const val BENCH_PREFILL_TOKENS = 128
        private const val BENCH_DECODE_TOKENS = 32
    }
}
