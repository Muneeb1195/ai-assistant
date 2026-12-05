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
        ContactEntry("Usman Malik", "0301-2345678"),
        ContactEntry("Qasim Shah", "+923211234567"),
        ContactEntry("Hamza Siddiqui", "+923331234567"),
        ContactEntry("Ayesha Noor", "+923451234567"),
        ContactEntry("Zeeshan Akram", "+923009876543"),
        ContactEntry("Hussain Abbas", "+923121234567"),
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
    fun `Pakistani and South Asian phonetic spelling variants resolve accurately`() {
        val pairs = listOf(
            "Munib" to "Muneeb",
            "Moneeb" to "Muneeb",
            "Ahmad" to "Ahmed Tariq",
            "Osman" to "Usman Malik",
            "Kasim" to "Qasim Shah",
            "Humza" to "Hamza Siddiqui",
            "Aisha" to "Ayesha Noor",
            "Zishan" to "Zeeshan Akram",
            "Husain" to "Hussain Abbas",
        )
        for ((spoken, expected) in pairs) {
            val r = ContactResolver.resolveFromList(spoken, book)
            assertThat(r).isInstanceOf(ContactLookupResult.Resolved::class.java)
            assertThat((r as ContactLookupResult.Resolved).contact.displayName).isEqualTo(expected)
        }
    }

    @Test
    fun `loose fuzzy guess asks confirmation instead of silently messaging wrong contact`() {
        // "Muneer" is very close in Jaro-Winkler to "Muneeb" (0.93) but has a different
        // consonant skeleton (mnr vs mnb), so it must ask confirmation rather than silently messaging.
        val r = ContactResolver.resolveFromList("Muneer", book)
        assertThat(r).isInstanceOf(ContactLookupResult.Ambiguous::class.java)
        val candidates = (r as ContactLookupResult.Ambiguous).candidates.map { it.displayName }
        assertThat(candidates).contains("Muneeb")

        // Even looser "Munir" never silently resolves to Muneeb.
        assertThat(ContactResolver.resolveFromList("Munir", book))
            .isNotInstanceOf(ContactLookupResult.Resolved::class.java)
    }

    @Test
    fun `unmatched name returns NotFound rather than guessing`() {
        val r = ContactResolver.resolveFromList("Zelda", book)
        assertThat(r).isInstanceOf(ContactLookupResult.NotFound::class.java)
    }

    @Test
    fun `whatsappDigits normalizes local Pakistani 03XX numbers to E164`() {
        assertThat(ContactResolver.whatsappDigits("0301-2345678", "PK")).isEqualTo("923012345678")
        assertThat(ContactResolver.whatsappDigits("+92 300 111 2222", "PK")).isEqualTo("923001112222")
        assertThat(ContactResolver.whatsappDigits("00923001112222", "PK")).isEqualTo("923001112222")
    }

    @Test
    fun `resolveFromIndexed matches ASR split words and contact nicknames`() {
        val indexed = listOf(
            IndexedContact("Zeeshan Akram", "+923009876543", aliases = listOf("Zee")),
            IndexedContact("Muneeb", "+923007778888", aliases = listOf("Munib", "Bhai")),
        )
        // ASR split "Zeeshan" into "zee shan"
        val split = ContactResolver.resolveFromIndexed("zee shan", indexed)
        assertThat(split).isInstanceOf(ContactLookupResult.Resolved::class.java)
        assertThat((split as ContactLookupResult.Resolved).contact.displayName).isEqualTo("Zeeshan Akram")

        // Nickname alias
        val nick = ContactResolver.resolveFromIndexed("Bhai", indexed)
        assertThat(nick).isInstanceOf(ContactLookupResult.Resolved::class.java)
        assertThat((nick as ContactLookupResult.Resolved).contact.displayName).isEqualTo("Muneeb")
    }
}
