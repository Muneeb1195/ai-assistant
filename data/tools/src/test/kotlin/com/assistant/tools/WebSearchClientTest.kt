package com.assistant.tools

import com.google.common.truth.Truth.assertThat
import java.time.LocalDate
import org.junit.Test

class WebSearchClientTest {

    @Test
    fun `WebGroundingDecider triggers for current and factual queries but skips creative turns`() {
        assertThat(WebGroundingDecider.shouldSearch("what is the latest Pixel phone?")).isTrue()
        assertThat(WebGroundingDecider.shouldSearch("latest Pakistan cricket news")).isTrue()
        assertThat(WebGroundingDecider.shouldSearch("who is the prime minister of Pakistan")).isTrue()
        assertThat(WebGroundingDecider.shouldSearch("current bitcoin price")).isTrue()

        assertThat(WebGroundingDecider.shouldSearch("write a poem about rain")).isFalse()
        assertThat(WebGroundingDecider.shouldSearch("translate hello to Urdu")).isFalse()
        assertThat(WebGroundingDecider.shouldSearch("tell me a joke")).isFalse()
        assertThat(WebGroundingDecider.shouldSearch("hi")).isFalse()
    }

    @Test
    fun `parses DuckDuckGo HTML Lite snippets cleanly`() {
        val sampleHtml = """
            <div class="result">
              <a class="result__a" href="https://example.com/1">Google Pixel <b>10</b> Launch</a>
              <a class="result__snippet" href="https://example.com/1">Google announced the Pixel 10 series with Tensor G5 &amp; Android 16.</a>
            </div>
            <div class="result">
              <a class="result__a" href="https://example.com/2">Pixel 9a Specs</a>
              <div class="result__snippet">The Pixel 9a features a 5100 mAh battery and 120Hz OLED display.</div>
            </div>
        """.trimIndent()

        val snippets = WebSearchClient.parseDuckDuckGoHtml(sampleHtml)
        assertThat(snippets).hasSize(2)
        assertThat(snippets[0].title).isEqualTo("Google Pixel 10 Launch")
        assertThat(snippets[0].snippet).contains("Tensor G5 & Android 16")
        assertThat(snippets[1].title).isEqualTo("Pixel 9a Specs")
    }

    @Test
    fun `buildGroundedPrompt includes date, snippets, and user question within compact budget`() {
        val prompt = WebSearchClient.buildGroundedPrompt(
            question = "What is the latest Pixel phone?",
            snippets = listOf(WebSnippet("Pixel 10", "Launched with Tensor G5.")),
            today = LocalDate.of(2026, 12, 5),
        )
        assertThat(prompt).contains("Today's date is 2026-12-05.")
        assertThat(prompt).contains("1. Pixel 10: Launched with Tensor G5.")
        assertThat(prompt).contains("User question: What is the latest Pixel phone?")
    }
}
