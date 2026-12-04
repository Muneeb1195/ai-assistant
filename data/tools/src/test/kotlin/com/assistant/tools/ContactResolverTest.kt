package com.assistant.tools

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ContactResolverTest {

    private val book = listOf(
        ContactEntry("Ali Khan", "+923001112222", isPrimary = true),
        ContactEntry("Ali Raza", "+923003334444"),
        ContactEntry("Mom", "+923005556666"),
        ContactEntry("Muneeb", "+923007778888"),
        ContactEntry("Ahmed Tariq", "+923009990000"),
    )

    @Test
    fun `exact full name resolves directly`() {
        val r = ContactResolver.resolveFromList("Ali Khan", book)
        assertThat(r).isInstanceOf(ContactLookupResult.Resolved::class.java)
        assertThat((r as ContactLookupResult.Resolved).contact.phoneNumber).isEqualTo("+923001112222")
    }

    @Test
    fun `ambiguous first name returns all matching candidates`() {
        val r = ContactResolver.resolveFromList("Ali", book)
        assertThat(r).isInstanceOf(ContactLookupResult.Ambiguous::class.java)
        val names = (r as ContactLookupResult.Ambiguous).candidates.map { it.displayName }
        assertThat(names).containsExactly("Ali Khan", "Ali Raza")
    }

    @Test
    fun `fuzzy Jaro-Winkler resolves ASR spelling variants`() {
        val r1 = ContactResolver.resolveFromList("Munib", book)
        assertThat(r1).isInstanceOf(ContactLookupResult.Resolved::class.java)
        assertThat((r1 as ContactLookupResult.Resolved).contact.displayName).isEqualTo("Muneeb")

        val r2 = ContactResolver.resolveFromList("Ahmad", book)
        assertThat(r2).isInstanceOf(ContactLookupResult.Resolved::class.java)
        assertThat((r2 as ContactLookupResult.Resolved).contact.displayName).isEqualTo("Ahmed Tariq")
    }

    @Test
    fun `unmatched name returns NotFound rather than guessing`() {
        val r = ContactResolver.resolveFromList("Zelda", book)
        assertThat(r).isInstanceOf(ContactLookupResult.NotFound::class.java)
    }
}
