package com.assistant.intent.routing

import com.assistant.common.Calculator
import com.assistant.common.DateMathCalculator
import com.assistant.common.NormalizedText
import com.assistant.common.UnitConverter
import com.assistant.model.Arg
import com.assistant.model.ToolId

// ---- media -----------------------------------------------------------

private val APP_SUFFIX = Regex("""(?:on|in|with|using)\s+(\S+)$""")

internal fun AssistantRules.mediaRules(): List<RoutingRule> = listOf(
    RoutingRule(
        id = "media/next",
        regex = Regex("""^(?:next\s+(?:song|track|music|video)|skip(?:\s+(?:this|the))?\s+(?:song|track)|skip)$"""),
        toolId = ToolId("media.next"),
        priority = 69,
        extract = { _, _ -> noArgs(0.95f) },
    ),
    RoutingRule(
        id = "media/previous",
        regex = Regex("""^(?:previous\s+(?:song|track)|last\s+(?:song|track)|go\s+back\s+(?:a\s+)?(?:song|track))$"""),
        toolId = ToolId("media.previous"),
        priority = 69,
        extract = { _, _ -> noArgs(0.95f) },
    ),
    RoutingRule(
        id = "media/pause",
        regex = Regex("""^(?:pause|stop)\s+(?:the\s+)?(?:music|song|video|playback|audio|it)$"""),
        toolId = ToolId("media.pause"),
        priority = 68,
        extract = { _, _ -> noArgs(0.95f) },
    ),
    RoutingRule(
        id = "media/resume",
        regex = Regex("""^resume(?:\s+(?:the\s+)?(?:music|playback))?$"""),
        toolId = ToolId("media.play"),
        priority = 67,
        extract = { _, _ -> noArgs(0.9f) },
    ),
    RoutingRule(
        id = "media/play-something",
        regex = Regex("""^(?:play|put\s+on)\s+(?:some\s+)?(?:music|something|anything|it|a\s+song)$"""),
        toolId = ToolId("media.play"),
        priority = 66,
        extract = { _, _ -> noArgs(0.9f) },
    ),
    RoutingRule(
        id = "media/play-verb",
        regex = Regex("""^(?:play|put\s+on|listen\s+to)\s+(.+)$"""),
        toolId = ToolId("media.play"),
        priority = 64,
        extract = { n, m ->
            var query = n.slice(m, 1)
            val args = mutableMapOf<String, Arg>()

            APP_SUFFIX.find(query)?.let { appMatch ->
                args["app"] = Arg.Text(appMatch.groupValues[1])
                query = query.substring(0, appMatch.range.first).trim()
            }

            if (query.isNotBlank()) args["query"] = Arg.Text(query)
            RuleOutcome.Filled(args, 0.9f)
        },
    ),
    RoutingRule(
        id = "media/pause-bare",
        regex = Regex("""^(?:pause|stop|halt)$"""),
        toolId = ToolId("media.pause"),
        priority = 12,
        extract = { _, _ -> noArgs(0.75f) },
    ),
)

// ---- device ----------------------------------------------------------

