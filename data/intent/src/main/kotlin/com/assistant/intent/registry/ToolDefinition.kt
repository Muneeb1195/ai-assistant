package com.assistant.intent.registry

import com.assistant.model.ToolDomain
import com.assistant.model.ToolId

/** Declared types for a tool parameter. Maps to the Phase 3 JSON schema. */
enum class ParamType { STRING, NUMBER, BOOLEAN, TIME, DURATION, STRING_ARRAY }

/**
 * One parameter of a tool.
 *
 * [description] is not documentation for us — it is **prompt weight**. Phase 3
 * exports the catalog as the JSON tool list sent to FunctionGemma, and prefill
 * tokens are the single biggest latency cost in the whole system. Write these
 * as short, unambiguous instructions to a 270M model, not prose for humans.
 */
data class ParamSpec(
    val name: String,
    val description: String,
    val type: ParamType,
    val required: Boolean = true,
)

/** A tool the assistant can invoke. */
data class ToolDefinition(
    val id: ToolId,
    val title: String,
    val domain: ToolDomain,
    val description: String,
    val params: List<ParamSpec> = emptyList(),
) {
    val requiredParams: List<String> get() = params.filter { it.required }.map { it.name }

    fun param(name: String): ParamSpec? = params.firstOrNull { it.name == name }
}
