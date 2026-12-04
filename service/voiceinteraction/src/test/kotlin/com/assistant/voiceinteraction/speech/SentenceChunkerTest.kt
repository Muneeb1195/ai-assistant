package com.assistant.voiceinteraction.speech

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class SentenceChunkerTest {

    @Test
    fun `emits completed sentences as tokens stream in and flushes tail`() {
        val chunker = SentenceChunker(minChunkChars = 12)
        val out = mutableListOf<String>()

        listOf("Paris is the ", "capital of France. ", "It is known for ", "the Eiffel Tower! ", "Enjoy").forEach {
            out += chunker.push(it)
        }
        chunker.flush()?.let { out += it }

        assertThat(out).containsExactly(
            "Paris is the capital of France.",
            "It is known for the Eiffel Tower!",
            "Enjoy",
        ).inOrder()
    }

    @Test
    fun `does not split decimal numbers`() {
        val chunker = SentenceChunker(minChunkChars = 6)
        val out = chunker.push("Pi is 3.14 approx. ")
        assertThat(out).containsExactly("Pi is 3.14 approx.")
    }
}