internal fun AssistantRules.deviceRules(): List<RoutingRule> = listOf(
    RoutingRule(
        id = "device/volume-set",
        regex = Regex("""^(?:set\s+|put\s+|make\s+)?(?:the\s+)?(?:media\s+)?volume\s+(?:to\s+)?(\d{1,3})\s*(?:%|percent)?$"""),
        toolId = ToolId("device.volume"),
        priority = 62,
        extract = { _, m ->
            val pct = (m.groupValues[1].toDoubleOrNull() ?: 50.0).coerceIn(0.0, 100.0)
            filled("percent" to Arg.Num(pct))
        },
    ),
    RoutingRule(
        id = "device/volume-adjust",
        regex = Regex("""^(?:(raise|increase|boost)|(lower|decrease|reduce))\s+(?:the\s+)?(?:media\s+)?volume$"""),
        toolId = ToolId("device.volume"),
        priority = 60,
        extract = { _, m -> volumeArg(if (m.groupValues[1].isNotEmpty()) "up" else "down") },
    ),
    RoutingRule(
        id = "device/brightness-adjust",
        regex = Regex("""^(?:(raise|increase|turn\s+up)|(lower|decrease|turn\s+down))\s+(?:the\s+)?(?:screen\s+)?brightness$"""),
        toolId = ToolId("device.brightness"),
        priority = 60,
        extract = { _, m ->
            filled("direction" to Arg.Text(if (m.groupValues[1].isNotEmpty()) "up" else "down"))
        },
    ),
    RoutingRule(
        id = "device/brightness-extreme",
        regex = Regex("""^(?:(max|maximum|full)|(min|minimum|lowest))\s+(?:screen\s+)?brightness$"""),
        toolId = ToolId("device.brightness"),
        priority = 60,
        extract = { _, m ->
            filled("percent" to Arg.Num(if (m.groupValues[1].isNotEmpty()) 100.0 else 10.0))
        },
    ),
    RoutingRule(
        id = "settings/open",
        regex = Regex("""^open\s+(?:the\s+)?(?:(battery|storage|sound|audio|display|screen|apps|applications|security|privacy|location|network|wifi|bluetooth)\s+)?settings$"""),
        toolId = ToolId("settings.open"),
        priority = 55,
        extract = { _, m ->
            val section = m.groupValues[1].takeIf { it.isNotBlank() }
            if (section != null) filled("section" to Arg.Text(section)) else noArgs(0.95f)
        },
    ),
    RoutingRule(
        id = "device/volume-noun-first",
        regex = Regex("""^(?:volume|sound)\s+(up|down)$"""),
        toolId = ToolId("device.volume"),
        priority = 60,
        extract = { _, m -> volumeArg(m.groupValues[1]) },
    ),
    RoutingRule(
        id = "device/brightness-set",
        regex = Regex("""^(?:set\s+|put\s+|make\s+)?(?:the\s+)?brightness\s+(?:to\s+)?(\d{1,3})\s*(?:%|percent)?$"""),
        toolId = ToolId("device.brightness"),
        priority = 61,
        extract = { _, m ->
            val pct = (m.groupValues[1].toDoubleOrNull() ?: 50.0).coerceIn(0.0, 100.0)
            filled("percent" to Arg.Num(pct))
        },
    ),
    RoutingRule(
        id = "device/brightness-noun-first",
        regex = Regex("""^brightness\s+(up|down|brighter|dimmer|darker)$"""),
        toolId = ToolId("device.brightness"),
        priority = 59,
        extract = { _, m ->
            val d = m.groupValues[1]
            filled(
                "direction" to Arg.Text(
                    when (d) {
                        "up", "brighter" -> "up"
                        else -> "down"
                    },
                ),
            )
        },
    ),
    RoutingRule(
        id = "device/volume-turn",
        regex = Regex("""^turn\s+(up|down)\s+(?:the\s+)?volume$"""),
        toolId = ToolId("device.volume"),
        priority = 59,
        extract = { _, m -> volumeArg(m.groupValues[1]) },
    ),
    RoutingRule(
        id = "device/volume-the",
        regex = Regex("""^(?:turn\s+)?(?:the\s+)?volume\s+(up|down)$"""),
        toolId = ToolId("device.volume"),
        priority = 58,
        extract = { _, m -> volumeArg(m.groupValues[1]) },
    ),
    RoutingRule(
        id = "device/torch-turn",
        regex = Regex("""^(?:turn|switch|put)\s+(on|off)\s+(?:the\s+)?(?:flashlight|torch|light)$"""),
        toolId = ToolId("device.flashlight"),
        priority = 58,
        extract = { _, m -> onOff(m.groupValues[1] == "on") },
    ),
    RoutingRule(
        id = "device/mute",
        regex = Regex("""^(mute|unmute|silence)$"""),
        toolId = ToolId("device.volume"),
        priority = 55,
        extract = { _, m -> volumeArg(if (m.groupValues[1] == "unmute") "up" else "mute") },
    ),
    RoutingRule(
        id = "device/louder",
        regex = Regex("""^(?:make\s+it\s+)?(louder|quieter)$"""),
        toolId = ToolId("device.volume"),
        priority = 54,
        extract = { _, m -> volumeArg(if (m.groupValues[1] == "louder") "up" else "down") },
    ),
    RoutingRule(
        id = "device/torch-noun-first",
        regex = Regex("""^(?:flashlight|torch|light)\s+(on|off)$"""),
        toolId = ToolId("device.flashlight"),
        priority = 57,
        extract = { _, m -> onOff(m.groupValues[1] == "on") },
    ),
    RoutingRule(
        id = "device/torch-enable",
        regex = Regex("""^((?:enable|disable))\s+(?:the\s+)?(?:flashlight|torch|light)$"""),
        toolId = ToolId("device.flashlight"),
        priority = 56,
        extract = { _, m -> onOff(m.groupValues[1] == "enable") },
    ),
    RoutingRule(
        id = "device/brightness-up",
        regex = Regex("""^make\s+it\s+(brighter|dimmer|darker)$"""),
        toolId = ToolId("device.brightness"),
        priority = 53,
        extract = { _, m ->
            filled("direction" to Arg.Text(if (m.groupValues[1] == "brighter") "up" else "down"))
        },
    ),
    RoutingRule(
        id = "device/dim-screen",
        regex = Regex("""^dim\s+(?:the\s+)?(?:screen|display)$"""),
        toolId = ToolId("device.brightness"),
        priority = 52,
        extract = { _, _ -> filled("direction" to Arg.Text("down")) },
    ),
    RoutingRule(
        id = "device/torch-bare",
        regex = Regex("""^(?:flashlight|torch)$"""),
        toolId = ToolId("device.flashlight"),
        priority = 10,
        // A bare noun is a guess, not an instruction: "on" is the likely
        // intent but we refuse to claim high confidence for it.
        extract = { _, _ -> onOff(true, confidence = 0.8f) },
    ),
)

