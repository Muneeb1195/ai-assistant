package com.assistant.voiceinteraction.pipeline

import com.assistant.common.Clock
import com.assistant.intent.registry.Catalog
import com.assistant.intent.registry.ParamType
import com.assistant.intent.registry.ToolDefinition
import com.assistant.intent.slots.DurationParser
import com.assistant.intent.slots.TimeParser
import com.assistant.llm.LlmEngine
import com.assistant.llm.ToolResult
import com.assistant.model.Arg
import com.assistant.model.ResolvedIntent
import com.assistant.model.ToolCall
import com.assistant.model.ToolDomain
import com.assistant.model.ToolId
import timber.log.Timber

/**
 * Tier 1 of the cascade: the function-calling model, reached only when the
 * deterministic router declines.
 *
 * This class is the reason the catalog carries a [ToolDomain] taxonomy. The single
 * biggest latency cost in the whole system is prefill length, and prefill *is* the
 * tool schema — so the schema handed to FunctionGemma is restricted to the domains
 * the utterance looks like it belongs to. "text mum I'm late" is two tools; "set
 * an alarm" is one. Neither ever sees the other twenty.
 *
 * The slot bridge is the other half. The model emits *strings* — `"19:30"`,
 * `"90 minutes"`, `"true"` — where the router emits typed [Arg]s. Rather than
 * trust a 270M model with structured output, its strings are re-parsed by the same
 * [TimeParser] and [DurationParser] the deterministic rules use, so both tiers
 * agree about what "7:30pm" means and only one implementation has to be right.
 */
