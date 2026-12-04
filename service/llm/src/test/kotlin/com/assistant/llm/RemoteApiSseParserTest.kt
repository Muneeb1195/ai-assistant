package com.assistant.llm

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class RemoteApiSseParserTest {

    @Test
    fun `parses OpenAI SSE content delta`() {
        val line = """data: {"id":"1","choices":[{"delta":{"content":"Hello "}}]}"""
        assertThat(RemoteApiLlmEngine.parseOpenAiSseLine(line)).isEqualTo("Hello ")
    }

    @Test
    fun `ignores OpenAI DONE marker and empty lines`() {
        assertThat(RemoteApiLlmEngine.parseOpenAiSseLine("data: [DONE]")).isNull()
        assertThat(RemoteApiLlmEngine.parseOpenAiSseLine("")).isNull()
        assertThat(RemoteApiLlmEngine.parseOpenAiSseLine(": keep-alive")).isNull()
    }

    @Test
    fun `parses Gemini SSE candidate text`() {
        val line = """data: {"candidates":[{"content":{"parts":[{"text":"Paris is the capital."}]}}]}"""
        assertThat(RemoteApiLlmEngine.parseGeminiSseLine(line)).isEqualTo("Paris is the capital.")
    }

    @Test
    fun `extracts error message from JSON error envelope`() {
        val body = """{"error":{"message":"Invalid API key","code":401}}"""
        assertThat(RemoteApiLlmEngine.extractErrorMessage(body)).isEqualTo("Invalid API key")
    }

    @Test
    fun `Ollama config does not require API key`() {
        val ollama = RemoteApiConfig(
            preset = RemoteApiPreset.OLLAMA,
            baseUrl = "http://192.168.1.5:11434/v1",
            apiKey = "",
            model = "gemma3:4b",
        )
        assertThat(ollama.isConfigured).isTrue()

        val openaiNoKey = RemoteApiConfig(
            preset = RemoteApiPreset.OPENAI_COMPATIBLE,
            baseUrl = "https://api.openai.com/v1",
            apiKey = "",
            model = "gpt-4o-mini",
        )
        assertThat(openaiNoKey.isConfigured).isFalse()
    }
}
