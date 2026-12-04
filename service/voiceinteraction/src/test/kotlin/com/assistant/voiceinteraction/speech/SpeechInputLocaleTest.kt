package com.assistant.voiceinteraction.speech

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.util.Locale

/**
 * Tests for the two changes that fix Pakistani-name recognition.
 *
 * Before, `startListening()` sent `EXTRA_LANGUAGE = Locale.US.toLanguageTag()`
 * and `EXTRA_MAX_RESULTS = 1`. US English carries no prior for romanised
 * Urdu/Punjabi/Sindhi/Pashto names, and asking for one result throws away the
 * alternative inside the recogniser before we ever see it. Both were measured
 * faults; the device reports the fault as "it doesnt recognise pakistani names".
 *
 * `EXTRA_PREFER_OFFLINE = true` stays: the user ruled out dropping the offline
 * model, and this change works entirely inside it.
 */
class SpeechInputLocaleTest {

    @Test
    fun `a null device locale falls back to US English`() {
        assertThat(resolveLocale(null)).isEqualTo(Locale.US)
    }

    @Test
    fun `a device locale with no language falls back to US English`() {
        // Locale.ROOT is the canonical "no locale": empty language, tag "und".
        // The recogniser cannot use that, so we substitute a usable one.
        //
        // My first version of this test used `Locale("")` and asserted its
        // language was empty. That assertion failed - the value came back "en" in
        // this test environment - so the test was wrong, not the code. ROOT is
        // unambiguous across JVMs, so it is the one to assert on.
        assertThat(Locale.ROOT.language).isEmpty()

        assertThat(resolveLocale(Locale.ROOT)).isEqualTo(Locale.US)
    }

    @Test
    fun `a Pakistani English locale is used as is`() {
        val pakistanEnglish = Locale.forLanguageTag("en-PK")

        assertThat(resolveLocale(pakistanEnglish)).isEqualTo(pakistanEnglish)
        assertThat(resolveLocale(pakistanEnglish).toLanguageTag()).isEqualTo("en-PK")
    }

    @Test
    fun `the phone's own language region is preserved rather than forced to US`() {
        // This is the regression that matters: the old code produced "en-US" for
        // every user, so a phone set to English (Pakistan) never got the model
        // that knows those names.
        for (tag in listOf("en-PK", "en-GB", "ur-PK", "pa-PK", "en-IN")) {
            val device = Locale.forLanguageTag(tag)

            assertThat(resolveLocale(device).toLanguageTag()).isEqualTo(tag)
        }
    }

    @Test
    fun `several hypotheses are requested so an alternative can be considered`() {
        // One result discards the recogniser's runner-up inside the engine,
        // before we can match it against a contact name.
        assertThat(SpeechInput.MAX_HYPOTHESES).isAtLeast(2)
    }
}