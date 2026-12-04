package com.assistant.common

/**
 * A pre-normalised view of the raw utterance that **retains the mapping back
 * to the original**.
 *
 * Two problems this solves:
 *
 * 1. ASR output is noisy — capitalisation, punctuation, filler words. Matching
 *    against that directly would need every regex to tolerate "Please, set an
 *    alarm for 7 a.m.!". Normalising once is what keeps the rules readable.
 *
 * 2. Lower-casing and stripping punctuation destroys information the user
 *    actually cares about. "text mom that dinner IS ready!" must not send as
 *    "dinner is ready". Keeping `map` means an extracted slot can be sliced
 *    straight out of the original string, capitals and punctuation intact.
 */
class NormalizedText internal constructor(
    /** The string exactly as the recogniser produced it. */
    val original: String,
    /** Lower-cased, punctuation-free, single-spaced form used for matching. */
    val text: String,
    private val map: IntArray,
) {
    val length: Int get() = text.length

    fun isBlank(): Boolean = text.isBlank()

    /** Convenience: regex-find against the normalised text. */
    fun find(regex: Regex): MatchResult? = regex.find(text)

    /**
     * Slice a span of the **normalised** text and return the corresponding
     * slice of the original. Safe against out-of-range spans.
     */
    fun original(startNorm: Int, endNorm: Int): String {
        if (startNorm >= endNorm || startNorm < 0 || endNorm > map.size) return ""
        val oStart = map[startNorm]
        val oEnd = map[endNorm - 1] + 1
        return original.substring(oStart, oEnd)
    }

    /**
     * Returns a sub-view of [text] from [startNorm] to [endNorm] whose index
     * mapping still points into [original], so filler stripping never loses
     * original casing or punctuation in extracted slots.
     */
    fun subRange(startNorm: Int, endNorm: Int): NormalizedText {
        val s = startNorm.coerceIn(0, text.length)
        val e = endNorm.coerceIn(s, text.length)
        return NormalizedText(
            original = original,
            text = text.substring(s, e),
            map = map.copyOfRange(s, e),
        )
    }

    companion object {
        fun of(raw: String): NormalizedText {
            val normalized = StringBuilder(raw.length)
            val map = IntArray(raw.length)
            var count = 0
            var separatorPending = false

            for (i in raw.indices) {
                val c = raw[i]
                if (c.isLetterOrDigit()) {
                    if (separatorPending && count > 0) {
                        map[count] = i
                        normalized.append(' ')
                        count++
                    }
                    separatorPending = false
                    map[count] = i
                    normalized.append(c.lowercaseChar())
                    count++
                } else {
                    // Whitespace, punctuation and symbols are all separators.
                    separatorPending = true
                }
            }

            // An inserted space must map forward to the word that follows it,
            // so original() slices never begin on dropped punctuation.
            for (k in 0 until count) {
                if (normalized[k] != ' ') continue
                var j = k + 1
                while (j < count && normalized[j] == ' ') j++
                if (j < count) map[k] = map[j]
            }

            return NormalizedText(raw, normalized.toString(), map.copyOf(count))
        }
    }
}
