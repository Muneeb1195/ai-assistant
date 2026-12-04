package com.assistant.intent

import com.assistant.common.Calculator
import com.assistant.common.UnitConverter
import com.assistant.model.Arg
import com.assistant.model.ToolCall
import com.assistant.model.ToolId

/**
 * Pure-JVM multi-turn memory for Tier 0.
 *
 * Tracks the last executed tool, contact, place, calculation result, and toggle
 * target so conversational follow-ups ("what about Islamabad?", "call him",
 * "turn it off", "make it 7:30 instead", "divide that by 3") resolve cleanly
 * at Tier 0 without touching an LLM.
 */
data class ConversationContext(
    val lastToolId: ToolId? = null,
    val lastArgs: Map<String, Arg> = emptyMap(),
    val lastContact: String? = null,
    val lastPlace: String? = null,
    val lastCalcValue: Double? = null,
    val lastToggleToolId: ToolId? = null,
    val lastToggleEnabled: Boolean? = null,
) {
    fun withTurn(call: ToolCall): ConversationContext {
        val id = call.toolId.value
        val contact = when (id) {
            "call.dial", "message.sms", "message.whatsapp" ->
                (call.args["recipient"] as? Arg.Text)?.value ?: lastContact
            else -> lastContact
        }
        val place = when (id) {
            "query.weather", "query.time", "query.date" ->
                (call.args["place"] as? Arg.Text)?.value ?: lastPlace
            "navigation.start" ->
                (call.args["destination"] as? Arg.Text)?.value ?: lastPlace
            else -> lastPlace
        }
        val calcVal = when (id) {
            "query.calculate" -> {
                val expr = (call.args["expression"] as? Arg.Text)?.value
                when (val res = expr?.let { Calculator.evaluate(it) }) {
                    is Calculator.Result.Value -> res.number
                    is Calculator.Result.TextAnswer -> res.numericValue ?: lastCalcValue
                    else -> lastCalcValue
                }
            }
            "query.convert" -> {
                val expr = (call.args["expression"] as? Arg.Text)?.value
                (expr?.let { UnitConverter.convert(it) } as? UnitConverter.Result.Converted)?.value ?: lastCalcValue
            }
            else -> lastCalcValue
        }
        val isToggle = id in TOGGLE_TOOLS
        return ConversationContext(
            lastToolId = call.toolId,
            lastArgs = call.args,
            lastContact = contact,
            lastPlace = place,
            lastCalcValue = calcVal,
            lastToggleToolId = if (isToggle) call.toolId else lastToggleToolId,
            lastToggleEnabled = if (isToggle) (call.args["enabled"] as? Arg.Bool)?.enabled else lastToggleEnabled,
        )
    }

    companion object {
        val EMPTY = ConversationContext()
        private val TOGGLE_TOOLS = setOf(
            "device.flashlight",
            "network.wifi",
            "network.bluetooth",
            "network.airplane",
            "setting.dnd",
        )
    }
}
