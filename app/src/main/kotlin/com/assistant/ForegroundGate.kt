package com.assistant

/**
 * Counts started/stopped activities into foreground/background signals.
 *
 * WHY THIS EXISTS AS ITS OWN CLASS
 * --------------------------------
 * The first version kept an `Int` in `AssistantApplication` and released the
 * models the moment it hit zero. On device that fired **twice in one process
 * lifetime while the app stayed alive**: a transient stop (screen off during
 * an adb session counts) released the models out from under a boot load that
 * was still running. Worse, the decrement was unguarded — one extra stop
 * drives the counter negative, after which it can *never* equal 0 or 1
 * again, so the feature silently dies: no release on real backgrounds, no
 * reload on real returns.
 *
 * Two rules fall out of that:
 *
 * 1. The counter **clamps at zero**. A stop with nothing started is a no-op,
 *    not a debt. The gate self-heals instead of desyncing permanently.
 * 2. Reaching zero **arms** a delayed release, it does not fire one. The
 *    caller waits out a grace period and then asks [shouldRelease]: only a
 *    still-backgrounded app whose grace has fully elapsed is offloaded.
 *    Screen-off blips and activity transitions come back inside the grace
 *    and cancel nothing because nothing was ever scheduled against them —
 *    the release simply never becomes due.
 *
 * Pure and Android-free on purpose: the clock is injected, so tests drive
 * time without sleeping.
 */
internal class ForegroundGate(
    private val clock: () -> Long = System::currentTimeMillis,
) {

    private var started = 0

    /**
     * Uptime-millis when the counter last reached zero, or null while at
     * least one activity is started. Set only on the 1 → 0 transition.
     */
    private var zeroSince: Long? = null

    /**
     * An activity started. Returns true only on the 0 → 1 transition, which
     * is when the caller must (re)start the models. Any return inside the
     * grace also clears the armed release, so a transient background never
     * offloads anything.
     */
    fun onStarted(): Boolean {
        started++
        return if (started == 1) {
            zeroSince = null
            true
        } else {
            false
        }
    }

    /**
     * An activity stopped. Returns true only on the 1 → 0 transition, which
     * is when the caller must arm the delayed release. A stop with nothing
     * started returns false and changes nothing — that is the clamp.
     */
    fun onStopped(): Boolean {
        if (started == 0) return false
        started--
        return if (started == 0) {
            zeroSince = clock()
            true
        } else {
            false
        }
    }

    /**
     * The delayed release calls this when the grace expires. Releases only
     * when the app is *still* backgrounded and the full grace has elapsed
     * since the 1 → 0 transition — a return in between cleared [zeroSince],
     * so the release never becomes due.
     */
    fun shouldRelease(now: Long): Boolean {
        val since = zeroSince ?: return false
        return started == 0 && now - since >= RELEASE_GRACE_MS
    }

    companion object {
        /**
         * How long the app must stay fully stopped before its models are
         * offloaded. A screen-off blip during an adb session is seconds; a
         * real switch-away lasts longer. Sixty seconds keeps the first kind
         * free and still reclaims memory from the second.
         */
        const val RELEASE_GRACE_MS = 60_000L
    }
}