// ---- connectivity ----------------------------------------------------

internal fun AssistantRules.connectivityRules(): List<RoutingRule> =
    toggleRules("network/wifi", """wi\s*fi""", ToolId("network.wifi"), 50) +
        toggleRules("network/bluetooth", """bluetooth""", ToolId("network.bluetooth"), 50) +
        toggleRules("network/airplane", """(?:airplane|aeroplane)\s+mode""", ToolId("network.airplane"), 50) +
        toggleRules("setting/dnd", """(?:do\s+not\s+disturb|dnd)""", ToolId("setting.dnd"), 48) +
        listOf(
            // "silence my phone" names no setting, so [toggleRules] cannot see it:
            // every generated form requires the literal noun do-not-disturb or
            // dnd. The phrase reached Tier 1, and on device the 270M model
            // answered `call:network.dial` — the wrong TOOL, not a wrong
            // argument. Tier 1 is offered every escalated utterance, so an
            // unmapped everyday phrase is exactly where it invents.
            //
            // Do-not-disturb is the reading taken here and the user chose it.
            // It is a judgement call — "silence" could mean mute the ringer,
            // which would be device.volume — so this is recorded rather than
            // buried. Only the affirmative is claimed; "unsilence my phone"
            // and friends are not guessed at, because guessing polarity on a
            // phrase with no noun is how a toggle rule gets inverted.
            RoutingRule(
                id = "setting/dnd/silence",
                regex = Regex("""^(?:please\s+)?silence\s+(?:my|the)\s+phone$"""),
                toolId = ToolId("setting.dnd"),
                priority = 52,
                extract = { _, _ -> onOff(true) },
            ),
        )

internal fun AssistantRules.cameraRules(): List<RoutingRule> = listOf(
    RoutingRule(
        id = "camera/open",
        regex = Regex("""^(?:open\s+(?:the\s+)?camera|take\s+a\s+(photo|picture|pic|selfie)|(?:record|shoot)\s+a\s+(video))$"""),
        toolId = ToolId("camera.open"),
        priority = 56,
        extract = { _, m ->
            val mode = when {
                m.groupValues[1] == "selfie" -> "selfie"
                m.groupValues[2].isNotEmpty() -> "video"
                else -> "photo"
            }
            filled("mode" to Arg.Text(mode))
        },
    ),
)

