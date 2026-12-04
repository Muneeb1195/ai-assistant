package com.assistant

import android.app.Activity
import android.app.Application
import android.app.Application.ActivityLifecycleCallbacks
import android.content.pm.ApplicationInfo
import android.os.Bundle
import com.assistant.intent.IntentResolver
import com.assistant.llm.LlmEngines
import com.assistant.llm.model.TierModelResolver
import com.assistant.model.RoutingTier
import com.assistant.platform.AndroidClock
import com.assistant.tools.IntentToolExecutor
import com.assistant.voiceinteraction.AssistantRuntime
import com.assistant.voiceinteraction.pipeline.ChatHandler
import com.assistant.voiceinteraction.pipeline.Tier1Handler
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Composition root.
 *
 * Every process of the app runs this, and the session service can be started by
 * the system into whichever process it is bound to, so this is the only place
 * [AssistantRuntime] can be installed reliably. If the service is missing from
 * the manifest, [AssistantRuntime] throws a readable error rather than a
 * confusing no-op.
 */
class AssistantApplication : Application() {

    override fun onCreate() {
        super.onCreate()

        // AGP 9 does not generate BuildConfig by default (the feature is
        // deprecated), and turning it back on just for this is not worth it.
        val debuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (debuggable) {
            Timber.plant(Timber.DebugTree())
        }

        AssistantRuntime.install(
            resolver = IntentResolver(clock = AndroidClock),
            executor = IntentToolExecutor(applicationContext, AndroidClock),
        )

        // OFF THE MAIN THREAD. Loading two models synchronously here was measured
        // to ANR: Tier 1 takes about 5 s and Tier 2 11-36 s on the Tensor G3, and
        // Android force-finished MainActivity with "Application Not Responding"
        // before either finished. The app looked dead and then vanished.
        //
        // `AssistantRuntime` is @Volatile and every accessor tolerates a model that
        // is not there yet, so a question that arrives mid-load degrades to
        // `Escalated` instead of blocking. That is the right failure: the router
        // and Tier 1 are up within seconds, and the chat tier joins when it is
        // ready.
        registerActivityLifecycleCallbacks(foregroundTracker)
        ensureModels()
    }

    /**
     * Foreground count. Zero means every activity is stopped — the user cannot
     * see or hear us — so both engines are offloaded by [AssistantRuntime]
     * .releaseModels once a grace period has fully elapsed. The first turn
     * after a return degrades to Escalated while the reload runs; the user
     * accepted that wait. Voice invocations come through AssistantActivity,
     * so they are counted here too — there is no separate service path to
     * track.
     *
     * ⛔ The counter MUST NOT release the moment it hits zero. On device the
     * old code logged "Backgrounded; offloading both models" twice in one
     * process lifetime while the app stayed alive — a transient stop (screen
     * off during an adb session counts) released the models out from under a
     * boot load that was still running. [ForegroundGate] carries the clamp
     * and the grace; this class only schedules the delayed check.
     */
    private val foregroundGate = ForegroundGate()

    private var releaseJob: Job? = null

