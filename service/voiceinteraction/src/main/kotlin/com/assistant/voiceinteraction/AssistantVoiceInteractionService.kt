package com.assistant.voiceinteraction

import android.content.ComponentName
import android.service.voice.VoiceInteractionService
import timber.log.Timber

/**
 * The assistant's identity.
 *
 * This service is what makes the app a *system assistant* rather than a widget:
 * the system binds it, asks for a hotword detector (Phase 5), and routes the
 * assist gesture to the session service named in our `android.voice_interaction`
 * metadata.
 *
 * Being installed and declared here is not enough. The user has to choose this
 * app as their assistant — that is the RoleManager flow in `MainActivity`, and
 * until it succeeds nothing in this file runs.
 */
class AssistantVoiceInteractionService : VoiceInteractionService() {

    override fun onCreate() {
        super.onCreate()
        val component = ComponentName(this, this::class.java)
        val alreadyActive = isActiveService(this, component)
        Timber.tag(TAG).i("created; already the active assistant = %s", alreadyActive)
        if (alreadyActive) AssistantState.onReady()
    }

    /**
     * The system accepted us as the assistant. This is the one callback that
     * proves the gesture now reaches this app, which makes it the signal the
     * Phase 2 gate is measured against.
     */
    override fun onReady() {
        super.onReady()
        Timber.tag(TAG).i("onReady — this app is now the system assistant")
        AssistantState.onReady()
    }

    override fun onShutdown() {
        Timber.tag(TAG).i("onShutdown — another app is now the system assistant")
        AssistantState.onShutdown()
        super.onShutdown()
    }

    companion object {
        private const val TAG = "VIS"
    }
}
