package com.assistant.voiceinteraction

import com.assistant.intent.IntentResolver
import com.assistant.tools.ToolExecutor
import com.assistant.voiceinteraction.pipeline.ChatHandler
import com.assistant.voiceinteraction.pipeline.Tier1Handler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide composition root for the assistant runtime.
 *
 * Deliberately not Hilt. Phase 2 has two dependencies, and a DI framework would
 * mean KSP (kapt is incompatible with AGP 9's built-in Kotlin) for no gain.
 * Revisit in Phase 3, when the model engine, download manager and catalogue give
 * there something worth wiring.
 *
 * It has to be a process-wide `object` rather than a constructor argument
 * because the system — not us — instantiates the VoiceInteractionService and the
 * session. The only hook we get is `Application.onCreate`, and it runs in every
 * process of the app that starts, so installing there covers both.
 */
object AssistantRuntime {

    @Volatile
    private var resolverRef: IntentResolver? = null

    @Volatile
    private var executorRef: ToolExecutor? = null

    /**
     * Tier 1 of the cascade. Null until a model file is present on disk, which is
     * the same condition that makes it useful — an engine over a missing file
     * would either crash or answer nonsense.
     */
    @Volatile
    private var tier1Ref: Tier1Handler? = null

    /** Path of the model file Tier 1 was built over, for the settings UI. */
    @Volatile
    var tier1ModelPath: String? = null
        private set

    val isInstalled: Boolean
        get() = resolverRef != null && executorRef != null

    /** True when a model file exists and Tier 1 can be tried. */
    val isTier1Ready: Boolean
        get() = tier1Ref != null

    fun install(resolver: IntentResolver, executor: ToolExecutor) {
        resolverRef = resolver
        executorRef = executor
    }

    /**
     * Makes the offline function-calling model reachable. Called once a model
     * file exists; safe to call again to swap models, because this replaces
     * rather than accumulates.
     */
    fun installTier1(handler: Tier1Handler, modelPath: String) {
        // The previous handler owns an engine with a native handle, and the JNI
        // side crashes rather than frees if it is dropped without close.
        tier1Ref?.close()
        tier1Ref = handler
        tier1ModelPath = modelPath
    }

    /**
     * Tier 2 of the cascade: the chat model.
     *
     * Null until a chat bundle is present, which is the same condition that makes
     * it useful. The pipeline treats null as "no chat stage" and returns
     * [com.assistant.voiceinteraction.pipeline.CommandResult.Escalated], so
     * installing nothing here is the pre-download state and not a fault.
     */
    @Volatile
    private var tier2Ref: ChatHandler? = null

    /** Path of the chat model Tier 2 was built over, for the settings UI. */
    @Volatile
    var tier2ModelPath: String? = null
        private set

    fun installTier2(handler: ChatHandler, modelPath: String) {
        // Same reason as Tier 1: a dropped engine with a live native handle
        // crashes rather than frees.
        tier2Ref?.close()
        tier2Ref = handler
        tier2ModelPath = modelPath
    }

    /** Null when no chat model is installed. */
    val tier2: ChatHandler?
        get() = tier2Ref

    /**
     * Closes both model engines and forgets them, freeing their RAM.
     *
     * Called when the app goes to the background: the two engines are the
     * largest residents in the process, and the user accepted the reload wait.
     * Safe for in-flight turns — a closed engine reports not-ready, so Tier 1
     * and Tier 2 decline and the cascade degrades to
     * [com.assistant.voiceinteraction.pipeline.CommandResult.Escalated]
     * instead of crashing. The pipeline reads both tiers live per turn (not
     * captured at construction), so existing pipelines pick up the reload
     * without being rebuilt. Model *paths* are kept: the files are still
     * staged, only the resident engines are gone.
     */
    fun releaseModels() {
        tier1Ref?.close()
        tier1Ref = null
        tier2Ref?.close()
        tier2Ref = null
    }

    val resolver: IntentResolver
        get() = requireNotNull(resolverRef) {
            "AssistantRuntime.install() was not called — is AssistantApplication in the manifest?"
        }

    val executor: ToolExecutor
        get() = requireNotNull(executorRef) {
            "AssistantRuntime.install() was not called — is AssistantApplication in the manifest?"
        }

    /** Null when no model is installed, which is the pre-download state. */
    val tier1: Tier1Handler?
        get() = tier1Ref
}

/**
 * Whether the system currently treats this app as *the* assistant.
 *
 * The role can be granted or revoked from Settings while we're running, so this
 * is a flow rather than a one-shot check. [AssistantVoiceInteractionService.onReady]
 * and [onShutdown] are the authoritative signals.
 */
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
