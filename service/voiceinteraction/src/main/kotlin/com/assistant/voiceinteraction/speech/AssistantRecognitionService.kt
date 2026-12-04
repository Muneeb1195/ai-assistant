package com.assistant.voiceinteraction.speech

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionService
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * The assistant's own speech recognizer.
 *
 * Two jobs, and the first one is the surprising one: **declaring this service is
 * what makes the app eligible to be the assistant.** AOSP's
 * `AssistantRoleBehavior.isAssistantVoiceInteractionService()` refuses any
 * `VoiceInteractionService` whose `android.voice_interaction` metadata is missing
 * a `recognitionService`, `sessionService`, or `supportsAssist` — so without this
 * class, the system will never offer the app the ROLE_ASSISTANT grant, and the
 * gesture never reaches us.
 *
 * The second job is what the service actually does: forward `startListening` to
 * the device's own recognizer, with `EXTRA_PREFER_OFFLINE` forced on so the
 * assistant still works in airplane mode.
 *
 * ## Why delegation instead of the default recognizer
 *
 * The obvious implementation is `SpeechRecognizer.createSpeechRecognizer(ctx)`,
 * which binds to whatever recognizer the system currently prefers. That is a bug
 * waiting to happen: once this app *is* the assistant, the system may well point
 * `Settings.Secure.recognition_service` back at us, and then we would bind to
 * ourselves, forward to ourselves, and spin forever.
 *
 * So we resolve a target explicitly and **never fall back to the default**:
 *
 * 1. `Settings.Secure.recognition_service`, if it names something other than us.
 * 2. Otherwise every installed `RecognitionService` that isn't us, preferring
 *    system apps and then sorting by package name for determinism.
 *
 * If neither yields anything, we report an error to the caller and say so in the
 * log rather than silently recursing.
 *
 * ## What Phase 4 replaces
 *
 * The delegate target is the one place this class is Pixelly. A hard-offline
 * build holds a small KWS/ASR model in-process and skips step 1 and 2 entirely.
 * Everything above that — the callback plumbing, the offline preference, the
 * "don't recurse" rule — stays exactly as it is.
 */
class AssistantRecognitionService : RecognitionService() {

    private val sessions = ConcurrentHashMap<Callback, SpeechRecognizer>()

    override fun onStartListening(intent: Intent, listener: Callback) {
        val target = delegateComponent()
        if (target == null) {
            Log.e(TAG, "No non-self recognition service to delegate to")
            listener.error(SpeechRecognizer.ERROR_CLIENT)
            return
        }

        val recognizer = try {
            SpeechRecognizer.createSpeechRecognizer(applicationContext, target)
                .also {
                    it.setRecognitionListener(Forwarder(listener))
                    it.startListening(withOfflinePreference(intent))
                }
        } catch (e: Exception) {
            // createSpeechRecognizer throws when the target won't bind, which
            // happens when a recognizer is disabled between our query and the
            // bind. Better to fail one session than to crash the service.
            Log.e(TAG, "Could not delegate to $target", e)
            listener.error(SpeechRecognizer.ERROR_CLIENT)
            return
        }

        val previous = sessions.put(listener, recognizer)
        if (previous != null) {
            // Same client calling startListening twice without cancelling.
            // Honour the newer session; the old one is stale.
            Log.w(TAG, "Replacing an in-flight session for the same callback")
            previous.destroy()
        }
    }

    override fun onCancel(listener: Callback) {
        sessions.remove(listener)?.cancel()
    }

    override fun onStopListening(listener: Callback) {
        sessions[listener]?.stopListening()
    }

    override fun onDestroy() {
        sessions.values.forEach { it.destroy() }
        sessions.clear()
        super.onDestroy()
    }

    /**
     * The recognizer we forward to, never ourselves.
     *
     * Ordering is deliberate so a device with several recognizers behaves the
     * same way on every boot: system apps first (the preinstalled one is almost
     * always the good one), then alphabetical by package.
     */
    private fun delegateComponent(): ComponentName? {
        val preferred = Settings.Secure.getString(contentResolver, "recognition_service")
            ?.let { ComponentName.unflattenFromString(it) }
        if (preferred != null && preferred != ComponentName(packageName, javaClass.name)) {
            return preferred
        }
        return queryForDeviceRecognizer(packageName, packageManager)
    }

    private companion object {
        const val TAG = "AssistantASR"

        /**
         * The system's own setting is used verbatim when it exists, but absence
         * must not mean "let the network do it". Without this, the assistant
         * would stop understanding speech the moment WiFi was off, which is the
         * exact opposite of the point.
         *
         * Set before rather than after `startListening`: the recogniser reads
         * the extras when the session begins, not continuously.
         */
        fun withOfflinePreference(intent: Intent): Intent =
            Intent(intent).apply {
                if (!intent.hasExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE)) {
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                }
                // "free form" plain dictation is what a voice assistant needs;
                // the OS default of "web search" reframes the audio and gives
                // worse transcripts for our commands.
                if (!intent.hasExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL)) {
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                    )
                }
            }
    }
}

/**
 * Bridges the device recognizer's listener to our own [RecognitionService].
 *
 * One instance per listening session, so a failed client can't cross-talk into
 * another's transcript.
 */
private class Forwarder(private val listener: RecognitionService.Callback) :
    android.speech.RecognitionListener {

    override fun onReadyForSpeech(params: Bundle?) = listener.readyForSpeech(params ?: Bundle())
    override fun onBeginningOfSpeech() = listener.beginningOfSpeech()
    override fun onRmsChanged(rmsdB: Float) = listener.rmsChanged(rmsdB)
    override fun onBufferReceived(buffer: ByteArray) = listener.bufferReceived(buffer)
    override fun onEndOfSpeech() = listener.endOfSpeech()
    override fun onError(error: Int) = listener.error(error)
    override fun onResults(results: Bundle?) = listener.results(results ?: Bundle())
    override fun onPartialResults(partialResults: Bundle?) =
        listener.partialResults(partialResults ?: Bundle())

    override fun onEvent(eventType: Int, params: Bundle?) {
        // Neither RecognitionService nor our callers define an event channel,
        // and inventing one would only ever be read by us.
    }
}