/**
 * Builds the standard surface forms for an on/off system setting.
 * Generated rather than hand-written because getting these subtly
 * inconsistent is how you end up with "turn off wifi" silently failing.
 *
 * ⛔ The `noun-last` form exists because its absence was a measured bug, not a
 * hypothetical one. [verb-polarity-noun] requires the polarity to come *immediately*
 * after the verb, so it cannot read the equally natural verb-noun-polarity order.
 * On the shipped INT4 bundle, `switch wifi off` and `turn the wifi off` both fell
 * through to Tier 1, which got their polarity **wrong** (`enabled=true`), while
 * `turn off wifi` and `disable wifi` were answered correctly. Tier 0 and Tier 1
 * failing on exactly the same two word orders is what identified this as a
 * phrasing-coverage gap rather than a quantization problem.
 */
internal fun AssistantRules.toggleRules(prefix: String, noun: String, toolId: ToolId, priority: Int) = listOf(
    RoutingRule(
        id = "$prefix/turn",
        regex = Regex("""^(?:turn|switch|put)\s+(on|off)\s+(?:the\s+)?$noun$"""),
        toolId = toolId,
        priority = priority,
        extract = { _, m -> onOff(m.groupValues[1] == "on") },
    ),
    RoutingRule(
        id = "$prefix/noun-last",
        regex = Regex("""^(?:turn|switch|put)\s+(?:the\s+)?$noun\s+(on|off)$"""),
        toolId = toolId,
        priority = priority - 1,
        extract = { _, m -> onOff(m.groupValues[1] == "on") },
    ),
    RoutingRule(
        id = "$prefix/noun-first",
        regex = Regex("""^$noun\s+(on|off)$"""),
        toolId = toolId,
        priority = priority - 2,
        extract = { _, m -> onOff(m.groupValues[1] == "on") },
    ),
    RoutingRule(
        id = "$prefix/enable",
        regex = Regex("""^((?:enable|disable))\s+(?:the\s+)?$noun$"""),
        toolId = toolId,
        priority = priority - 4,
        extract = { _, m -> onOff(m.groupValues[1] == "enable") },
    ),
    RoutingRule(
        id = "$prefix/enable-last",
        regex = Regex("""^(?:enable|disable)\s+(?:the\s+)?$noun\s+(on|off)$"""),
        toolId = toolId,
        priority = priority - 5,
        extract = { _, m -> onOff(m.groupValues[1] == "enable") },
    ),
)

// ---- apps ------------------------------------------------------------

internal fun AssistantRules.appRules(): List<RoutingRule> = listOf(
    RoutingRule(
        id = "web/open",
        regex = Regex("""^(?:open|go\s+to|visit|browse(?:\s+to)?)\s+(.+)$"""),
        toolId = ToolId("web.open"),
        priority = 25,
        extract = { n, m ->
            val rawTarget = n.slice(m, 1).lowercase()
            if (Regex("""^[a-z0-9-]+(?:\.[a-z0-9-]+)+(?:/\S*)?$""").matches(rawTarget)) {
                filled("url" to Arg.Text(rawTarget))
            } else {
                null
            }
        },
    ),
    RoutingRule(
        id = "app/open",
        regex = Regex("""^(?:open|launch|start|run)\s+(?:the\s+)?(.+)$"""),
        toolId = ToolId("app.open"),
        priority = 20,
        extract = { n, m ->
            val app = n.slice(m, 1)
            if (app.isBlank()) incomplete(listOf("appName"))
            else RuleOutcome.Filled(mapOf("appName" to Arg.Text(app)), 0.9f)
        },
    ),
    // The verb alone means "…something". Ask which, never guess.
    RoutingRule(
        id = "app/open-bare",
        regex = Regex("""^(?:open|launch|start|run)$"""),
        toolId = ToolId("app.open"),
        priority = 19,
        extract = { _, _ -> incomplete(listOf("appName")) },
    ),
)

