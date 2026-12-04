package com.assistant.intent.registry

import com.assistant.model.ToolDomain
import com.assistant.model.ToolId

/**
 * The assistant's tool catalog.
 *
 * Two jobs:
 *
 * 1. **Contract for the Android tool layer.** `:data:tools` implements these;
 *    the ids here are what the router emits and what the executor dispatches
 *    on. Adding a capability means adding an entry here plus a rule plus a
 *    fixture — in that order.
 *
 * 2. **Phase 3 prompt scaffolding.** [domainsFor] exists so the cascade can
 *    send FunctionGemma only the small slice of the catalog relevant to an
 *    utterance. With ~22 tools the full schema is ~2,000–4,000 prefill tokens,
 *    which is the difference between a 0.3 s and a multi-second time-to-first
 *    token. Subsetting is why the [ToolDomain] taxonomy is not optional.
 */
object Catalog {

    private val ALL: List<ToolDefinition> = listOf(
        // ---- TIME -------------------------------------------------------
        ToolDefinition(
            id = ToolId("time.alarm.set"),
            title = "Set alarm",
            domain = ToolDomain.TIME,
            description = "Set an alarm for a specific wall-clock time of day.",
            params = listOf(
                ParamSpec("time", "Wall-clock time the alarm fires, 24h form.", ParamType.TIME),
                ParamSpec("label", "Short name for the alarm, if the user gave one.", ParamType.STRING, required = false),
                ParamSpec(
                    "repeat",
                    "Weekdays to repeat on, if the user said so.",
                    ParamType.STRING_ARRAY,
                    required = false,
                ),
            ),
        ),
        ToolDefinition(
            id = ToolId("time.timer.set"),
            title = "Set timer",
            domain = ToolDomain.TIME,
            description = "Set a countdown timer for a length of time.",
            params = listOf(
                ParamSpec("duration", "How long to count down, in milliseconds.", ParamType.DURATION),
                ParamSpec("label", "Short name for the timer, if given.", ParamType.STRING, required = false),
            ),
        ),
        ToolDefinition(
            id = ToolId("time.reminder.add"),
            title = "Add reminder",
            domain = ToolDomain.TIME,
            description = "Create a reminder to be shown later.",
            params = listOf(
                ParamSpec("text", "What to be reminded about.", ParamType.STRING),
                ParamSpec("time", "When to surface the reminder, if a time was given.", ParamType.TIME, required = false),
            ),
        ),

        // ---- QUERY ------------------------------------------------------
        ToolDefinition(
            id = ToolId("query.time"),
            title = "Current time",
            domain = ToolDomain.QUERY,
            description = "Say the current time aloud. Without a place this is where the phone is.",
            params = listOf(
                ParamSpec("place", "A city or place the user named, if they named one.", ParamType.STRING, required = false),
            ),
        ),
        ToolDefinition(
            id = ToolId("query.date"),
            title = "Current date",
            domain = ToolDomain.QUERY,
            description = "Say today's date and day of the week aloud. Without a place this is where the phone is.",
            params = listOf(
                ParamSpec("place", "A city or place the user named, if they named one.", ParamType.STRING, required = false),
            ),
        ),
        ToolDefinition(
            id = ToolId("query.battery"),
            title = "Battery status",
            domain = ToolDomain.QUERY,
            description = "Report battery level and whether the phone is charging.",
        ),
        ToolDefinition(
            id = ToolId("query.calculate"),
            title = "Calculate",
            domain = ToolDomain.QUERY,
            description = "Evaluate an arithmetic expression exactly. The executor computes, never guesses.",
            params = listOf(
                ParamSpec("expression", "The sum as spoken, digits and operator words.", ParamType.STRING),
            ),
        ),
        ToolDefinition(
            id = ToolId("query.weather"),
            title = "Current weather",
            domain = ToolDomain.QUERY,
            description = "Say the current weather, from the weather service. Without a place it answers for where the phone is.",
            params = listOf(
                ParamSpec("place", "A city or place the user named, if they named one.", ParamType.STRING, required = false),
            ),
        ),
        ToolDefinition(
            id = ToolId("query.search"),
            title = "Web search",
            domain = ToolDomain.QUERY,
            description = "Search the web for something the user asked about.",
            params = listOf(
                ParamSpec("query", "The exact search text the user asked about.", ParamType.STRING),
            ),
        ),

        // ---- MESSAGE ----------------------------------------------------
        ToolDefinition(
            id = ToolId("message.sms"),
            title = "Send SMS",
            domain = ToolDomain.MESSAGE,
            description = "Send a text/SMS message to a contact.",
            params = listOf(
                ParamSpec("recipient", "Who to text: a contact name as spoken, not a phone number.", ParamType.STRING),
                ParamSpec("body", "The exact message text to send.", ParamType.STRING),
            ),
        ),
        ToolDefinition(
            id = ToolId("message.whatsapp"),
            title = "Send WhatsApp message",
            domain = ToolDomain.MESSAGE,
            description = "Send a WhatsApp message to a contact.",
            params = listOf(
                ParamSpec("recipient", "Who to message: a contact name as spoken.", ParamType.STRING),
                ParamSpec("body", "The exact message text to send.", ParamType.STRING),
            ),
        ),

        // ---- CALL -------------------------------------------------------
        ToolDefinition(
            id = ToolId("call.dial"),
            title = "Place a call",
            domain = ToolDomain.CALL,
            description = "Place a phone call to a contact.",
            params = listOf(
                ParamSpec("recipient", "Who to call: a contact name as spoken.", ParamType.STRING),
            ),
        ),

        // ---- NAVIGATION -------------------------------------------------
        ToolDefinition(
            id = ToolId("navigation.start"),
            title = "Navigate",
            domain = ToolDomain.NAVIGATION,
            description = "Start turn-by-turn navigation to a destination.",
            params = listOf(
                ParamSpec("destination", "Where to go: place name or address.", ParamType.STRING),
                ParamSpec("mode", "Driving, walking, cycling or transit, if specified.", ParamType.STRING, required = false),
            ),
        ),

        // ---- MEDIA ------------------------------------------------------
        ToolDefinition(
            id = ToolId("media.play"),
            title = "Play media",
            domain = ToolDomain.MEDIA,
            description = "Play music, a song, artist, album, playlist or radio.",
            params = listOf(
                ParamSpec("query", "What to play: song, artist, album or playlist.", ParamType.STRING, required = false),
                ParamSpec("app", "Which app to play in, if specified.", ParamType.STRING, required = false),
            ),
        ),
        ToolDefinition(
            id = ToolId("media.pause"),
            title = "Pause media",
            domain = ToolDomain.MEDIA,
            description = "Pause or stop whatever is currently playing.",
        ),

        // ---- APP --------------------------------------------------------
        ToolDefinition(
            id = ToolId("app.open"),
            title = "Open app",
            domain = ToolDomain.APP,
            description = "Open an installed application by name.",
            params = listOf(
                ParamSpec("appName", "The app to open, e.g. Spotify or Maps.", ParamType.STRING),
            ),
        ),

        // ---- DEVICE -----------------------------------------------------
        ToolDefinition(
            id = ToolId("device.flashlight"),
            title = "Flashlight",
            domain = ToolDomain.DEVICE,
            description = "Turn the flashlight or torch on or off.",
            params = listOf(
                ParamSpec("enabled", "True to switch on, false to switch off.", ParamType.BOOLEAN),
            ),
        ),
        ToolDefinition(
            id = ToolId("device.brightness"),
            title = "Brightness",
            domain = ToolDomain.DEVICE,
            description = "Set the screen brightness level, or make it brighter or dimmer.",
            params = listOf(
                ParamSpec("percent", "Target brightness, 0-100.", ParamType.NUMBER, required = false),
                ParamSpec("direction", "One of: up, down. Ignored if percent is given.", ParamType.STRING, required = false),
            ),
        ),
        ToolDefinition(
            id = ToolId("device.volume"),
            title = "Volume",
            domain = ToolDomain.DEVICE,
            description = "Raise, lower, mute or unmute the media and ringer volume.",
            params = listOf(
                ParamSpec("direction", "One of: up, down, mute, unmute.", ParamType.STRING),
            ),
        ),

        // ---- CONNECTIVITY -----------------------------------------------
        ToolDefinition(
            id = ToolId("network.wifi"),
            title = "Wi-Fi",
            domain = ToolDomain.CONNECTIVITY,
            description = "Turn Wi-Fi on or off.",
            params = listOf(ParamSpec("enabled", "True to switch on, false to switch off.", ParamType.BOOLEAN)),
        ),
        ToolDefinition(
            id = ToolId("network.bluetooth"),
            title = "Bluetooth",
            domain = ToolDomain.CONNECTIVITY,
            description = "Turn Bluetooth on or off.",
            params = listOf(ParamSpec("enabled", "True to switch on, false to switch off.", ParamType.BOOLEAN)),
        ),
        ToolDefinition(
            id = ToolId("network.airplane"),
            title = "Airplane mode",
            domain = ToolDomain.CONNECTIVITY,
            description = "Turn airplane mode on or off.",
            params = listOf(ParamSpec("enabled", "True to switch on, false to switch off.", ParamType.BOOLEAN)),
        ),
        ToolDefinition(
            id = ToolId("setting.dnd"),
            title = "Do Not Disturb",
            domain = ToolDomain.CONNECTIVITY,
            description = "Turn Do Not Disturb on or off.",
            params = listOf(ParamSpec("enabled", "True to switch on, false to switch off.", ParamType.BOOLEAN)),
        ),

        // ---- NOTIFICATIONS / SCREEN --------------------------------------
        ToolDefinition(
            id = ToolId("notification.read"),
            title = "Read notifications",
            domain = ToolDomain.NOTIFICATIONS,
            description = "Read recent notifications aloud, optionally from one app.",
            params = listOf(
                ParamSpec("app", "Limit to notifications from this app, if named.", ParamType.STRING, required = false),
            ),
        ),
        ToolDefinition(
            id = ToolId("screen.summarize"),
            title = "Summarise screen",
            domain = ToolDomain.NOTIFICATIONS,
            description = "Describe or summarise the app currently shown on screen.",
        ),
    )

    val size: Int get() = ALL.size

    val byId: Map<ToolId, ToolDefinition> = ALL.associateBy { it.id }

    fun require(id: ToolId): ToolDefinition =
        byId[id] ?: error("Tool not in catalog: ${id.value}")

    fun all(): List<ToolDefinition> = ALL

    fun byDomain(domain: ToolDomain): List<ToolDefinition> = ALL.filter { it.domain == domain }

    /**
     * The subset of the catalog relevant to [domains], returned in a stable
     * order so the Phase 3 prompt cache can actually hit.
     *
     * If the classifier produced nothing usable we fall back to an empty set,
     * which tells the caller to send the full schema rather than a guess —
     * a wrong subset costs 85%-accuracy tool selection, an empty one costs
     * nothing.
     */
    fun domainsFor(domains: Set<ToolDomain>): List<ToolDefinition> {
        if (domains.isEmpty()) return emptyList()
        val wanted = domains
        return ALL.filter { it.domain in wanted }
    }
}
