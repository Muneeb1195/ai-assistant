package com.assistant.tools

import com.assistant.model.Arg
import com.assistant.model.ToolCall

/**
 * What a tool did, from the caller's point of view.
 *
 * The distinction that matters is [Delegate] vs everything else. Alarms, calls,
 * navigation and messaging are all *other apps' jobs* on Android — there is no
 * API to set an alarm or send a WhatsApp message, only an intent to suggest. So
 * the executor never claims to have done those things; it hands back an intent
 * and lets the assistant surface decide how to fire it. That keeps the executor
 * unit-testable and keeps "the assistant did X" honest.
 *
 * Tools that are genuinely local (torch, clock/battery answers) resolve to
 * [Done] with the sentence the assistant should say back.
 */
sealed interface ToolOutcome {

    val toolId: String

    /** Handled entirely in-process; [message] is safe to speak aloud. */
    data class Done(
        override val toolId: String,
        val message: String,
    ) : ToolOutcome

    /** Hand this to the OS. [message] is shown while the other app opens. */
    data class Delegate(
        override val toolId: String,
        val intent: android.content.Intent,
        val message: String,
    ) : ToolOutcome

    /** The tool is real but unimplemented in this build. */
    data class NotImplemented(
        override val toolId: String,
        val reason: String,
    ) : ToolOutcome

    /** Missing a runtime permission; the surface should request [permission] and retry. */
    data class PermissionRequired(
        override val toolId: String,
        val permission: String,
        val message: String,
    ) : ToolOutcome

    /** Multiple candidates matched a slot (e.g. two contacts named "Ali"); ask user to pick. */
    data class Disambiguate(
        override val toolId: String,
        val slotName: String,
        val prompt: String,
        val options: List<String>,
    ) : ToolOutcome

    /** Reached the tool and could not complete — usually a missing app. */
    data class Failed(
        override val toolId: String,
        val reason: String,
    ) : ToolOutcome
}

/**
 * Runs one [ToolCall]. Suspend so Phase 3's network and model calls can live in
 * the same interface without a second abstraction.
 */
fun interface ToolExecutor {
    suspend fun execute(call: ToolCall): ToolOutcome
}

// ---- argument accessors -------------------------------------------------
//
// The router deliberately emits only primitive args (see :core:model), so a tool
// reads them with a cast rather than a lookup table. These keep the casts and
// the blank-vs-missing question in one place.

internal val ToolCall.toolIdValue: String get() = toolId.value

internal fun ToolCall.text(key: String): String? =
    (args[key] as? Arg.Text)?.value?.takeIf { it.isNotBlank() }

internal fun ToolCall.boolOr(key: String, default: Boolean): Boolean =
    (args[key] as? Arg.Bool)?.enabled ?: default

internal fun ToolCall.timeArg(): com.assistant.model.TimePoint? =
    (args["time"] as? Arg.Time)?.value

internal fun ToolCall.durationArg(): Long? =
    (args["duration"] as? Arg.Duration)?.millis
