package com.assistant.voiceinteraction.speech

import android.speech.SpeechRecognizer
import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Pins [SpeechError.from] for the language codes.
 *
 * Error 12/13 is what the on-device recogniser answers when it has no pack
 * for the requested locale (measured: en-PK → 12 from the AiAi service).
 * Before this mapping existed those codes fell into `else -> Unknown`, so
 * every turn on such a phone reported "Speech recognition failed".
 */
class SpeechErrorTest {

    @Test
    fun `an unsupported language maps distinctly, not to unknown`() {
        assertThat(SpeechError.from(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED))
            .isEqualTo(SpeechError.LanguageUnsupported)
    }

    @Test
    fun `an unavailable language maps distinctly, not to unknown`() {
        assertThat(SpeechError.from(SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE))
            .isEqualTo(SpeechError.LanguageUnsupported)
    }

    @Test
    fun `the neighbouring mappings are unchanged`() {
        assertThat(SpeechError.from(SpeechRecognizer.ERROR_NO_MATCH))
            .isEqualTo(SpeechError.NoMatch)
        assertThat(SpeechError.from(SpeechRecognizer.ERROR_CLIENT))
            .isEqualTo(SpeechError.Unknown)
    }

    @Test
    fun `a dropped server connection maps distinctly, not to unknown`() {
        // Measured on device: the en-US fallback retry died ~2 ms after
        // destroy() with error 11, which used to surface as a bare
        // "Speech recognition failed" and hid the real cause.
        assertThat(SpeechError.from(SpeechRecognizer.ERROR_SERVER_DISCONNECTED))
            .isEqualTo(SpeechError.ServerDisconnected)
    }

    @Test
    fun `a dropped server connection says to try again`() {
        assertThat(SpeechError.ServerDisconnected.message)
            .isEqualTo("Speech service disconnected — try again")
    }
}
