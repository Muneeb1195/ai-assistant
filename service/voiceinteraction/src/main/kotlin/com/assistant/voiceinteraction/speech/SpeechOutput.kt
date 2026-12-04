package com.assistant.voiceinteraction.speech

import android.content.Context
import android.speech.tts.TextToSpeech
import timber.log.Timber
import java.util.Locale

/**
 * Speaks the assistant's replies.
 *
 * The engine default voice is whatever the phone ships, which measured as the
 * old robotic one — so init picks the best installed offline English voice
 * via [VoicePicker] (device locale first, then en-PK regionals) instead of
 * trusting the default. No download, no API key, still fully offline.
 *
 * [ready] starts false and flips on the engine's init callback, and [speak]
 * silently drops anything said before that. The alternative (queueing) means the
 * first thing an assistant ever says arrives a second too late.
 */
class SpeechOutput(
    private val context: Context,
    private val onReady: (Boolean) -> Unit = {},
) {

    // Declared before the engine on purpose: the engine calls onInit from a
    // binder thread and could in principle run before this constructor finishes,
    // so every field it touches has to already exist.
    private var engineReady = false
    private var speechRate = 1.0f

    /** Guards against utterance-id reuse if speak() is called rapidly. */
    private var utteranceCounter = 0

    private var engine: TextToSpeech? = TextToSpeech(context, ::onInit)

    val ready: Boolean get() = engineReady

    fun setSpeechRate(rate: Float) {
        speechRate = rate.coerceIn(0.6f, 1.8f)
        if (engineReady) {
            engine?.setSpeechRate(speechRate)
        }
    }

    private fun onInit(status: Int) {
        engineReady = status == TextToSpeech.SUCCESS
        if (engineReady) {
            pickVoice()
            engine?.setSpeechRate(speechRate)
        }
        Timber.tag(TAG).i("init status=%d ready=%s", status, engineReady)
        onReady(engineReady)
    }

    /**
     * Probe plus picker. The probe comes first because nobody can enumerate
     * the phone's installed voices from outside the engine — `dumpsys` shows
     * no TTS service and the voice files sit behind a permission wall — so
     * the first run on a new phone reports exactly what is installed, and the
     * ranking in [VoicePicker] is chosen against that evidence, not assumed.
     */
    private fun pickVoice() {
        val engine = engine ?: return
        val installed = runCatching { engine.voices }.getOrNull().orEmpty()
        for (voice in installed.sortedBy { it.name }) {
            Timber.tag(TAG).i(
                "installed voice name=%s locale=%s quality=%d network=%s",
                voice.name,
                voice.locale.toLanguageTag(),
                voice.quality,
                voice.isNetworkConnectionRequired,
            )
        }
        // Same locale the recogniser is asked for: one identity for both
        // directions, so the voice the user hears matches the model that
        // listens to them.
        val device = SpeechInput.defaultRecognizerLocale(context)
        val picked = VoicePicker.selectVoice(installed, VoicePicker.preferredLocales(device))
        if (picked == null) {
            engine.language = Locale.US
            Timber.tag(TAG).w("no offline English voice installed; staying on US English")
            return
        }
        val result = engine.setVoice(picked)
        Timber.tag(TAG).i("picked voice %s (%s), setVoice=%d", picked.name, picked.locale.toLanguageTag(), result)
    }

    fun speak(text: String) {
        enqueue(text, TextToSpeech.QUEUE_FLUSH)
    }

    /** Appends a streamed sentence to the TTS queue without cutting off the current sentence. */
    fun speakAppend(text: String) {
        enqueue(text, TextToSpeech.QUEUE_ADD)
    }

    private fun enqueue(text: String, queueMode: Int) {
        val message = SpeechFormatter.spoken(text)
        if (message.isEmpty() || !engineReady) return
        val engine = engine ?: return
        utteranceCounter++
        val result = engine.speak(
            message,
            queueMode,
            null,
            "assistant-$utteranceCounter",
        )
        if (result == TextToSpeech.ERROR) {
            Timber.tag(TAG).w("speak failed for '%s'", message)
        }
    }

    /** Cut off mid-sentence — called when the user starts talking again. */
    fun stop() {
        engine?.stop()
    }

    fun release() {
        engine?.shutdown()
        engine = null
        engineReady = false
    }

    private companion object {
        const val TAG = "SpeechOut"
    }
}
