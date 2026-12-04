package com.assistant.voiceinteraction.speech

import android.speech.tts.Voice
import java.util.Locale

/**
 * Picks which installed TTS voice the assistant speaks with.
 *
 * Pure and Android-light: the only framework type is [Voice], which is a
 * data holder Robolectric can construct, so the whole ranking is unit-tested.
 * The engine query (`TextToSpeech.voices`) stays in [SpeechOutput].
 *
 * Order: the phone's own locale first (it respects the user), then en-PK,
 * then the nearest regional English voices. Only offline voices are ever
 * considered — a voice that needs the network would silently break the
 * offline-first premise on a plane. Within one locale the highest quality
 * wins. Returns null when nothing installed qualifies, and the caller keeps
 * its previous language rather than going mute.
 */
internal object VoicePicker {

    fun preferredLocales(device: Locale): List<Locale> = listOf(
        device,
        Locale("en", "PK"),
        Locale("en", "IN"),
        Locale("en", "GB"),
        Locale.US,
    ).distinct()

    fun selectVoice(voices: Set<Voice>, preferred: List<Locale>): Voice? {
        val offline = voices.filterNot { it.isNetworkConnectionRequired }
        if (offline.isEmpty() || preferred.isEmpty()) return null
        for (candidate in preferred) {
            offline.filter { it.locale == candidate }
                .maxByOrNull { it.quality }
                ?.let { return it }
        }
        val languages = preferred.map { it.language }.distinct()
        for (language in languages) {
            offline.filter { it.locale.language == language }
                .maxByOrNull { it.quality }
                ?.let { return it }
        }
        return null
    }
}
