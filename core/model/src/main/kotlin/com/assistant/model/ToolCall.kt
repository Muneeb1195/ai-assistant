package com.assistant.model

/**
 * What the router decided: one tool, fully specified.
 *
 * Immutable and dependency-free on purpose — it crosses from the pure-JVM intent
 * layer into the Android tool layer, so it cannot reference anything on-device.
 */
@kotlinx.serialization.Serializable
data class ToolCall(
    val toolId: ToolId,
    val args: Map<String, Arg> = emptyMap(),
) {
    /** Convenience accessor; keeps `it.arg("body")` readable at call sites. */
    fun arg(name: String): Arg? = args[name]

    fun text(name: String): String? = (args[name] as? Arg.Text)?.value

    override fun toString(): String = "ToolCall(${toolId.value}, $args)"
}
