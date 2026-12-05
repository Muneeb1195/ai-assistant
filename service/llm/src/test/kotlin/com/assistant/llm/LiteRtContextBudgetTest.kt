package com.assistant.llm

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class LiteRtContextBudgetTest {

    @Test
    fun `clamps oversized prompts below 2k context window`() {
        val huge = "a".repeat(8000)
        val clamped = LiteRtLmEngine.clampPromptToBudget(huge)
        assertThat(clamped.length).isEqualTo(LiteRtLmEngine.MAX_SINGLE_PROMPT_CHARS)
        assertThat(LiteRtLmEngine.estimateTokens(clamped)).isAtMost(LiteRtLmEngine.SAFE_INPUT_BUDGET)
    }
}
