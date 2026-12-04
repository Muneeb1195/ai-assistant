package com.assistant.voiceinteraction.speech

/**
 * Turns reply text into a speakable script.
 *
 * The TTS engine reads exactly what it is given, so Markdown that renders
 * fine on screen is spoken literally: "asterisk asterisk bold". This runs
 * on the audio path only (`SpeechOutput.speak`) — the transcript keeps the
 * original text, because bold renders fine and looks better.
 *
 * Two jobs, in order:
 *
 * 1. **Structure becomes pauses.** A heading or bullet is a line of its own,
 *    so it gets terminal punctuation when it lacks any — the engine pauses
 *    at sentence ends, which is the only pause control that works everywhere
 *    (see below). Blank lines become sentence breaks; single newlines are
 *    soft breaks inside a paragraph and become spaces.
 * 2. **Symbols become words or nothing.** Units expand (`km/h` is spoken
 *    "kilometres per hour"), emoji/links/code fences disappear, and quote
 *    marks go while possessive apostrophes stay.
 *
 * Deliberately NOT here: SSML `<break>` tags. The Google engine honors them
 * on some builds and reads them aloud on others, so they stay out until a
 * listening test on this exact phone blesses them. Punctuation pauses work
 * on every engine, imprecisely but safely.
 */
internal object SpeechFormatter {

    /** Speakable form of [text]; empty when nothing speakable remains. */
    fun spoken(text: String): String {
        if (text.isBlank()) return ""
        var out = text.replace("\r\n", "\n")

        // Fenced code blocks go entirely — code is not speech.
        out = CODE_FENCE.replace(out, " ")
        // Links keep their visible text; bare URLs go.
        out = MD_LINK.replace(out, "$1")
        out = BARE_URL.replace(out, " ")

        val lines = out.split("\n").map { line ->
            var l = line.trim()
            // Headings and bullets become sentences: strip the marker, add a
            // full stop when the line has no terminal punctuation, so the
            // engine pauses after it instead of running into the next line.
            val structured = HEADING.matchEntire(l) ?: BULLET.matchEntire(l)
            if (structured != null) {
                l = structured.groupValues[1].trim()
                if (l.isNotEmpty() && l.last() !in ".!?:;") l += "."
            } else {
                l = BLOCKQUOTE.replaceFirst(l, "")
            }
            l
        }
        out = lines.joinToString(" ")

        // Inline markdown that survives the line pass.
        out = BOLD_ITALIC.replace(out, "")
        out = BACKTICK.replace(out, "")
        // Single stars/underscores only at word edges — snake_case survives.
        out = EDGE_STAR.replace(out, "")
        out = STRIKE.replace(out, "")
        // Quotes go; possessive apostrophes stay (they are inside words).
        out = DOUBLE_QUOTE.replace(out, "")

        // Symbols that must become words, before the catch-alls remove them.
        out = KMH.replace(out, "kilometres per hour")
        // Degree-Celsius first: bare °C must not leave a stray "C" behind.
        out = DEGREE_C.replace(out, " degrees Celsius")
        out = DEGREE.replace(out, " degrees")
        // No group in the pattern (the digit stays via lookbehind), so the
        // replacement carries no $1 — that threw IndexOutOfBounds.
        out = PERCENT_AFTER_DIGIT.replace(out, " percent")
        out = out.replace("&", " and ")
        out = BULLET_GLYPH.replace(out, " ")
        out = ARROW.replace(out, " to ")
        out = TILDE.replace(out, " about ")

        // Emoji and variation selectors: most engines read them as labels.
        out = EMOJI.replace(out, "")

        return WHITESPACE.replace(out, " ").trim()
    }

    private val CODE_FENCE = "```[\\s\\S]*?```".toRegex()
    private val MD_LINK = "\\[([^\\]]+)]\\([^)]+\\)".toRegex()
    private val BARE_URL = "https?://\\S+".toRegex()
    private val HEADING = Regex("^#{1,6}\\s+(.+)$")
    private val BULLET = Regex("^(?:[-*+]|\\d+[.)])\\s+(.+)$")
    private val BLOCKQUOTE = Regex("^(?:>\\s*)+")
    private val BOLD_ITALIC = "\\*\\*|__".toRegex()
    private val BACKTICK = "`+".toRegex()
    private val EDGE_STAR = "(?<=\\s|^)[*_]|[*_](?=\\s|$)".toRegex()
    private val STRIKE = "~~".toRegex()
    private val DOUBLE_QUOTE = "\"".toRegex()
    private val KMH = Regex("km\\s*/\\s*h", RegexOption.IGNORE_CASE)
    private val DEGREE_C = "[°º]\\s*C\\b".toRegex()
    private val DEGREE = "[°º]".toRegex()
    private val PERCENT_AFTER_DIGIT = "(?<=\\d)\\s*%".toRegex()
    private val BULLET_GLYPH = "[•◦▪▫]".toRegex()
    private val ARROW = "[→⇒]".toRegex()
    private val TILDE = "~".toRegex()
    // Misc symbols + every supplementary-plane pair (all emoji) +
    // variation selectors and joiners. Broad on purpose: anything here
    // would otherwise be read aloud as an awkward label.
    // Astral emoji MUST be matched by code point (\x{h...}), never by
    // surrogate halves: HotSpot matches a pair atomically, so half-classes
    // silently never fire (verified empirically — `..` does not match a
    // single emoji on JVM 17). ICU (the device engine) honors the same
    // \x{h...} syntax, so this holds on both engines. A test that only
    // exercises BMP symbols would pass with the broken form, which is why
    // the emoji test below uses a real astral emoji.
    private val EMOJI =
        "[\u2600-\u27BF\uFE0F\u200D\\x{1F000}-\\x{1FAFF}\\x{2190}-\\x{21FF}\\x{2300}-\\x{23FF}]".toRegex()
    private val WHITESPACE = "\\s+".toRegex()
}
