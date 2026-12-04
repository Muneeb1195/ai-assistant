package com.assistant.voiceinteraction

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.view.WindowCompat
import com.assistant.designsystem.theme.AssistantTheme
import com.assistant.voiceinteraction.ui.AssistantSessionScreen
import com.assistant.voiceinteraction.ui.AssistantSessionViewModel
import timber.log.Timber

/**
 * The assistant surface, reached from [AssistantSession] after the gesture.
 *
 * The microphone permission flow is the least elegant thing here and has to be:
 * holding the voice-interaction role is what gives an assistant its standing, but
 * RECORD_AUDIO is an ordinary runtime permission that the system never auto-grants,
 * even to the active assistant. And a [android.service.voice.VoiceInteractionSession]
 * has no `requestPermissions` path — which is the second reason the UI is an
 * Activity rather than a session window.
 *
 * Back dismisses rather than revealing the app behind, because the user did not
 * navigate here; a gesture opened this.
 */
class AssistantActivity : ComponentActivity() {

    private val viewModel: AssistantSessionViewModel by viewModels()

    private var lastPermissionRetryUtterance: String? = null
    private var lastRequestedPermission: String? = null

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                viewModel.listen()
            } else {
                Timber.tag(TAG).i("microphone denied — typed input still works")
            }
        }

    private val toolPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val retry = lastPermissionRetryUtterance
            val perm = lastRequestedPermission
            lastPermissionRetryUtterance = null
            lastRequestedPermission = null
            viewModel.consumePendingPermission(granted = granted, retryUtterance = retry)
            if (!granted && perm != null && !shouldShowRequestPermissionRationale(perm)) {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(Uri.fromParts("package", packageName, null)),
                )
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        onBackPressedDispatcher.addCallback(this) {
            viewModel.dismiss()
            finish()
        }

        setContent {
            AssistantTheme {
                val state by viewModel.state.collectAsState()

                // Delegated tools (alarm, timer, call, SMS, maps) have no API the
                // assistant can call — they are another app's job, and the
                // ViewModel cannot start one. So it publishes the intent and the
                // Activity launches it. This is the step whose absence made every
                // delegated tool a no-op while the assistant claimed success.
                val pending = state.pendingIntent
                LaunchedEffect(pending?.id) {
                    if (pending != null) launchDelegated(pending.intent)
                }

                val permReq = state.pendingPermission
                LaunchedEffect(permReq?.id) {
                    if (permReq != null) {
                        lastRequestedPermission = permReq.permission
                        lastPermissionRetryUtterance = permReq.retryUtterance
                        toolPermission.launch(permReq.permission)
                    }
                }

                AssistantSessionScreen(
                    state = state,
                    onMic = ::onMicClicked,
                    onSubmit = viewModel::submit,
                    onStop = viewModel::cancelGeneration,
                    onSpeak = viewModel::speak,
                    onDismiss = {
                        viewModel.dismiss()
                        finish()
                    },
                )
            }
        }

        // The user just made a deliberate gesture. Making them tap the mic again
        // before anything happens is the most assistant-felt friction there is.
        if (viewModel.hasMicPermission()) {
            if (savedInstanceState == null) viewModel.listen()
        } else {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    override fun onStop() {
        // Never hold the microphone across a backgrounding.
        viewModel.stopListening()
        super.onStop()
    }

    /**
 * Starts an intent another app owns, then clears the ViewModel's copy.
 *
 * Ordering matters: clear **after** the launch. Clearing first means a failed
 * launch loses the intent permanently and the tool silently does nothing — the
 * very bug this replaces. [ActivityNotFoundException] is caught and surfaced as
 * a spoken message rather than a crash, because "no app can do this" is a
 * routine outcome on a bare AOSP image, not an exceptional one.
 */
private fun intentHandlerLabel(intent: Intent): String? =
        packageManager
            .queryIntentActivities(intent, 0)
            .firstOrNull()
            ?.loadLabel(packageManager)
            ?.toString()

    /**
     * Starts an intent owned by another app, then clears the ViewModel's copy.
     *
     * Ordering matters: clear **after** the launch. Clearing first means a failed
     * launch loses the intent permanently and the tool silently does nothing — the
     * very bug this state exists to fix. [ActivityNotFoundException] is caught and
     * surfaced as a spoken message rather than a crash, because "no app can do
     * this" is a routine outcome on a bare AOSP image, not an exceptional one.
     */
    private fun launchDelegated(intent: Intent) {
    try {
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: ActivityNotFoundException) {
        Timber.tag(TAG).w("no handler for delegated intent", e)
        viewModel.reportLaunchFailure(
            intentHandlerLabel(intent) ?: "that app",
        )
    } finally {
        viewModel.consumePendingIntent()
    }
}

private fun onMicClicked() {
        if (viewModel.state.value.listening) {
            viewModel.stopListening()
            return
        }
        if (viewModel.hasMicPermission()) {
            viewModel.listen()
        } else {
            // Already denied once; a second identical prompt is spam, so send
            // the user somewhere they can fix it.
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.fromParts("package", packageName, null)),
            )
        }
    }

    companion object {
        private const val TAG = "AssistantActivity"

        /**
         * Bundle forwarded from [AssistantSession.onShow]. Phase 4 reads
         * `AssistStructure` out of it; today it is carried so the plumbing
         * exists and the Activity can ignore it without a signature change.
         */
        const val EXTRA_ASSIST = "com.assistant.voiceinteraction.extra.ASSIST"
    }
}
