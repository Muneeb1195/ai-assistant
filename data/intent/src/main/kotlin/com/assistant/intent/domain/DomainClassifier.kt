package com.assistant.intent.domain

import com.assistant.model.ToolDomain

/**
 * Keyword classifier that guesses which tool domains an utterance touches.
 *
 * Tier 0's most valuable *secondary* output. When a rule match fails, we do not
 * simply hand the whole utterance upward empty-handed: naming the likely
 * domains is what lets Phase 3 send FunctionGemma a 5-tool schema instead of
 * the full 22-tool one. That single decision is the difference between a 0.3 s
 * and a multi-second time-to-first-token.
 *
 * It is intentionally crude — word counting, no ML. It only needs to narrow the
 * space, and every wrong guess costs a subset that's a little too big, never a
 * missing capability.
 */
class DomainClassifier {

    fun classify(text: String): Set<ToolDomain> {
        val ranked = rank(text).filter { it.second > 0 }
        if (ranked.isEmpty()) return emptySet()
        val best = ranked.first().second
        // Keep everything within a factor of two of the winner. Wrong-by-one
        // domain costs prefill tokens; dropping the right one costs the call.
        return ranked.filter { it.second * 2 >= best }
            .map { it.first }
            .toSet()
    }

    fun rank(text: String): List<Pair<ToolDomain, Int>> {
        val t = text.lowercase()
        val words = WORD_SPLIT.findAll(t).map { it.value }.toSet()
        return ToolDomain.entries
            .map { domain -> domain to (KEYWORDS[domain]?.count { hits(t, words, it) } ?: 0) }
            .sortedByDescending { it.second }
    }

    private fun hits(text: String, words: Set<String>, keyword: String): Boolean =
        if (keyword.contains(' ')) text.contains(keyword) else keyword in words

    private companion object {
        val WORD_SPLIT = Regex("""[a-z0-9']+""")

        /**
         * Weighted by specificity, not equal: "flashlight" points at DEVICE
         * unambiguously, while "turn" points at nothing on its own and is
         * therefore absent. Deliberately no overlap-heavy filler.
         */
        val KEYWORDS: Map<ToolDomain, List<String>> = mapOf(
            ToolDomain.TIME to listOf(
                "alarm", "timer", "wake", "remind", "reminder", "minutes", "minute",
                "seconds", "second", "hours", "hour", "clock", "nap",
            ),
            ToolDomain.MESSAGE to listOf(
                "text", "texts", "sms", "mms", "whatsapp", "message", "send", "tell",
                "reply", "saying", "kik", "telegram", "signal",
            ),
            ToolDomain.CALL to listOf("call", "dial", "phone", "ring", "ringing", "dialer"),
            ToolDomain.NAVIGATION to listOf(
                "navigate", "navigation", "directions", "route", "drive", "map", "maps",
                "eta", "traffic",
            ),
            ToolDomain.MEDIA to listOf(
                "play", "music", "song", "album", "artist", "playlist", "spotify",
                "youtube", "podcast", "pause", "resume", "stop", "volume", "louder",
                "quieter", "radio",
            ),
            ToolDomain.APP to listOf("open", "launch", "start", "run", "app", "application"),
            ToolDomain.DEVICE to listOf(
                "flashlight", "torch", "light", "brightness", "screen", "mute",
                "dim", "dimmer", "darker", "brighter", "bright", "battery", "screenshot",
                "vibrate", "rotation", "dark mode", "night mode",
            ),
            ToolDomain.CONNECTIVITY to listOf(
                "wifi", "bluetooth", "airplane", "aeroplane", "hotspot", "tether",
                "dnd", "do not disturb", "cellular", "mobile data", "vpn", "nfc",
            ),
            ToolDomain.NOTIFICATIONS to listOf(
                "notification", "notifications", "notif", "notifs", "alert", "alerts",
            ),
            ToolDomain.QUERY to listOf(
                "time", "date", "weather", "temperature", "battery", "today", "tomorrow",
                "what time", "what day", "whats the",
            ),
        )
    }
}
