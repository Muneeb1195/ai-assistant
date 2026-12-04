package com.assistant.intent.registry

import com.assistant.model.ToolDomain
import com.assistant.model.ToolId

/**
 * The assistant's tool catalog (33 deterministic Tier 0 capabilities).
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
        ToolDefinition(
            id = ToolId("time.reminder.list"),
            title = "Reminders",
            domain = ToolDomain.TIME,
            description = "Show or read saved reminders.",
        ),
        ToolDefinition(
            id = ToolId("calendar.add"),
            title = "Add calendar event",
            domain = ToolDomain.TIME,
            description = "Create a new calendar event with a title and optional time.",
            params = listOf(
                ParamSpec("title", "Title of the event.", ParamType.STRING),
                ParamSpec("time", "Start time for the event, if specified.", ParamType.TIME, required = false),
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
            id = ToolId("query.convert"),
            title = "Unit conversion",
            domain = ToolDomain.QUERY,
            description = "Convert between units (length, weight, temperature, volume, speed, data) or percentages.",
            params = listOf(
                ParamSpec("expression", "Conversion expression, e.g. '10 km to miles' or '15% of 240'.", ParamType.STRING),
            ),
        ),
        ToolDefinition(
            id = ToolId("query.random"),
            title = "Random",
            domain = ToolDomain.QUERY,
            description = "Flip a coin, roll a die, or pick a random number.",
            params = listOf(
                ParamSpec("kind", "One of: coin, dice, number.", ParamType.STRING),
                ParamSpec("min", "Minimum integer for number mode.", ParamType.NUMBER, required = false),
                ParamSpec("max", "Maximum integer for number or dice mode.", ParamType.NUMBER, required = false),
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
        ToolDefinition(
            id = ToolId("query.define"),
            title = "Dictionary",
            domain = ToolDomain.QUERY,
            description = "Look up the English definition of a word.",
            params = listOf(
                ParamSpec("word", "The word to define.", ParamType.STRING),
            ),
        ),
        ToolDefinition(
            id = ToolId("query.datemath"),
            title = "Date math",
            domain = ToolDomain.QUERY,
            description = "Calculate days until a date, date offsets, or days between two dates.",
            params = listOf(
                ParamSpec("expression", "The date math expression.", ParamType.STRING),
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
        ToolDefinition(
            id = ToolId("navigation.nearby"),
            title = "Nearby places",
            domain = ToolDomain.NAVIGATION,
            description = "Find nearby places such as coffee shops, gas stations, or pharmacies.",
            params = listOf(
                ParamSpec("query", "Type of place to search nearby.", ParamType.STRING),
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
        ToolDefinition(
            id = ToolId("media.next"),
            title = "Next track",
            domain = ToolDomain.MEDIA,
            description = "Skip to the next song or track.",
        ),
        ToolDefinition(
            id = ToolId("media.previous"),
            title = "Previous track",
            domain = ToolDomain.MEDIA,
            description = "Go back to the previous song or track.",
        ),
        ToolDefinition(
            id = ToolId("media.youtube"),
            title = "YouTube search",
            domain = ToolDomain.MEDIA,
            description = "Search or play a video on YouTube.",
            params = listOf(
                ParamSpec("query", "What to search or play on YouTube.", ParamType.STRING),
            ),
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
        ToolDefinition(
            id = ToolId("web.open"),
            title = "Open website",
            domain = ToolDomain.APP,
            description = "Open a website URL in the browser.",
            params = listOf(
                ParamSpec("url", "Domain or URL to open, e.g. github.com.", ParamType.STRING),
            ),
        ),
        ToolDefinition(
            id = ToolId("camera.open"),
            title = "Open camera",
            domain = ToolDomain.APP,
            description = "Open the camera to take a photo or selfie.",
            params = listOf(
                ParamSpec("mode", "Optional mode: photo, selfie, video.", ParamType.STRING, required = false),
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
            description = "Raise, lower, mute, unmute, or set media volume percentage.",
            params = listOf(
                ParamSpec("direction", "One of: up, down, mute, unmute.", ParamType.STRING, required = false),
                ParamSpec("percent", "Target volume percentage, 0-100.", ParamType.NUMBER, required = false),
            ),
        ),
        ToolDefinition(
            id = ToolId("settings.open"),
            title = "Open settings",
            domain = ToolDomain.DEVICE,
            description = "Open Android settings or a specific settings section.",
            params = listOf(
                ParamSpec("section", "Optional section: battery, storage, sound, display, apps, security, location.", ParamType.STRING, required = false),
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

    fun domainsFor(domains: Set<ToolDomain>): List<ToolDefinition> {
        if (domains.isEmpty()) return emptyList()
        return ALL.filter { it.domain in domains }
    }

    /** Spoken prompt for a missing slot when clarifying a partial [com.assistant.model.ToolCall]. */
    fun clarificationPrompt(toolId: ToolId, missingSlots: List<String>): String {
        val title = require(toolId).title.lowercase()
        val slots = missingSlots.joinToString(" and ") { slotPhrase(it) }
        return "What $slots for the $title?"
    }

    /** Default quick-reply suggestions for a missing slot. */
    fun slotSuggestions(slot: String?): List<String> = when (slot) {
        "time" -> listOf("7:00 AM", "8:00 AM", "In 30 minutes", "Cancel")
        "duration" -> listOf("5 minutes", "10 minutes", "15 minutes", "Cancel")
        "enabled" -> listOf("On", "Off", "Cancel")
        else -> listOf("Cancel")
    }

    private fun slotPhrase(param: String): String = when (param) {
        "time" -> "time"
        "duration" -> "length of time"
        "label" -> "label"
        "text" -> "reminder text"
        "title" -> "title"
        "recipient" -> "recipient"
        "body" -> "message"
        "destination" -> "destination"
        "appName" -> "app name"
        "query" -> "query"
        "enabled" -> "on or off"
        else -> param
    }
}
