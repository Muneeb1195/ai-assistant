package com.assistant.voiceinteraction.speech

import android.speech.tts.Voice
import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

/**
 * Pins [VoicePicker]'s ranking: offline-only, preferred-locale order,
 * highest quality within a locale, null when nothing qualifies.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoicePickerTest {

    private fun voice(
        name: String,
        locale: Locale,
        quality: Int = 300,
        network: Boolean = false,
    ) = Voice(name, locale, quality, 100, network, emptySet())

    @Test
    fun `a Pakistani English voice wins on a Pakistani phone`() {
        // The phone's own locale comes first, so on an en-PK device the
        // en-PK voice wins even at lower quality. (With a US device the US
        // voice would rightly win instead — that is the next test's case.)
        val voices = setOf(
            voice("en-us-x-tpc-local", Locale.US, quality = 500),
            voice("en-pk-x-tpc-local", Locale.forLanguageTag("en-PK"), quality = 300),
        )
        val device = Locale.forLanguageTag("en-PK")
        assertThat(VoicePicker.selectVoice(voices, VoicePicker.preferredLocales(device))?.name)
            .isEqualTo("en-pk-x-tpc-local")
    }

    @Test
    fun `network voices are never picked even when they match`() {
        // On an en-PK phone the network en-PK voice is what the ranking wants,
        // so only the offline filter stands between it and selection. With a
        // US device the US voice would win on order alone and the filter
        // would never be exercised — that version of this test was vacuous
        // (mutation M1 proved it).
        val voices = setOf(
            voice("en-pk-x-tpc-network", Locale.forLanguageTag("en-PK"), quality = 500, network = true),
            voice("en-us-x-tpc-local", Locale.US, quality = 300),
        )
        val device = Locale.forLanguageTag("en-PK")
        assertThat(VoicePicker.selectVoice(voices, VoicePicker.preferredLocales(device))?.name)
            .isEqualTo("en-us-x-tpc-local")
    }

    @Test
    fun `highest quality wins inside one locale`() {
        val voices = setOf(
            voice("en-pk-low", Locale.forLanguageTag("en-PK"), quality = 200),
            voice("en-pk-high", Locale.forLanguageTag("en-PK"), quality = 400),
        )
        assertThat(VoicePicker.selectVoice(voices, VoicePicker.preferredLocales(Locale.US))?.name)
            .isEqualTo("en-pk-high")
    }

    @Test
    fun `nothing installed means null, never a guess`() {
        assertThat(VoicePicker.selectVoice(emptySet(), VoicePicker.preferredLocales(Locale.US))).isNull()
        assertThat(
            VoicePicker.selectVoice(
                setOf(voice("fr-fr-x-local", Locale.FRANCE)),
                listOf(Locale.US),
            ),
        ).isNull()
    }

    @Test
    fun `device locale comes first in the preference order`() {
        val order = VoicePicker.preferredLocales(Locale.forLanguageTag("en-GB"))
        assertThat(order.first()).isEqualTo(Locale.forLanguageTag("en-GB"))
        assertThat(order).contains(Locale.forLanguageTag("en-PK"))
    }
}
