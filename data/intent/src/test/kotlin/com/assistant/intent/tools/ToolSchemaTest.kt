package com.assistant.intent.tools

import com.assistant.intent.registry.Catalog
import com.assistant.model.ToolDomain
import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * The Phase 3 prefill-budget tests.
 *
 * These are the guard rails on the one number that decides whether the
 * function-calling tier feels instant or sluggish: **how many tokens the tool
 * schema costs before the model has seen a single word of the user's
 * utterance.**
 *
 * The budget below is not arbitrary. Google's published FunctionGemma numbers
 * (S25 Ultra, 512 prefill tokens) are TTFT 0.3 s. Real schemas are 80–150
 * tokens per tool, so the full 22-tool catalog costs 5–8× that benchmark's
 * prefill — which is exactly how a "0.3 s to first token" model becomes a
 * multi-second one. The full-catalog assertion pins where we are *without*
 * subsetting, and the subset assertions pin that subsetting actually moves
 * the needle.
 */
class ToolSchemaTest {

    private val tools = Catalog.all()

    @Test
    fun `full catalog schema is a json array of tool objects`() {
        val json = ToolSchema.forTools(tools)
        assertThat(json.first()).isEqualTo('[')
        assertThat(json.last()).isEqualTo(']')
        // One object per tool, joined by commas.
        assertThat(json.split("},{").size).isEqualTo(tools.size)
        assertThat(json).contains("\"name\":\"time.alarm.set\"")
        assertThat(json).contains("\"description\":\"Set an alarm for a specific wall-clock time of day.\"")
    }

    @Test
    fun `every tool id is present exactly once`() {
        val json = ToolSchema.forTools(tools)
        for (tool in tools) {
            val occurrences = json.split("\"name\":\"${tool.id.value}\"").size - 1
            assertThat(occurrences).isEqualTo(1)
        }
    }

    @Test
    fun `required params are listed and optional ones are not`() {
        val block = ToolSchema.toolBlock(tools.first { it.id.value == "time.alarm.set" })
        // time is required; label and repeat are optional.
        assertThat(block).contains("\"required\":[\"time\"]")
        assertThat(block).contains("\"label\"")
        assertThat(block).contains("\"repeat\"")
    }

    @Test
    fun `string arrays declare an items schema`() {
        val block = ToolSchema.toolBlock(tools.first { it.id.value == "time.alarm.set" })
        assertThat(block).contains("\"repeat\":{\"type\":\"array\",\"description\":")
        assertThat(block).contains("\"items\":{\"type\":\"string\"}")
    }

    @Test
    fun `time and duration are strings not structured types`() {
        // A 270M model cannot reliably emit an RFC 5545 recurrence string, so
        // this is a deliberate simplification, not a shortcut.
        val block = ToolSchema.toolBlock(tools.first { it.id.value == "time.alarm.set" })
        assertThat(block).contains("\"time\":{\"type\":\"string\"")
        val timer = ToolSchema.toolBlock(tools.first { it.id.value == "time.timer.set" })
        assertThat(timer).contains("\"duration\":{\"type\":\"string\"")
    }

    @Test
    fun `subsetting reduces the schema monotonically`() {
        val full = ToolSchema.forTools(tools)
        val timeOnly = ToolSchema.forDomains(tools, setOf(ToolDomain.TIME))
        assertThat(timeOnly.length).isLessThan(full.length)
        // And the removed tools really are gone.
        assertThat(timeOnly).doesNotContain("\"message.whatsapp\"")
        assertThat(timeOnly).contains("\"time.alarm.set\"")
    }

    @Test
    fun `single-domain subset fits the prefill budget`() {
        // Phase 3 gate: a single domain's schema must stay well under 500
        // prefill tokens, or the cascade's subsetting does not buy the TTFT
        // the benchmark claims.
        val tokens = ToolSchema.estimateTokens(
            ToolSchema.forDomains(tools, setOf(ToolDomain.MESSAGE))
        )
        assertThat(tokens).isAtMost(500)
    }

    @Test
    fun `full catalog is measured not guessed`() {
        // Pins the actual number so a regression shows up as a diff, not as a
        // slow phone nobody connected.
        val tokens = ToolSchema.estimateTokens(ToolSchema.forTools(tools))
        // Measured: 1,385 for the 22-tool catalog, 1,660 for 25 tools
        // (search, weather, calculate joined since). That is ~3.2x the 512
        // prefill tokens behind Google's 0.3s TTFT figure, which is the whole
        // reason subsetting is a requirement and not an optimisation. The
        // runtime path only ever sends a ≤6-tool slice, so catalog growth
        // moves this pin and nothing else.
        assertThat(tokens).isGreaterThan(1300)
        assertThat(tokens).isLessThan(1750)
    }

    @Test
    fun `empty domain set is an empty array`() {
        assertThat(ToolSchema.forDomains(tools, emptySet())).isEqualTo("[]")
    }

    @Test
    fun `subsetting is deterministic and order-stable`() {
        val a = ToolSchema.forDomains(tools, setOf(ToolDomain.TIME, ToolDomain.MESSAGE))
        val b = ToolSchema.forDomains(tools, setOf(ToolDomain.MESSAGE, ToolDomain.TIME))
        assertThat(a).isEqualTo(b)
    }

    @Test
    fun `quotes and backslashes in descriptions are escaped`() {
        assertThat(ToolSchema.escape("say \"hi\"")).isEqualTo("say \\\"hi\\\"")
        assertThat(ToolSchema.escape("a\\b")).isEqualTo("a\\\\b")
        assertThat(ToolSchema.escape("line1\nline2")).isEqualTo("line1\\nline2")
    }

    @Test
    fun `escaping does not corrupt a plain description`() {
        val tool = tools.first { it.id.value == "navigation.start" }
        assertThat(ToolSchema.toolBlock(tool)).doesNotContain("\\u")
    }

    @Test
    fun `json types map correctly`() {
        assertThat(ToolSchema.jsonType(com.assistant.intent.registry.ParamType.STRING)).isEqualTo("string")
        assertThat(ToolSchema.jsonType(com.assistant.intent.registry.ParamType.NUMBER)).isEqualTo("number")
        assertThat(ToolSchema.jsonType(com.assistant.intent.registry.ParamType.BOOLEAN)).isEqualTo("boolean")
        assertThat(ToolSchema.jsonType(com.assistant.intent.registry.ParamType.TIME)).isEqualTo("string")
        assertThat(ToolSchema.jsonType(com.assistant.intent.registry.ParamType.DURATION)).isEqualTo("string")
        assertThat(ToolSchema.jsonType(com.assistant.intent.registry.ParamType.STRING_ARRAY)).isEqualTo("array")
    }
}
