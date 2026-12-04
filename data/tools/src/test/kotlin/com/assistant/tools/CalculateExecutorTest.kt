package com.assistant.tools

import com.assistant.common.Clock
import com.assistant.model.Arg
import com.assistant.model.ToolCall
import com.assistant.model.ToolId
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDateTime

/**
 * The executor computes; it never asks a model. Tier 0 only claims what
 * parses, but Tier 1 can name this tool with anything — garbage and
 * division by zero must both fail honestly rather than answer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CalculateExecutorTest {

    private val clock: Clock = Clock.fixed(LocalDateTime.of(2026, 10, 12, 14, 30))

    private fun executor() = IntentToolExecutor(
        context = RuntimeEnvironment.getApplication(),
        clock = clock,
    )

    private fun calculate(expression: String) = ToolCall(
        ToolId("query.calculate"),
        mapOf("expression" to Arg.Text(expression)),
    )

    @Test
    fun `a sum answers exactly`() = runTest {
        val outcome = executor().execute(calculate("12 times 8"))
        assertThat(outcome).isInstanceOf(ToolOutcome.Done::class.java)
        assertThat((outcome as ToolOutcome.Done).message).contains("96")
    }

    @Test
    fun `division by zero fails honestly`() = runTest {
        val outcome = executor().execute(calculate("1 divided by 0"))
        assertThat(outcome).isInstanceOf(ToolOutcome.Failed::class.java)
        assertThat((outcome as ToolOutcome.Failed).reason).contains("zero")
    }

    @Test
    fun `garbage from any tier fails instead of answering`() = runTest {
        val outcome = executor().execute(calculate("the moon"))
        assertThat(outcome).isInstanceOf(ToolOutcome.Failed::class.java)
        assertThat((outcome as ToolOutcome.Failed).reason).contains("could not work")
    }
}
