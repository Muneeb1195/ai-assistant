package com.assistant.llm.tools

import com.assistant.intent.registry.ParamType
import com.assistant.intent.registry.ToolDefinition
import com.assistant.intent.tools.ToolSchema
import com.assistant.tools.ToolExecutor
import com.assistant.tools.ToolOutcome
import com.google.ai.edge.litertlm.OpenApiTool
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * The one-JSON-object-per-provider shape LiteRT-LM requires.
 *
 * LiteRT-LM's `tool(OpenApiTool)` does:
 * ```kotlin
 * JsonParser.parseString(openApiTool.getToolDescriptionJsonString()).asJsonObject
 * ```
 * and then reads `"name"` off that object. It therefore accepts exactly one
 * tool per provider. [ToolSchema.forTools] — the list form our golden tests and
 * prompt-budget code use — wraps the blocks in `[...]`, which
 * `asJsonObject` rejects with `IllegalStateException: Not a JSON Object` and
 * which therefore takes the conversation down. [forLiteRtLm] is the single-tool
 * form of the same bytes.
 *
 * Pure functions on purpose: `OpenApiToolBridge` implements a library
 * interface compiled for Java 21, and the unit-test JVM here is 17, so the
 * contract has to be assertable without loading the bridge's supertype.
 */
object ToolSchemas {

    /** [ToolSchema.toolBlock] — one tool, one object, `name` at the top. */
    fun forLiteRtLm(definition: ToolDefinition): String =
        ToolSchema.toolBlock(definition)
}

/**
 * Maps a model's argument map onto our [com.assistant.model.Arg] model.
 *
 * Pure and library-free on purpose — it is the half of the bridge's behaviour
 * worth asserting (argument coercion), and keeping it free of `OpenApiTool`
 * means the unit-test JVM can load it. See [ToolSchemas] for why that
 * constraint exists.
 */
object ArgMapper {

    /**
     * Coerces [arguments] to their declared [ParamType]s.
     *
     * Keys the model invented that are not in the schema are dropped rather
     * than passed through — a 270M model will occasionally hallucinate a
     * parameter, and the tool layer should see the contract it declared, not
     * whatever the decoder produced.
     */
    fun map(
        arguments: Map<String, Any?>,
        definition: ToolDefinition,
    ): Map<String, com.assistant.model.Arg> {
        val out = LinkedHashMap<String, com.assistant.model.Arg>()
        for ((name, value) in arguments) {
            val spec = definition.param(name) ?: continue
            if (value == null) continue
            value.toArg(spec.type)?.let { out[name] = it }
        }
        return out
    }

    private fun Any.toArg(type: ParamType): com.assistant.model.Arg? = when (type) {
        ParamType.STRING, ParamType.TIME, ParamType.DURATION ->
            com.assistant.model.Arg.Text(toString())
        ParamType.NUMBER -> when (this) {
            is Number -> com.assistant.model.Arg.Num(toDouble())
            else -> toString().trim().toDoubleOrNull()?.let { com.assistant.model.Arg.Num(it) }
        }
        ParamType.BOOLEAN -> when (this) {
            is Boolean -> com.assistant.model.Arg.Bool(this)
            else -> when (toString().trim().lowercase()) {
                "true", "yes", "1" -> com.assistant.model.Arg.Bool(true)
                "false", "no", "0" -> com.assistant.model.Arg.Bool(false)
                else -> null
            }
        }
        ParamType.STRING_ARRAY -> when (this) {
            is List<*> -> com.assistant.model.Arg.TextList(map { it.toString() })
            else -> com.assistant.model.Arg.TextList(
                toString().split(",", ";").map { it.trim() }.filter { it.isNotEmpty() },
            )
        }
    }
}

/**
 * Exposes ONE tool of our catalog to LiteRT-LM as an [OpenApiTool].
 *
 * ## Why the instance is per-tool
 *
 * LiteRT-LM's `tool(OpenApiTool)` reads the returned string as a single JSON
 * *object* and pulls its `name`: one provider, one tool. Returning a list of
 * tools — which [ToolSchema.forTools] exists to produce — makes
 * `provideTools` throw `IllegalStateException: Not a JSON Object` during
 * `createConversation`, and that is a crash rather than a degraded turn. So
 * the instance wraps a single [ToolDefinition] and [LiteRtLmEngine] fans the
 * slice out into one bridge each. The subset then travels as several small
 * providers rather than one big array.
 *
 * ## Why this shape
 *
 * LiteRT-LM reads tool *schemas* from a `ToolProvider`, and the only public
 * way to supply one without reflection or annotation processing is
 * `OpenApiTool`. So this class is the schema source and nothing more — the
 * argument values never come back through it.
 *
 * That is not a compromise. Tool calls arrive as
 * [com.google.ai.edge.litertlm.ToolCall] with an already-parsed
 * `Map<String, Any>`, which is a *better* channel than a JSON string we would
 * have to re-parse: no format negotiation, no lossy round-trip, and the map
 * is what our own `Arg` model wants anyway. See [toArgs].
 *
 * Keeping the schema in [ToolSchema] means the bytes that reach the model are
 * the bytes our golden tests assert on, with no library reordering between —
 * and schema subsetting is just "hand this a shorter list".
 */
