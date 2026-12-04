package com.assistant.voiceinteraction.ui

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Tests for [capContactNames].
 *
 * The cap is a robustness property, not a preference: the list is pushed into
 * the recogniser as an intent extra on every listen, so an uncapped address
 * book risks a binder `TransactionTooLarge`, and the matcher scans it per
 * hypothesis. These tests pin the shape leaving this file.
 */
class ContactNamesTest {

    @Test
    fun `blanks are dropped and duplicates collapse`() {
        assertThat(capContactNames(listOf("Ahmed", "  ", "", "Ahmed", "Bilal")))
            .containsExactly("Ahmed", "Bilal")
    }

    @Test
    fun `a large address book is capped`() {
        val many = (1..(MAX_CONTACT_NAMES + 50)).map { "Contact $it" }
        val capped = capContactNames(many)
        assertThat(capped).hasSize(MAX_CONTACT_NAMES)
        assertThat(capped.first()).isEqualTo("Contact 1")
    }
}
