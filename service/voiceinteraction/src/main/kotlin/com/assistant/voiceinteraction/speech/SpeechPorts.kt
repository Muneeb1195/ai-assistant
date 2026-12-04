package com.assistant.voiceinteraction.speech

/** Narrow speech-recognition port; implemented by [SpeechInput] and testable fakes. */
interface SpeechInputPort {
    val isAvailable: Boolean
    fun hasMicPermission(): Boolean
    fun start()
    fun stop()
    fun release()
}

/** Narrow text-to-speech port; implemented by [SpeechOutput] and testable fakes. */
interface SpeechOutputPort {
    val ready: Boolean
    fun setSpeechRate(rate: Float)
    fun applyVoicePreference(voiceName: String?, allowOnline: Boolean)
    fun availableVoices(): List<VoiceOption>
    fun previewVoice(voiceName: String?)
    fun speak(text: String)
    fun speakAppend(text: String)
    fun stop()
    fun release()
}