class OpenApiToolBridge(
    private val executor: ToolExecutor,
    private val tools: List<ToolDefinition>,
) : OpenApiTool {

    /**
     * The one tool this bridge describes; the list is carried for [execute].
     *
     * `single()` is the assertion, not a convenience: a bridge constructed with
     * two tools silently meant "the library will read both from one object",
     * which is exactly the bug [LiteRtLmEngine] used to ship. Fail here, at
     * construction, rather than in the model's face.
     */
    private val definition: ToolDefinition get() = tools.single()

    /**
     * LiteRT-LM parses this with `asJsonObject` — see [ToolSchemas].
     *
     * Deliberately not [ToolSchema.forTools], which wraps the same block in
     * `[...]` and would be rejected outright.
     */
    override fun getToolDescriptionJsonString(): String = ToolSchemas.forLiteRtLm(definition)

    /**
     * [OpenApiTool.execute] — the library's automatic-tool-calling entry point.
     *
     * We drive tool calls manually from [com.assistant.llm.LiteRtLmEngine]
     * (so the cascade decides when a tool fires), so this is the path that
     * would be used by a future `automaticToolCalling = true` configuration.
     * It parses the argument object with kotlinx.serialization rather than by
     * hand because a hand-rolled scanner cannot be tested against the JSON
     * corner cases a 270M model actually emits (nested arrays, unicode
     * escapes), whereas this one is the same parser production uses.
     */
    override fun execute(paramsJsonString: String): String {
        val obj = runCatching { Json.parseToJsonElement(paramsJsonString) as? JsonObject }.getOrNull()
            ?: return errorJson("could_not_parse", paramsJsonString.take(200))

        // The model's shape is {"<tool id>": {<params>}}.
        val entry = obj.entries.firstOrNull()
            ?: return errorJson("no_tool_in_arguments", paramsJsonString.take(200))

        val flat = (entry.value as? JsonObject)?.toMap()?.mapValues { (_, v) -> v.asValue() }
            ?: return errorJson("malformed_arguments", paramsJsonString.take(200))

        return execute(entry.key, flat)
    }

    private fun kotlinx.serialization.json.JsonElement.asValue(): Any =
        when (this) {
            is kotlinx.serialization.json.JsonObject -> this
            is kotlinx.serialization.json.JsonArray -> this
            is kotlinx.serialization.json.JsonPrimitive -> {
                // Order matters: a bare "true" parses as a string literal, so
                // test the content rather than trusting the primitive type.
                val s = content
                when {
                    s == "true" -> true
                    s == "false" -> false
                    s.toLongOrNull() != null -> s.toLong()
                    s.toDoubleOrNull() != null -> s.toDouble()
                    else -> s
                }
            }
        }

    /**
     * Executes a tool from an argument map.
     *
     * Synchronous by contract — LiteRT-LM invokes this from its own inference
     * worker thread when `automaticToolCalling` is on, so blocking is correct
     * here. We use it manually (see
     * [com.assistant.llm.LiteRtLmEngine.callTools]) so the cascade stays in
     * control of *when* a tool fires, but the method is public and callable
     * for either path.
     */
    fun execute(toolId: String, arguments: Map<String, Any?>): String = runBlocking {
        val definition = tools.firstOrNull { it.id.value == toolId }
            ?: return@runBlocking errorJson("unknown_tool", "no tool named '$toolId' in this subset")

        val args = toArgs(arguments, definition)
        when (val outcome = executor.execute(com.assistant.model.ToolCall(definition.id, args))) {
            is ToolOutcome.Done -> okJson(outcome.message)
            is ToolOutcome.PermissionRequired -> errorJson("permission_required", outcome.message)
            is ToolOutcome.Disambiguate -> errorJson("disambiguate", outcome.prompt)
            // Reaching this arm means a Delegate intent is about to be DISCARDED:
            // the model is told the tool succeeded, but nothing ever fires the
            // Intent, so "set an alarm" reports success and does nothing — exactly
            // the bug found in the cascade path. It is unreachable today only
            // because `LiteRtLmEngine` sets `automaticToolCalling = false` and
            // executes through `CommandPipeline` instead, which does publish the
            // intent. Reported as a failure rather than as success so that if the
            // flag is ever flipped the cascade degrades loudly instead of lying.
            //
            // NOT unit-tested, and deliberately so: this class cannot be loaded by
            // the test JVM (the patched litertlm classes.jar is class-file major 65
            // / Java 21; tests run on 17), which is why `OpenApiToolBridgeTest`
            // asserts `ToolSchema` and `ArgMapper` instead. Lifting that would mean
            // configuring a Java 21 toolchain for the module, which is a larger
            // change than this fix warrants. Treat the mapping below as verified by
            // reading only.
            is ToolOutcome.Delegate -> errorJson(
                "intent_not_launched",
                "delegated tools must be executed by the pipeline, not the bridge",
            )
            is ToolOutcome.NotImplemented -> errorJson("not_supported", outcome.reason)
            is ToolOutcome.Failed -> errorJson("failed", outcome.reason)
        }
    }

    /**
     * Maps the model's argument map onto our [com.assistant.model.Arg] model
     * using the declared [ParamType] for each key. Delegates to [ArgMapper],
     * which is pure so it can be unit-tested without loading `OpenApiTool`.
     */
    internal fun toArgs(
        arguments: Map<String, Any?>,
        definition: ToolDefinition,
    ): Map<String, com.assistant.model.Arg> = ArgMapper.map(arguments, definition)

    private fun okJson(message: String) =
        """{"status":"ok","message":"${ToolSchema.escape(message)}"}"""

    private fun errorJson(code: String, message: String) =
        """{"status":"error","code":"$code","message":"${ToolSchema.escape(message)}"}"""
}
