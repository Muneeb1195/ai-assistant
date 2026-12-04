package com.assistant.llm.tools

import com.assistant.intent.registry.Catalog
import com.assistant.intent.registry.ParamSpec
import com.assistant.intent.registry.ParamType
import com.assistant.intent.registry.ToolDefinition
import com.assistant.intent.tools.ToolSchema
import com.assistant.model.Arg
import com.assistant.model.ToolDomain
import com.assistant.model.ToolId
import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Pins the LiteRT-LM contract that [com.assistant.llm.LiteRtLmEngine] exists
 * to satisfy.
 *
 * `tool(OpenApiTool)` — the entry point the engine uses — parses the returned
 * string with `JsonParser.parseString(...).asJsonObject` and then reads its
 * `"name"`. An array (which [ToolSchema.forTools] produces) makes that throw,
 * so the whole conversation creation fails and the app dies on a message turn.
 * This suite is what stops that coming back: it asserts the schema output is
 * parseable as a single object *by the same Gson shape the library uses*, not
 * merely that it is non-empty.
 *
 * ## Why these tests target [ToolSchemas] and [ArgMapper], not the bridge
 *
 * `OpenApiToolBridge` implements `com.google.ai.edge.litertlm.OpenApiTool`,
 * and the patched litertlm classes.jar is compiled for Java 21 while the unit
 * test JVM here is 17 — so loading the bridge class throws
 * `UnsupportedClassVersionError` before any assertion runs. The two objects
 * under test carry every pure contract the bridge relies on, so the bridge
 * itself is a thin adapter over already-asserted behaviour.
 */
class OpenApiToolBridgeTest {

    private fun definition(id: String) = ToolDefinition(
        id = ToolId(id),
        title = "Send SMS",
        domain = ToolDomain.MESSAGE,
        description = "Send a text/SMS message to a contact.",
        params = listOf(
            ParamSpec("recipient", "Who to text: a contact name as spoken.", ParamType.STRING),
            ParamSpec("body", "The exact message text to send.", ParamType.STRING),
        ),
    )

    @Test
    fun `describes exactly one tool as a JSON object`() {
        val parsed = com.google.gson.JsonParser
            .parseString(ToolSchemas.forLiteRtLm(definition("message.sms")))

        assertThat(parsed.isJsonObject).isTrue() // would throw for an array
        assertThat(parsed.asJsonObject["name"].asString).isEqualTo("message.sms")
    }

    @Test
    fun `schema is the shared ToolSchema block, not the array form`() {
        val tool = definition("message.sms")

        // The library reads "name" off the object; ToolSchema.forTools wraps
        // the same bytes in "[...]" and would be rejected outright.
        assertThat(ToolSchemas.forLiteRtLm(tool)).isEqualTo(ToolSchema.toolBlock(tool))
        assertThat(ToolSchemas.forLiteRtLm(tool).startsWith("[")).isFalse()
    }

    @Test
    fun `one bridge per tool, not one array of many`() {
        val sms = Catalog.byId[ToolId("message.sms")]
        val whatsapp = Catalog.byId[ToolId("message.whatsapp")]

        require(sms != null && whatsapp != null) { "catalog should contain both message tools" }

        // This is exactly the fan-out LiteRtLmEngine.session performs: one
        // bridge each, so each provider's string is a single object.
        val perTool: List<String> = listOf(sms, whatsapp).map(ToolSchemas::forLiteRtLm)

        assertThat(perTool).hasSize(2)
        perTool.forEach {
            val parsed = com.google.gson.JsonParser.parseString(it)
            assertThat(parsed.isJsonObject).isTrue()
        }
        // Distinct names, so ToolManager's name-keyed map keeps both entries.
        assertThat(perTool.toSet()).hasSize(2)
    }

    @Test
    fun `maps model arguments through the declared schema`() {
        val tool = definition("message.sms")

        val args = ArgMapper.map(
            arguments = mapOf("recipient" to "mum", "body" to "on my way", "hallucinated" to "drop me"),
            definition = tool,
        )

        assertThat(args.keys).containsExactly("recipient", "body")
        assertThat(args["recipient"]).isInstanceOf(Arg.Text::class.java)
    }
}
