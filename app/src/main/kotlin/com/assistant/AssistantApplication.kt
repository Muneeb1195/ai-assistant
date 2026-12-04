package com.assistant

import android.app.Activity
import android.app.Application
import android.app.Application.ActivityLifecycleCallbacks
import android.content.pm.ApplicationInfo
import android.os.Bundle
import com.assistant.intent.IntentResolver
import com.assistant.llm.EngineBackendKind
import com.assistant.llm.LlmEngines
import com.assistant.llm.config.AiProvider
import com.assistant.llm.config.AiSettingsStore
import com.assistant.llm.config.AssistantSettings
import com.assistant.llm.model.TierModelResolver
import com.assistant.model.RoutingTier
import com.assistant.platform.AndroidClock
import com.assistant.tools.IntentToolExecutor
import com.assistant.voiceinteraction.AssistantRuntime
import com.assistant.voiceinteraction.pipeline.ChatHandler
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Process-wide composition root.
 *
 * Lightweight by default: cold start installs only Tier 0 (0 MB LLM RAM, <150 ms)
 * and loads the user's selected single AI backend lazily on the first open-ended
 * escalation (or optionally in background if `prewarmModelOnLaunch` is enabled).
 */
class AssistantApplication : Application() {

    private lateinit var settingsStore: AiSettingsStore
    private lateinit var executor: IntentToolExecutor
    private val bootScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val loadMutex = Mutex()
    private val foregroundGate = ForegroundGate()
    private var releaseJob: Job? = null

    @Volatile
    private var lastLoadedSignature: String? = null

    override fun onCreate() {
        super.onCreate()

        val debuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (debuggable) {
            Timber.plant(Timber.DebugTree())
        }

        settingsStore = AiSettingsStore(this)
        executor = IntentToolExecutor(applicationContext, AndroidClock)

        AssistantRuntime.install(
            resolver = IntentResolver(clock = AndroidClock),
            executor = executor,
            settingsStore = settingsStore,
            aiLoader = ::loadConfiguredAi,
        )

        registerActivityLifecycleCallbacks(foregroundTracker)

        // Observe settings changes so switching backends or models takes effect cleanly.
        bootScope.launch {
            settingsStore.settings.collect { cfg ->
                val sig = cfg.engineSignature()
                if (lastLoadedSignature != null && lastLoadedSignature != sig) {
                    AssistantRuntime.releaseModels()
                    lastLoadedSignature = null
                }
                AssistantRuntime.updateStatus(
                    provider = cfg.provider,
                    modelLabel = cfg.idleStatusLabel(),
                    backendKind = when (cfg.provider) {
                        AiProvider.TIER0_ONLY -> EngineBackendKind.NONE
                        AiProvider.LOCAL_LITERT -> EngineBackendKind.GPU
                        AiProvider.AICORE_NANO -> EngineBackendKind.AICORE_GEMINI_NANO
                        AiProvider.REMOTE_API -> EngineBackendKind.CLOUD_API
                    },
                    loaded = AssistantRuntime.ai?.isReady == true,
                )
                if (cfg.prewarmModelOnLaunch && cfg.provider != AiProvider.TIER0_ONLY && AssistantRuntime.ai == null) {
                    loadConfiguredAi()
                }
            }
        }
    }

    private suspend fun loadConfiguredAi(): ChatHandler? = loadMutex.withLock {
        val cfg = settingsStore.current()
        val sig = cfg.engineSignature()
        AssistantRuntime.ai?.takeIf { it.isReady && lastLoadedSignature == sig }?.let { return it }

        if (cfg.provider == AiProvider.TIER0_ONLY) {
            AssistantRuntime.updateStatus(
                provider = AiProvider.TIER0_ONLY,
                modelLabel = "Fast Offline",
                backendKind = EngineBackendKind.NONE,
                loaded = false,
            )
            return null
        }

        AssistantRuntime.updateStatus(
            provider = cfg.provider,
            modelLabel = cfg.idleStatusLabel(),
            loading = true,
        )

        val engine = withContext(Dispatchers.IO) {
            when (cfg.provider) {
                AiProvider.TIER0_ONLY -> null

                AiProvider.LOCAL_LITERT -> {
                    val modelsDir = File(filesDir, "models")
                    val choice = TierModelResolver.resolve(
                        sandbox = modelsDir,
                        tier = RoutingTier.CHAT_MODEL,
                        preferredPath = cfg.localModelPath,
                    )
                    if (choice == null) {
                        Timber.i("Local AI selected but no .litertlm file staged in %s", modelsDir)
                        null
                    } else {
                        LlmEngines.forLocalModel(
                            modelPath = choice.file.absolutePath,
                            executor = executor,
                            cacheDir = cacheDir.absolutePath,
                            preference = cfg.localAccelerator,
                        )
                    }
                }

                AiProvider.AICORE_NANO -> {
                    LlmEngines.forAiCore()
                }

                AiProvider.REMOTE_API -> {
                    val apiCfg = cfg.toRemoteApiConfig()
                    if (apiCfg.isConfigured) LlmEngines.forRemoteApi(apiCfg) else null
                }
            }
        }

        if (engine == null || !engine.isReady) {
            engine?.close()
            AssistantRuntime.updateStatus(
                provider = cfg.provider,
                modelLabel = cfg.idleStatusLabel(),
                loaded = false,
                loading = false,
            )
            return null
        }

        val handler = ChatHandler(engine = engine)
        val badge = when (engine.backendKind) {
            EngineBackendKind.NPU -> "${engine.modelLabel} · NPU"
            EngineBackendKind.GPU -> "${engine.modelLabel} · GPU"
            EngineBackendKind.CPU -> "${engine.modelLabel} · CPU"
            EngineBackendKind.AICORE_GEMINI_NANO -> "Gemini Nano"
            EngineBackendKind.CLOUD_API -> engine.modelLabel
            EngineBackendKind.NONE -> "Fast Offline"
        }
        AssistantRuntime.installAi(handler, badge)
        lastLoadedSignature = sig
        Timber.i("Installed AI engine: %s (%s)", badge, engine.backendKind)
        handler
    }

    private val foregroundTracker = object : ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) {
            if (foregroundGate.onStarted()) {
                releaseJob?.cancel()
                releaseJob = null
            }
        }

        override fun onActivityStopped(activity: Activity) {
            if (foregroundGate.onStopped()) {
                releaseJob?.cancel()
                releaseJob = bootScope.launch {
                    delay(ForegroundGate.RELEASE_GRACE_MS)
                    if (foregroundGate.shouldRelease(System.currentTimeMillis())) {
                        Timber.i("Backgrounded past grace; offloading resident AI engine")
                        AssistantRuntime.releaseModels()
                        lastLoadedSignature = null
                    }
                }
            }
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    private fun AssistantSettings.engineSignature(): String =
        "$provider|$localModelPath|$localAccelerator|$remotePreset|$remoteBaseUrl|$remoteApiKey|$remoteModel"

    private fun AssistantSettings.idleStatusLabel(): String = when (provider) {
        AiProvider.TIER0_ONLY -> "Fast Offline"
        AiProvider.LOCAL_LITERT -> localModelPath?.let { File(it).nameWithoutExtension.replace('_', ' ').take(20) }
            ?: "Local GPU"
        AiProvider.AICORE_NANO -> "Gemini Nano"
        AiProvider.REMOTE_API -> remoteModel.ifBlank { remotePreset.displayName }.take(22)
    }
}
