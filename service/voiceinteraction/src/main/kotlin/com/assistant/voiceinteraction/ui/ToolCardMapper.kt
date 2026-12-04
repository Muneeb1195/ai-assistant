package com.assistant.voiceinteraction.ui

import com.assistant.designsystem.components.ActionCardKind
import com.assistant.designsystem.components.ToolCardModel
import com.assistant.intent.registry.Catalog
import com.assistant.model.Arg
import com.assistant.model.ToolCall
import com.assistant.tools.ToolOutcome

/** Maps a Tier 0 [ToolCall] + [ToolOutcome] into a rich native [ToolCardModel]. */
object ToolCardMapper {

    fun map(call: ToolCall, outcome: ToolOutcome, spoken: String): ToolCardModel {
        val id = call.toolId.value
        val title = Catalog.byId[call.toolId]?.title ?: id

        return when {
            id == "time.alarm.set" -> {
                val time = (call.args["time"] as? Arg.Time)?.value
                val headline = time?.let { format12h(it.hour, it.minute) } ?: spoken
                val label = (call.args["label"] as? Arg.Text)?.value
                ToolCardModel(
                    kind = ActionCardKind.TIME,
                    title = "Alarm",
                    headline = headline,
                    subtitle = label ?: "Set via Clock",
                )
            }

            id == "time.timer.set" -> {
                val label = (call.args["label"] as? Arg.Text)?.value
                ToolCardModel(
                    kind = ActionCardKind.TIME,
                    title = "Timer",
                    headline = spoken.removePrefix("Setting a timer for ").ifBlank { spoken },
                    subtitle = label ?: "Running in Clock",
                )
            }

            id == "time.reminder.add" || id == "time.reminder.list" || id == "calendar.add" -> {
                ToolCardModel(
                    kind = ActionCardKind.TIME,
                    title = title,
                    headline = spoken,
                    subtitle = if (id == "time.reminder.add") "Saved on device" else null,
                )
            }

            id == "query.weather" -> {
                val place = (call.args["place"] as? Arg.Text)?.value
                ToolCardModel(
                    kind = ActionCardKind.WEATHER,
                    title = place?.let { "Weather · $it" } ?: "Weather",
                    headline = spoken,
                )
            }

            id == "query.calculate" || id == "query.convert" -> {
                val expr = (call.args["expression"] as? Arg.Text)?.value
                val cleanAnswer = spoken.removePrefix("It's ").trim()
                ToolCardModel(
                    kind = ActionCardKind.MATH,
                    title = if (id == "query.convert") "Conversion" else "Calculator",
                    headline = cleanAnswer,
                    subtitle = expr,
                    copyableText = cleanAnswer,
                )
            }

            else -> {
                val subtitle = when (outcome) {
                    is ToolOutcome.Delegate -> "Handed off to app"
                    is ToolOutcome.PermissionRequired -> "Permission needed"
                    is ToolOutcome.Disambiguate -> "Choose an option"
                    is ToolOutcome.Failed -> outcome.reason
                    is ToolOutcome.NotImplemented -> outcome.reason
                    is ToolOutcome.Done -> null
                }
                ToolCardModel(
                    kind = ActionCardKind.STATUS,
                    title = title,
                    headline = spoken,
                    subtitle = subtitle,
                )
            }
        }
    }

    private fun format12h(hour24: Int, minute: Int): String {
        val h12 = if (hour24 % 12 == 0) 12 else hour24 % 12
        val ampm = if (hour24 < 12) "AM" else "PM"
        return "%d:%02d %s".format(h12, minute, ampm)
    }
}