class Tier1Handler(
    private val engine: LlmEngine,
    private val clock: Clock,
    private val maxToolsPerRequest: Int = DEFAULT_MAX_TOOLS,
) {
    private val timeParser = TimeParser(clock)
    private val durationParser = DurationParser()

    /** A resolved substitute for the router's escalation. */
    sealed interface Outcome {
        data class Action(val call: ToolCall) : Outcome
        data class Declined(val reason: String) : Outcome
    }

    /**
     * @param intent the router's [ResolvedIntent.Escalate]; its domain hint picks
     *   the schema slice.
     *
     * ⛔ **An EMPTY domain set now declines rather than falling back to a broad
     * slice.** That fallback used to be justified here as: "guessing 'no domain'
     * for a command the router rejected would be wrong." It is true for commands
     * — and that is exactly why it is wrong in general, because an empty domain
     * set is also what **every chat question** looks like.
     *
     * Measured on the Pixel 8, 2026-10-15. Asking `what is the capital of France`
     * produced `ResolvedIntent.Escalate(domains = [])`, Tier 1 was handed the
     * default six-tool slice, and the 270M model answered:
     * ```
     * Tier 1 called time.alarm.set with [time] for domains []
     * IntentToolExecutor: exec time.alarm.set {time=Text(value=24h)}
     * ```
     * `24h` appears nowhere in the utterance — it is invented, lifted from the
     * alarm tool's own parameter *description*. Because [Outcome.Action] is
     * terminal, Tier 2 was never consulted and the assistant silently set a
     * 24-hour alarm instead of answering. The failure was silent and looked like
     * a successful tool call.
     *
     * So: no domain belief means no mandate, and the right answer is to decline
     * and let Tier 2 speak. The tier that *does* have an opinion is the router.
     */
    suspend fun attempt(utterance: String, intent: ResolvedIntent.Escalate): Outcome {
        if (!engine.isReady) return Outcome.Declined("Tier 1 model not loaded")
        if (utterance.isBlank()) return Outcome.Declined("empty utterance")
        val text = utterance.trim()

        val domains = intent.domains
        if (domains.isEmpty()) {
            return Outcome.Declined(
                "router named no tool domain; Tier 1 has no mandate and Tier 2 answers",
            )
        }
        val tools: List<ToolDefinition> = Catalog.domainsFor(domains)
        if (tools.isEmpty()) return Outcome.Declined("no tools for domains $domains")

        val slice = tools.take(maxToolsPerRequest)
        return when (val result = engine.callTools(text, slice)) {
            is ToolResult.Called -> {
                val definition = slice.firstOrNull { it.id == ToolId(result.toolId) }
                val args = result.arguments ?: emptyMap()
                val missing = definition?.requiredParams?.filterNot { it in args.keys }.orEmpty()
                when {
                    definition == null ->
                        // ⛔ This is the guard against a Tier 1 call that would shadow
                        // Tier 2, and I tried to add a second one ("reject unless the
                        // tool's domain is in the router's domains") and then deleted
                        // it, because it is provably unreachable. Recording why, so
                        // nobody adds it again:
                        //
                        //   slice = Catalog.domainsFor(domains).take(maxToolsPerRequest)
                        //   Catalog.domainsFor(d) == ALL.filter { it.domain in d }
                        //
                        // So every tool in `slice` already has `domain in domains`,
                        // which makes `definition.domain !in domains` always false.
                        // The slice *cannot* contain a tool outside the router's belief,
                        // so a tool outside it reaches us as `definition == null` —
                        // the branch on the left, which declines. That branch also
                        // covers the truncation case (a tool in `domains` that fell off
                        // the end of a 6-tool slice), which a domain test could not.
                        //
                        // The two real defences are therefore the ones that exist: the
                        // empty-domain gate above, which refuses to run Tier 1 at all
                        // without a belief, and the fact that the slice is built
                        // *only* from the router's domains.
                        Outcome.Declined("model called unknown tool ${result.toolId}")

                    missing.isNotEmpty() ->
                        // Better to ask than to half-run a command. The router's own
                        // Clarify path declines for the same reason.
                        Outcome.Declined("model omitted ${missing.joinToString(", ")}")

                    else -> Outcome.Action(ToolCall(ToolId(result.toolId), mapArgs(args, definition)))
                        .also {
                            // Every decline below is already logged by CommandPipeline,
                            // which made "the tool ran" indistinguishable from "Tier 0
                            // routed it" — the tier that produced a call was unobservable.
                            // This is the only line that says the model chose it.
                            Timber.i(
                                "Tier 1 called %s with %s (%d tools offered)",
                                result.toolId,
                                args.keys.sorted(),
                                slice.size,
                            )
                        }
                }
            }

            // Log what the model actually emitted, not just that it declined. The
            // decline message alone is indistinguishable between "the prompt was
            // mis-rendered so the model saw no question" and "the prompt was fine
            // and the model simply would not call a tool", and those need opposite
            // fixes. The reply text is the only thing that tells them apart.
            is ToolResult.Answered -> {
                Timber.i("Tier 1 declined: model answered instead of calling a tool: %s", result.text)
                Outcome.Declined("model answered instead of calling a tool")
            }
            is ToolResult.UnknownTool -> Outcome.Declined("model called ${result.toolId} outside the slice")
        }
    }

    

    /**
     * Releases the engine's native handle. Safe to call more than once, and safe
     * to call on a handler whose model never loaded — the engine's own `close`
     * is written to tolerate that, which is what makes swapping models in
     * [AssistantRuntime.installTier1] a plain replacement instead of a lifetime
     * contract.
     */
    fun close() {
        engine.close()
    }

    /**
     * Model strings to typed args.
     *
     * Time and duration keep their raw string form here; [commandArgs] promotes
     * them to [Arg.Time] / [Arg.Duration] using the same parsers as the
     * deterministic rules. They are re-parsed relative to *now*, which is correct
     * for a command that means "20 minutes from when I spoke".
     */
    internal fun mapArgs(arguments: Map<String, Any?>, definition: ToolDefinition): Map<String, Arg> {
        val out = LinkedHashMap<String, Arg>()
        arguments.forEach { (name, raw) ->
            val spec = definition.param(name) ?: return@forEach
            val value = raw?.toString()?.trim()?.takeIf { it.isNotEmpty() && it != "null" } ?: return@forEach
            out[name] = when (spec.type) {
                ParamType.STRING -> Arg.Text(value)

                ParamType.STRING_ARRAY -> Arg.TextList(
                    value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                )

                ParamType.NUMBER -> value.toDoubleOrNull()?.let { Arg.Num(it) } ?: Arg.Text(value)

                ParamType.BOOLEAN -> Arg.Bool(
                    value.equals("true", ignoreCase = true) || value.equals("yes", ignoreCase = true)
                )

                ParamType.TIME -> typedTimeSlot(value) ?: Arg.Text(value)

                ParamType.DURATION -> typedDurationSlot(value) ?: Arg.Text(value)
            }
        }
        return out
    }

    /** Typed time slot, or null when the model's string is not a time at all. */
    internal fun typedTimeSlot(value: String): Arg.Time? {
        val point = timeParser.parse(value) ?: return null
        return Arg.Time(point)
    }

    /** Typed duration slot, or null when the string is not a duration. */
    internal fun typedDurationSlot(value: String): Arg.Duration? {
        val millis = durationParser.parse(value)?.millis ?: return null
        return Arg.Duration(millis)
    }

    companion object {
        /**
         * Cap on schema size per request. Two halves of the prefill budget: ~150
         * tokens/tool, and the model's KV cache is 1024. At 6 tools the schema
         * alone is ~900 tokens and the prompt stops fitting.
         */
        const val DEFAULT_MAX_TOOLS = 6
    }
}
