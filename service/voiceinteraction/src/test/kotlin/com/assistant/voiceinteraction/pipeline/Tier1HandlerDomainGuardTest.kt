package com.assistant.voiceinteraction.pipeline

import com.assistant.intent.registry.Catalog
import com.assistant.llm.LlmEngine
import com.assistant.intent.registry.ToolDefinition
import com.assistant.llm.ToolResult
import com.assistant.model.ResolvedIntent
import com.assistant.model.ToolDomain
import com.assistant.model.ToolId
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * The router's domain belief is enforced TWICE, and this file covers the second time.
 *
 * The first time is before the model is asked: [Tier1Handler.attempt] declines outright
 * when `intent.domains` is empty, because with no belief there is no mandate. That gate
 * alone was measured insufficient: the slice is built from the router's domains and then
 * truncated to `maxToolsPerRequest` (default 6), so `Catalog.domainsFor` can return more
 * tools than the slice holds and the model is free to name any of them. On device a 270M
 * model was offered a slice and invented `time.alarm.set {time=24h}` from the question
 * "what is the capital of France".
 *
 * The second time is after the model answers: a call whose tool sits outside the router's
 * domains is downgraded to `Declined`, so the turn falls through to Tier 2 — which can say
 * "I don't know" honestly — instead of silently executing a guess.
 */
class Tier1HandlerDomainGuardTest {

    private val clock = com.assistant.common.Clock.fixed(
        java.time.LocalDateTime.of(2026, 10, 12, 14, 30),
    )

    /** Minimal engine that returns one canned [ToolResult] and records what it was asked. */
    private class ScriptedEngine(private val result: ToolResult) : LlmEngine {
        override val isReady = true
        var offered: List<ToolDefinition> = emptyList()
            private set
        override suspend fun complete(prompt: String, maxOutputTokens: Int): String = ""
        override suspend fun callTools(prompt: String, tools: List<ToolDefinition>): ToolResult {
            offered = tools
            return result
        }

        override fun close() = Unit
    }

    private fun escalate(vararg domains: ToolDomain) = ResolvedIntent.Escalate(
        reason = "test",
        domains = domains.toSet(),
    )

    private suspend fun attempt(
        engine: LlmEngine,
        vararg domains: ToolDomain,
        text: String = "make it so",
    ): Tier1Handler.Outcome = Tier1Handler(engine = engine, clock = clock).attempt(text, escalate(*domains))

    // --- the guard ---------------------------------------------------------------

    @Test
    fun `a call inside in domain call is executed`() = runTest {
        val engine = ScriptedEngine(
            ToolResult.Called("network.wifi", mapOf("enabled" to true)),
        )

        val outcome = attempt(engine, ToolDomain.CONNECTIVITY)

        assertThat(outcome).isInstanceOf(Tier1Handler.Outcome.Action::class.java)
        assertThat((outcome as Tier1Handler.Outcome.Action).call.toolId.value)
            .isEqualTo("network.wifi")
    }

    @Test
    fun `a wrong-domain call is declined because the tool was never offered`() = runTest {
        // There is no separate domain guard, and there cannot be: `Catalog.domainsFor(d)`
        // is `ALL.filter { it.domain in d }`, so every tool in the slice already has its
        // domain in `d`. A wrong-domain call is therefore indistinguishable from a call
        // to a tool that was never offered, and arrives through the same branch.
        val engine = ScriptedEngine(
            ToolResult.Called("time.alarm.set", mapOf("time" to "24h")),
        )

        val outcome = attempt(engine, ToolDomain.CONNECTIVITY)

        assertThat(outcome).isInstanceOf(Tier1Handler.Outcome.Declined::class.java)
        assertThat((outcome as Tier1Handler.Outcome.Declined).reason)
            .isEqualTo("model called unknown tool time.alarm.set")
        // And the tool really was absent from what the model was offered, which is why.
        assertThat(engine.offered.map { it.id.value }).doesNotContain("time.alarm.set")
    }

    @Test
    fun `a multi-domain escalation still executes a call from any of them`() = runTest {
        val engine = ScriptedEngine(
            ToolResult.Called("time.alarm.set", mapOf("time" to "7am")),
        )

        val outcome = attempt(engine, ToolDomain.CONNECTIVITY, ToolDomain.TIME)

        assertThat(outcome).isInstanceOf(Tier1Handler.Outcome.Action::class.java)
    }

    @Test
    fun `an unoffered tool is reported as unknown even when its arguments are also missing`() = runTest {
        // Ordering matters for the diagnostic. The tool was never in the slice, so
        // "model called unknown tool" is the true cause; reporting a missing argument
        // instead would blame the model for a tool it was never shown.
        val engine = ScriptedEngine(ToolResult.Called("time.alarm.set", emptyMap()))

        val outcome = attempt(engine, ToolDomain.CONNECTIVITY)

        assertThat((outcome as Tier1Handler.Outcome.Declined).reason)
            .isEqualTo("model called unknown tool time.alarm.set")
    }

    @Test
    fun `setting dnd counts as connectivity so a dnd call is allowed on a connectivity escalation`() = runTest {
        // This is the regression the guard could easily have broken: `setting.dnd` is
        // registered under CONNECTIVITY, not under any settings domain.
        val dnd = Catalog.byDomain(ToolDomain.CONNECTIVITY)
            .first { it.id.value == "setting.dnd" }
        assertThat(dnd.domain).isEqualTo(ToolDomain.CONNECTIVITY)

        val engine = ScriptedEngine(ToolResult.Called("setting.dnd", mapOf("enabled" to true)))

        val outcome = attempt(engine, ToolDomain.CONNECTIVITY)

        assertThat(outcome).isInstanceOf(Tier1Handler.Outcome.Action::class.java)
    }

    // --- the first gate, kept here so the pair reads as one policy -----------------

    @Test
    fun `an empty domain set never reaches the model`() = runTest {
        val engine = ScriptedEngine(
            ToolResult.Called("network.wifi", mapOf("enabled" to true)),
        )

        val outcome = attempt(engine)

        assertThat(engine.offered).isEmpty()
        assertThat((outcome as Tier1Handler.Outcome.Declined).reason)
            .contains("Tier 1 has no mandate")
    }

    @Test
    fun `the guard does not fire when the model named no tool`() = runTest {
        val engine = ScriptedEngine(ToolResult.Answered("I don't know how to do that"))

        val outcome = attempt(engine, ToolDomain.TIME)

        assertThat((outcome as Tier1Handler.Outcome.Declined).reason)
            .isEqualTo("model answered instead of calling a tool")
    }
}