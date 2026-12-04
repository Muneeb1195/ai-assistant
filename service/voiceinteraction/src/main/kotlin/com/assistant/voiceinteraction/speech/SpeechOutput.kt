package com.assistant.voiceinteraction.speech

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import java.util.Locale
import timber.log.Timber

data class VoiceOption(
    val name: String,
    val label: String,
    val localeTag: String,
    val isHd: Boolean,
    val requiresNetwork: Boolean,
)

/**
 * Speaks the assistant's replies using Android's TTS engine, with support for
 * user-selectable HD/neural voices, automatic offline fallback, and live preview.
 */
class SpeechOutput(
    private val context: Context,
    private val onReady: (Boolean) -> Unit = {},
) : SpeechOutputPort {
    private var engineReady = false
    private var speechRate = 1.0f
    private var preferredVoiceName: String? = null
    private var allowOnlineVoices: Boolean = true
    private var utteranceCounter = 0

    private var engine: TextToSpeech? = TextToSpeech(context, ::onInit)

    override val ready: Boolean get() = engineReady

    override fun setSpeechRate(rate: Float) {
        speechRate = rate.coerceIn(0.6f, 1.8f)
        if (engineReady) {
            engine?.setSpeechRate(speechRate)
        }
    }

    override fun applyVoicePreference(voiceName: String?, allowOnline: Boolean) {
        preferredVoiceName = voiceName?.takeIf { it.isNotBlank() }
        allowOnlineVoices = allowOnline
        if (engineReady) {
            pickVoice()
        }
    }

    override fun availableVoices(): List<VoiceOption> {
        val e = engine ?: return emptyList()
        if (!engineReady) return emptyList()
        val deviceLang = SpeechInput.defaultRecognizerLocale(context).language
        val installed = runCatching { e.voices }.getOrNull().orEmpty()
        return installed
            .filter { it.locale.language == deviceLang || it.locale.language == "en" }
            .sortedWith(
                compareByDescending<Voice> { it.quality }
                    .thenByDescending { it.locale == Locale.US || it.locale == Locale.UK }
                    .thenBy { it.name }
            )
            .take(18)
            .mapIndexed { idx, v ->
                val region = v.locale.displayCountry.ifBlank { v.locale.toLanguageTag() }
                val tier = when {
                    v.isNetworkConnectionRequired -> "HD Online"
                    v.quality >= Voice.QUALITY_HIGH -> "HD Offline"
                    else -> "Offline"
                }
                val shortCode = v.name.substringAfterLast('-').uppercase().take(6)
                VoiceOption(
                    name = v.name,
                    label = "$region · $shortCode ($tier)",
                    localeTag = v.locale.toLanguageTag(),
                    isHd = v.quality >= Voice.QUALITY_HIGH || v.isNetworkConnectionRequired,
                    requiresNetwork = v.isNetworkConnectionRequired,
                )
            }
    }

    override fun previewVoice(voiceName: String?) {
        applyVoicePreference(voiceName, allowOnlineVoices)
        speak("Hi! This is how I sound when reading your answers aloud.")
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

    private fun pickVoice() {
        val engine = engine ?: return
        val installed = runCatching { engine.voices }.getOrNull().orEmpty()

        val explicit = preferredVoiceName?.let { target ->
            installed.firstOrNull { it.name == target }
        }
        if (explicit != null) {
            engine.setVoice(explicit)
            Timber.tag(TAG).i("selected user voice %s (%s)", explicit.name, explicit.locale.toLanguageTag())
            return
        }

        val device = SpeechInput.defaultRecognizerLocale(context)
        val picked = VoicePicker.selectVoice(
            voices = installed,
            preferred = VoicePicker.preferredLocales(device),
            allowNetwork = allowOnlineVoices,
        ) ?: VoicePicker.selectVoice(
            voices = installed,
            preferred = VoicePicker.preferredLocales(device),
            allowNetwork = false,
        )
        if (picked == null) {
            engine.language = Locale.US
            return
        }
        engine.setVoice(picked)
        Timber.tag(TAG).i("picked voice %s (%s, net=%s)", picked.name, picked.locale.toLanguageTag(), picked.isNetworkConnectionRequired)
    }

    override fun speak(text: String) {
        enqueue(text, TextToSpeech.QUEUE_FLUSH)
    }

    override fun speakAppend(text: String) {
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

    override fun stop() {
        engine?.stop()
    }

    override fun release() {
        engine?.shutdown()
        engine = null
        engineReady = false
    }

    private companion object {
        const val TAG = "SpeechOut"
    }
}
