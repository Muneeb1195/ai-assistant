package com.assistant.intent.routing

import com.assistant.common.NormalizedText

/**
 * Strips conversational fillers and politeness wrappers from a [NormalizedText]
 * while keeping exact character index mapping back to the raw original string.
 *
 * Used by [Tier0Router] as a second pass whenever exact normalized matching finds
 * no rule, so `"hey can you please set an alarm for 7am for me"` routes to
 * `alarm/verb` while `"text mom that dinner is ready please"` keeps `"please"`
 * untouched inside the SMS body on the first pass.
 */
object UtterancePreprocessor {

    private val LEADING_FILLERS: List<String> = listOf(
        "hey assistant",
        "ok assistant",
        "okay assistant",
        "could you please",
        "can you please",
        "would you please",
        "will you please",
        "do you mind if you",
        "i would like you to",
        "i want you to",
        "i need you to",
        "go ahead and",
        "could you",
        "can you",
        "would you",
        "will you",
        "please",
        "pls",
        "hey",
        "hello",
        "hi",
        "okay",
        "ok",
        "yo",
        "just",
    )

    private val TRAILING_FILLERS: List<String> = listOf(
        "for me please",
        "please right now",
        "right now please",
        "for me",
        "right now",
        "please",
        "pls",
        "thank you",
        "thanks",
    )

    /**
     * Strips leading/trailing conversational wrappers and returns a trimmed
     * [NormalizedText] view, or null if nothing was stripped.
     */
    fun strip(input: NormalizedText): NormalizedText? {
        var start = 0
        var end = input.text.length

        var changed = true
        while (changed) {
            changed = false
            val slice = input.text.substring(start, end)
            for (prefix in LEADING_FILLERS) {
                val needed = prefix.length + 1
                if (slice.length > needed && slice.startsWith(prefix) && slice[prefix.length] == ' ') {
                    start += needed
                    changed = true
                    break
                }
            }
            if (!changed) {
                // "tell me the time" / "tell me what the weather is" -> strip "tell me "
                // without ever breaking "tell mom that ..."
                val current = input.text.substring(start, end)
                if (current.startsWith("tell me ")) {
                    val rest = current.removePrefix("tell me ")
                    if (rest.startsWith("what") || rest.startsWith("the ") || rest.startsWith("how ")) {
                        start += "tell me ".length
                        changed = true
                    }
                }
            }
        }

        changed = true
        while (changed) {
            changed = false
            val slice = input.text.substring(start, end)
            for (suffix in TRAILING_FILLERS) {
                val needed = suffix.length + 1
                if (slice.length > needed && slice.endsWith(suffix) && slice[slice.length - needed] == ' ') {
                    end -= needed
                    changed = true
                    break
                }
            }
        }

        if (start == 0 && end == input.text.length) return null
        if (start >= end) return null
        return input.subRange(start, end)
    }
}
