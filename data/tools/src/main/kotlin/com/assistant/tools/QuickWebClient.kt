package com.assistant.tools

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * Keyless HTTP helpers for Tier 0 dictionary definitions and instant web answers
 * (Wikipedia REST summary + DuckDuckGo Instant Answer fallback).
 */
object QuickWebClient {

    fun dictionaryUrl(word: String): String =
        "https://api.dictionaryapi.dev/api/v2/entries/en/${encodePath(word.lowercase(Locale.US))}"

    fun parseDefinition(word: String, body: String): String? = runCatching {
        val arr = JSONArray(body)
        val entry = arr.optJSONObject(0) ?: return null
        val meanings = entry.optJSONArray("meanings") ?: return null
        val firstMeaning = meanings.optJSONObject(0) ?: return null
        val pos = firstMeaning.optString("partOfSpeech").trim()
        val defs = firstMeaning.optJSONArray("definitions") ?: return null
        val def = defs.optJSONObject(0)?.optString("definition")?.trim().orEmpty()
        if (def.isEmpty()) return null
        val displayWord = entry.optString("word").ifBlank { word }
        if (pos.isNotEmpty()) "$displayWord ($pos): $def" else "$displayWord: $def"
    }.getOrNull()

    fun wikipediaSummaryUrl(topic: String): String {
        val normalized = topic.trim().replace(' ', '_')
        return "https://en.wikipedia.org/api/rest_v1/page/summary/${encodePath(normalized)}"
    }

    fun parseWikipediaSummary(body: String): String? = runCatching {
        val obj = JSONObject(body)
        if (obj.optString("type") == "disambiguation") return null
        val extract = obj.optString("extract").trim()
        if (extract.isEmpty()) return null
        trimToTwoSentences(extract)
    }.getOrNull()

    fun duckDuckGoUrl(query: String): String =
        "https://api.duckduckgo.com/?q=${URLEncoder.encode(query, "UTF-8")}&format=json&no_html=1&skip_disambig=1"

    fun parseDuckDuckGo(body: String): String? = runCatching {
        val obj = JSONObject(body)
        val answer = obj.optString("Answer").trim()
        if (answer.isNotEmpty()) return trimToTwoSentences(answer)
        val abs = obj.optString("AbstractText").trim()
        if (abs.isNotEmpty()) return trimToTwoSentences(abs)
        null
    }.getOrNull()

    /**
     * Extracts a clean Wikipedia lookup topic from simple factual questions
     * ("who is Nikola Tesla?" -> "Nikola Tesla", "what is photosynthesis?" -> "photosynthesis").
     */
    fun extractTopic(question: String): String? {
        val cleaned = question.trim().trimEnd('?', '!', '.')
        val m = FACTUAL_Q_RE.matchEntire(cleaned) ?: return null
        val topic = m.groupValues[1]
            .trim()
            .removePrefix("the ")
            .removePrefix("a ")
            .removePrefix("an ")
            .trim()
        return topic.takeIf { it.length in 2..80 }
    }

    fun instantAnswer(
        question: String,
        fetcher: (String) -> String? = ::defaultFetch,
    ): String? {
        val topic = extractTopic(question)
        if (topic != null) {
            val wikiBody = fetcher(wikipediaSummaryUrl(topic))
            if (wikiBody != null) {
                parseWikipediaSummary(wikiBody)?.let { return it }
            }
        }
        val ddgBody = fetcher(duckDuckGoUrl(question.trim().trimEnd('?')))
        return ddgBody?.let(::parseDuckDuckGo)
    }

    private fun defaultFetch(url: String): String? = runCatching {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 4_000
            conn.readTimeout = 4_000
            conn.setRequestProperty("User-Agent", "OfflineAssistant/1.0")
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun trimToTwoSentences(text: String): String {
        val sentences = Regex("""[^.!?]+[.!?]""").findAll(text).map { it.value.trim() }.toList()
        if (sentences.isEmpty()) return text.take(260)
        return sentences.take(2).joinToString(" ")
    }

    private fun encodePath(segment: String): String =
        URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

    private val FACTUAL_Q_RE = Regex(
        """^(?:who\s+(?:is|was|are|were)|what\s+(?:is|was|are|were)|where\s+(?:is|was)|tell\s+me\s+about)\s+(.+)$""",
        RegexOption.IGNORE_CASE,
    )
}
