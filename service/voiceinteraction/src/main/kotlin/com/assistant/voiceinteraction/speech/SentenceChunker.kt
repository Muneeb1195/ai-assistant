package com.assistant.voiceinteraction.speech

/**
 * Buffers streamed AI tokens and emits complete sentences for low-latency
 * sentence-by-sentence TTS playback.
 */
class SentenceChunker(
    private val minChunkChars: Int = 18,
) {
    private val buffer = StringBuilder()

    /** Feeds the next streamed [delta] and returns 0 or more completed sentences. */
    fun push(delta: String): List<String> {
        if (delta.isEmpty()) return emptyList()
        buffer.append(delta)
        val emitted = mutableListOf<String>()

        while (true) {
            val splitAt = findBoundary(buffer)
            if (splitAt < 0) break
            val sentence = buffer.substring(0, splitAt).trim()
            buffer.delete(0, splitAt)
            if (sentence.isNotEmpty()) emitted.add(sentence)
        }
        return emitted
    }

    /** Flushes any remaining buffered text when the stream finishes. */
    fun flush(): String? {
        val remaining = buffer.toString().trim()
        buffer.setLength(0)
        return remaining.takeIf { it.isNotEmpty() }
    }

    private fun findBoundary(sb: StringBuilder): Int {
        if (sb.length < minChunkChars) return -1
        for (i in (minChunkChars - 1) until sb.length) {
            val c = sb[i]
            if (c == '\n') return i + 1
            if ((c == '.' || c == '!' || c == '?')) {
                val next = sb.getOrNull(i + 1)
                if (next != null && next.isWhitespace()) {
                    // Avoid splitting decimal numbers like "3.14" or abbreviations like "U.S."
                    val prev = sb.getOrNull(i - 1)
                    if (c == '.' && prev != null && prev.isDigit()) continue
                    return i + 1
                }
            }
        }
        return -1
    }
}
