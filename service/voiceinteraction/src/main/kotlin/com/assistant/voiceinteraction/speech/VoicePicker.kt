package com.assistant.voiceinteraction.speech

import android.speech.tts.Voice
import java.util.Locale

internal object VoicePicker {

    fun preferredLocales(device: Locale): List<Locale> = listOf(
        device,
        Locale.forLanguageTag("en-PK"),
        Locale.forLanguageTag("en-IN"),
        Locale.forLanguageTag("en-GB"),
        Locale.US,
    ).distinct()

    fun selectVoice(
        voices: Set<Voice>,
        preferred: List<Locale>,
        allowNetwork: Boolean = false,
    ): Voice? {
        val pool = if (allowNetwork) voices else voices.filterNot { it.isNetworkConnectionRequired }.toSet()
        if (pool.isEmpty() || preferred.isEmpty()) return null

        // Prefer HD / higher quality voices; when allowNetwork is enabled, Google TTS
        // neural/network voices (often quality >= 400) sound significantly more natural.
        val score: (Voice) -> Int = { v ->
            val neuralBonus = if (allowNetwork && (v.isNetworkConnectionRequired || v.name.contains("network", ignoreCase = true))) 50 else 0
            v.quality + neuralBonus
        }

        for (candidate in preferred) {
            pool.filter { it.locale == candidate }
                .maxByOrNull(score)
                ?.let { return it }
        }
        val languages = preferred.map { it.language }.distinct()
        for (language in languages) {
            pool.filter { it.locale.language == language }
                .maxByOrNull(score)
                ?.let { return it }
        }
        return null
    }
}
