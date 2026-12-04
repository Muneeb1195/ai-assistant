package com.assistant

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.assistant.designsystem.theme.AssistantTheme
import com.assistant.ui.MainScreen
import timber.log.Timber

/**
 * The launcher activity has one real job: get the user to make this app their
 * assistant.
 *
 * Everything below that is optional. Until the role is granted the system never
 * binds the VoiceInteractionService, the assist gesture goes elsewhere, and the
 * rest of the app is inert — so the role flow is the first thing on screen.
 *
 * The button opens the *digital assistant* settings screen rather than a role
 * request dialog. That is deliberate: `ROLE_ASSISTANT` is not a requestable
 * role — the request activity accepts the call and then immediately reports
 * "Role is not requestable" — so the picker is the only screen from which the
 * user can actually make this app the assistant. Coming back from it, we re-ask
 * the system, which is the only honest source of truth.
 */
class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            AssistantTheme {
                val state by viewModel.state.collectAsStateWithLifecycle()

                // Delegated tools (alarm, timer, call, SMS, maps) belong to other
                // apps. The ViewModel publishes the intent; the Activity starts it.
                // Without this step every delegated tool was a no-op that still
                // spoke a success message.
                val pending = state.pendingIntent
                LaunchedEffect(pending?.id) {
                    if (pending != null) launchDelegated(pending.intent)
                }

                MainScreen(
                    state = state,
                    onEnableAssistant = ::requestAssistantRole,
                    onTryAssistant = ::openSession,
                    onRun = viewModel::run,
                    onBenchmark = viewModel::benchmarkModel,
                )
            }
        }

        viewModel.refreshRole()
    }

    /**
     * Re-reads the role when we come back from the digital-assistant settings
     * screen, where the user makes the choice that the request flow could not
     * offer.
     *
     * [onCreate] also calls this, so the first pass is correct without it.
     * Doing it again here covers returning from *any* route — the picker, the
     * app info screen, a Settings deep-link — which the old activity-result
     * callback did not. The system is the only source of truth for whether a
     * role is held, so asking it again is the honest default.
     */
    override fun onResume() {
        super.onResume()
        viewModel.refreshRole()
    }

    /**
     * `internal`, not private, so the regression test can call it: the bug this
     * guards against was a button that *looked* enabled and then opened a dialog
     * that only ever failed, which no amount of reading the code would have
     * caught. See `MainActivityTest`.
     */
    internal fun requestAssistantRole() {
        // `createRequestRoleIntent(ROLE_ASSISTANT)` is a dead end: the platform
        // reports the role as *available* (so this button would enable) but then
        // refuses the request with "Role is not requestable". The role is only
        // changeable by the user from the digital-assistant picker, which is
        // where they are sent instead. Verified on the emulator, where the
        // request flow failed immediately and this one lands on the settings
        // screen that actually offers the choice.
        startActivity(
            Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    /**
     * Starts an intent owned by another app, then clears the ViewModel's copy.
     *
     * Clear **after** the launch, never before: clearing first would discard the
     * intent on a failed launch and the tool would silently do nothing — the
     * exact bug this replaces.
     *
     * [SecurityException] is caught alongside [ActivityNotFoundException] because
     * they fail differently and neither is the caller's fault. `ACTION_SET_ALARM`
     * is refused with `Permission Denial` unless the caller holds
     * `SCHEDULE_EXACT_ALARM`, which the *user* can revoke from
     * "Alarms & reminders" at any time. Letting that through killed the whole
     * process — a routine "set an alarm for 7am" produced a correct Tier 1 tool
     * call and then a hard crash, which is why the feature looked broken rather
     * than denied.
     */
    private fun launchDelegated(intent: Intent) {
        try {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            Timber.tag(TAG).w("no handler for delegated intent", e)
        } catch (e: SecurityException) {
            Timber.tag(TAG).w("not permitted to start ${intent.action}", e)
        } finally {
            viewModel.consumePendingIntent()
        }
    }

    /**
     * Opens the real assistant surface, so the gesture path is exercisable
     * without performing a gesture. Indispensable while the phone is in a pocket.
     */
    private fun openSession() {
        startActivity(Intent(this, com.assistant.voiceinteraction.AssistantActivity::class.java))
    }

    private companion object {
        const val TAG = "MainActivity"
    }
}