    private val foregroundTracker = object : ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) {
            if (foregroundGate.onStarted()) {
                releaseJob?.cancel()
                releaseJob = null
                ensureModels()
            }
        }

        override fun onActivityStopped(activity: Activity) {
            if (foregroundGate.onStopped()) {
                releaseJob?.cancel()
                releaseJob = bootScope.launch {
                    delay(ForegroundGate.RELEASE_GRACE_MS)
                    if (foregroundGate.shouldRelease(System.currentTimeMillis())) {
                        Timber.i("Backgrounded past the grace; offloading both models")
                        AssistantRuntime.releaseModels()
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

    private val loadLock = Any()
    private var loading = false

    /**
     * Starts any missing model load, exactly once at a time. Idempotent:
     * tiers that are already resident are skipped, and a load already in
     * flight suppresses a second one (the installers replace, so overlap is
     * safe but wasteful — this avoids the waste).
     *
     * A release that lands mid-load is harmless: whichever finishes last
     * wins via the installers' close-previous rule, and the next foreground
     * or background event corrects the residue.
     */
    private fun ensureModels() {
        synchronized(loadLock) {
            if (loading) return
            if (AssistantRuntime.isTier1Ready && AssistantRuntime.tier2 != null) return
            loading = true
        }
        bootScope.launch {
            try {
                // Concurrent: Tier 1 init is CPU mmap plus threads while Tier 2 is
                // NPU compile, so they overlap on different resources and wall time
                // drops toward the slower of the two rather than the sum. Both
                // installers touch independent @Volatile refs, so no ordering is
                // needed. ⛔ Unmeasured on device: if disk contention makes this
                // slower than sequential, revert to two plain calls and time both.
                val tier1 = async { if (!AssistantRuntime.isTier1Ready) installTier1() }
                val tier2 = async { if (AssistantRuntime.tier2 == null) installTier2() }
                tier1.await()
                tier2.await()
            } finally {
                synchronized(loadLock) { loading = false }
            }
        }
    }

    /** Loads the models. See onCreate for why the two loads overlap. */
    private val bootScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Loads the Tier 2 chat model if one is present on disk.
     *
     * **Eager, unlike Tier 1** — but eager *on a background thread*, not on the
     * main thread. Measured on the Tensor G3, Gemma 3 takes 11–36 s to initialise.
     * Loading it lazily means the first question a voice user asks waits that
     * long with no feedback; loading it on the main thread means the app is
     * force-finished as unresponsive before it finishes. Both were measured. The
     * load is therefore *started* at startup and left to run, so it overlaps with
     * the user's first action instead of blocking it.
     *
     * A missing file is the normal pre-download state: [AssistantRuntime.tier2]
     * stays null and the pipeline keeps returning
     * [com.assistant.voiceinteraction.pipeline.CommandResult.Escalated].
     */
    private fun installTier2() {
        val choice = findModel(RoutingTier.CHAT_MODEL)
        val model = choice?.file ?: run {
            Timber.d("Tier 2: no chat model file present yet; cascade stops at Tier 1")
            return
        }

        // Same boundary as Tier 1: :service:llm is the only module that names a
        // LiteRT-LM backend, because nothing here imports LiteRT-LM.
        val engine = LlmEngines.forChat(
            modelPath = model.absolutePath,
            executor = IntentToolExecutor(applicationContext, AndroidClock),
            cacheDir = cacheDir.absolutePath,
            npuLibraryDir = File(filesDir, "npu").absolutePath,
            acceleratorOnly = choice.acceleratorOnly,
        )
        if (!engine.isReady) {
            // Degrade to Tier 1 rather than installing a handler that declines
            // every question — a loaded-but-dead Tier 2 is harder to diagnose
            // than an absent one, because the logs would show it being tried.
            Timber.w("Tier 2: engine did not come up over ${model.name}; staying at Tier 1")
            engine.close()
            return
        }
        AssistantRuntime.installTier2(
            handler = ChatHandler(engine = engine),
            modelPath = model.absolutePath,
        )
        Timber.i("Tier 2: installed over ${model.name} (${model.mib()} MiB)")
        choice.note().takeIf { it.isNotEmpty() }?.let { Timber.i("Tier 2: $it") }
    }

    /**
     * Loads the Tier 1 function-calling model if one is present on disk.
     *
     * This runs in *every* process of the app, which is deliberate: the system
     * can bind the VoiceInteractionService into whichever process it likes, and
     * the only hook that covers all of them is here. It also means the cost is
     * paid more than once on a cold start, which is why [Tier1Handler] is built
     * lazily rather than eagerly — see its own docs.
     *
     * A missing file is the normal pre-download state, not an error: the cascade
     * degrades to Tier 0 and the plan's download manager eventually puts the
     * file where this can find it.
     */
    private fun installTier1() {
        val choice = findModel(RoutingTier.FUNCTION_CALLING)
        val model = choice?.file ?: run {
            Timber.d("Tier 1: no model file present yet; cascade runs Tier 0 only")
            return
        }

        // The backend choice (accelerator first, CPU fallback) and its evidence live
        // inside :service:llm — LlmEngines is the only module allowed to name a
        // LiteRT-LM backend, because nothing here imports LiteRT-LM.
        val engine = LlmEngines.forTier1(
            modelPath = model.absolutePath,
            executor = IntentToolExecutor(applicationContext, AndroidClock),
            cacheDir = cacheDir.absolutePath,
            // Same staging dir the device-gate benchmark uses: the Tensor NPU dispatch
            // library is not in litertlm-android, it is staged into the sandbox so
            // Backend.NPU(dir) can dlopen it. Without this an AOT bundle, which has no
            // CPU graph, cannot be loaded at all.
            npuLibraryDir = File(filesDir, "npu").absolutePath,
            // Tell the factory what shape of bundle this is instead of letting it
            // discover it by failing: a doomed CPU attempt costs a failed init and an
            // alarming error line on every cold start of every process.
            acceleratorOnly = choice.acceleratorOnly,
        )
        AssistantRuntime.installTier1(
            handler = Tier1Handler(engine = engine, clock = AndroidClock),
            modelPath = model.absolutePath,
        )
        Timber.i("Tier 1: installed over ${model.name} (${model.mib()} MiB)")
        choice.note().takeIf { it.isNotEmpty() }?.let { Timber.i("Tier 1: $it") }
    }

    /**
     * Resolves which bundle a tier should load, and whether it can run on the CPU.
     *
     * Preferring the accelerator bundle is per-tier, not global: the sandbox holds
     * several *different* models at once, so one size-based rule picked the wrong
     * one and quietly ran Tier 1 on the CPU.
     */
    private fun findModel(tier: RoutingTier): TierModelResolver.Choice? =
        TierModelResolver.resolve(File(filesDir, "models"), tier)

    private fun File.mib(): Long = length() / (1024 * 1024)
}
