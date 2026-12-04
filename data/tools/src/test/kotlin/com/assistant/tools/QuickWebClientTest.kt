package com.assistant.tools

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class QuickWebClientTest {

    @Test
    fun `parses dictionaryapi definition cleanly`() {
        val json = """
            [{
              "word": "serendipity",
              "meanings": [{
                "partOfSpeech": "noun",
                "definitions": [{
                  "definition": "The occurrence of finding valuable things unexpectedly."
                }]
              }]
            }]
        """.trimIndent()
        assertThat(QuickWebClient.parseDefinition("serendipity", json))
            .isEqualTo("serendipity (noun): The occurrence of finding valuable things unexpectedly.")
    }

    @Test
    fun `extracts topic and trims wikipedia summary to two sentences`() {
        assertThat(QuickWebClient.extractTopic("who is Nikola Tesla?")).isEqualTo("Nikola Tesla")
        val wiki = """
            {"type":"standard","extract":"Nikola Tesla was a Serbian-American inventor. He is best known for alternating current. He also worked on wireless power."}
        """.trimIndent()
        val answer = QuickWebClient.instantAnswer("who is Nikola Tesla?") { url ->
            if ("wikipedia.org" in url) wiki else null
        }
        assertThat(answer).isEqualTo(
            "Nikola Tesla was a Serbian-American inventor. He is best known for alternating current.",
        )
    }
}
