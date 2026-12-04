package com.assistant.voiceinteraction

import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import timber.log.Timber

/**
 * The assistant's post-gesture surface.
 *
 * The design decision here: **a session hands off to an Activity rather than
 * drawing its own window.**
 *
 * A `VoiceInteractionSession` gets you a `Window` with a `DecorView`, and that
 * is enough for "show a spinner". It is not enough for a command surface, because
 * a command surface needs a real keyboard, a runtime permission prompt for
 * RECORD_AUDIO, and `onNewIntent` semantics for follow-up commands — none of
 * which a borrowed window handles gracefully. `startAssistantActivity` (API 33+,
 * which our minSdk allows) is the supported way to do exactly this handoff.
 *
 * So this class stays nearly empty on purpose, and [AssistantActivity] owns the UI.
 */
class AssistantSession(context: android.content.Context) : VoiceInteractionSession(context) {

    /**
     * One launch per activation. Both [onHandleAssist] and [onShow] can fire for
     * a single gesture and the order isn't guaranteed, so a latch beats relying
     * on either callback alone. Cheap insurance against the assistant opening twice.
     */
    private var launchedThisActivation = false

    // Platform signature is non-null: onHandleAssist(AssistState).
    override fun onHandleAssist(state: AssistState) {
        super.onHandleAssist(state)
        Timber.tag(TAG).i("onHandleAssist — gesture reached the assistant")
        launchAssistant(assistData = null)
    }

    // Deprecated since API 30, but it is still the path "assist from within an
    // app" (and some screenshot assists) take, and dropping it would silently
    // stop half the entry points. Forward it, don't act on it yet.
    @Deprecated("Superseded by onHandleAssist; retained so secondary entry points still work")
    override fun onHandleAssistSecondary(
        data: Bundle?,
        structure: android.app.assist.AssistStructure?,
        content: android.app.assist.AssistContent?,
        index: Int,
        count: Int,
    ) {
        super.onHandleAssistSecondary(data, structure, content, index, count)
        launchAssistant(assistData = data)
    }

    /**
     * Screenshot assist and "assist from within an app" reach the session this
     * way without ever calling [onHandleAssist]. Phase 4 is where the actual
     * [android.app.assist.AssistStructure] gets used; right now it's forwarded
     * and ignored.
     */
    override fun onShow(assistData: Bundle?, showFlags: Int) {
        super.onShow(assistData, showFlags)
        Timber.tag(TAG).i("onShow (flags=%d)", showFlags)
        launchAssistant(assistData)
    }

    override fun onHide() {
        launchedThisActivation = false
        super.onHide()
    }

    private fun launchAssistant(assistData: Bundle?) {
        if (launchedThisActivation) {
            return
        }
        launchedThisActivation = true

        val intent = Intent(context, AssistantActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (assistData != null) {
                putExtra(AssistantActivity.EXTRA_ASSIST, assistData)
            }
        }
        startAssistantActivity(intent)

        // Nothing left for this window to draw; the Activity is the UI now.
        hide()
    }

    companion object {
        private const val TAG = "Session"
    }
}
