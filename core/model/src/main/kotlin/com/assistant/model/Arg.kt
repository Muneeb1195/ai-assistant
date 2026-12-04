package com.assistant.model

/**
 * A resolved slot value attached to a [ToolCall].
 *
 * Deliberately a **small closed set of primitives**. The router never emits
 * domain objects — no `Contact`, no `InstalledApp`, no `CalendarEvent` — because
 * the router has no access to those on-device indices (that would drag
 * `android.*` into a module that must stay pure JVM).
 *
 * Instead it emits the raw spoken text, and the Android tool layer resolves it
 * against Contacts / PackageManager / a fuzzy-match index. That keeps every NLU
 * decision testable in milliseconds with no device, and it means a slot that
 * fails to resolve is a *tool-layer* problem with a clean recovery path, not a
 * router problem that needs retraining.
 */
@kotlinx.serialization.Serializable
sealed interface Arg {
    /** Free-form text: message bodies, labels, destinations, search queries. */
    @kotlinx.serialization.Serializable
    data class Text(val value: String) : Arg

    /** Numeric value: brightness percent, absolute volume level. */
    @kotlinx.serialization.Serializable
    data class Num(val value: Double) : Arg

    /** On/off state: flashlight, Wi-Fi, Bluetooth, Do Not Disturb. */
    @kotlinx.serialization.Serializable
    data class Bool(val enabled: Boolean) : Arg

    /** Absolute wall-clock time — alarms, reminders. */
    @kotlinx.serialization.Serializable
    data class Time(val value: TimePoint) : Arg

    /** Relative length in milliseconds — timers. */
    @kotlinx.serialization.Serializable
    data class Duration(val millis: Long) : Arg

    /** Enumerated spoken values: weekdays for a repeating alarm. */
    @kotlinx.serialization.Serializable
    data class TextList(val values: List<String>) : Arg
}
