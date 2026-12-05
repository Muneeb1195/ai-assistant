package com.assistant.tools

import java.net.URLEncoder
import java.time.LocalDate
import java.util.Locale

data class WebSnippet(
    val title: String,
    val snippet: String,
    val url: String = "",
)

/**
 * Pure-JVM heuristic deciding when an escalated LLM prompt benefits from live
 * web search grounding (current events, facts, prices, sports, recent releases)
 * vs. pure creative/coding/conversational turns that need no network call.
 */
object WebGroundingDecider {

    private val SKIP_PREFIXES = listOf(
        "hi", "hello", "hey", "thanks", "thank you", "good morning", "good night",
        "write a ", "write me ", "compose ", "draft ", "tell me a joke", "tell a joke",
        "tell me a story", "translate ", "rewrite ", "proofread ", "paraphrase ",
        "fix this ", "debug ", "refactor ", "convert this code",
    )

    private val SEARCH_CUES = Regex(
        """\b(?:latest|news|today|current|currently|now|recent|recently|2025|2026|2027|price|cost|worth|score|scores|match|won|winner|champion|president|prime\s+minister|ceo|release\s+date|released|update|weather\s+forecast|tomorrow|stock|bitcoin|exchange\s+rate|rate\s+of|who\s+is|who\s+was|what\s+is|what\s+are|where\s+is|when\s+did|when\s+was|how\s+many|how\s+much|how\s+old|how\s+tall|capital\s+of|population\s+of|tell\s+me\s+about|search|look\s+up)\b""",
        RegexOption.IGNORE_CASE,
    )

    fun shouldSearch(rawUtterance: String): Boolean {
        val text = rawUtterance.trim().lowercase(Locale.US)
        if (text.length < 4) return false
        if (SKIP_PREFIXES.any { text == it || text.startsWith(it) }) return false
        return SEARCH_CUES.containsMatchIn(text) || text.endsWith("?")
    }
}

/**
 * Keyless live web-search client for grounding on-device LLMs (e.g. 1B Gemma/Qwen)
 * with fresh information so they can summarize current facts instead of relying on
 * an outdated training cutoff.
 */
object WebSearchClient {

    fun duckDuckGoHtmlUrl(query: String): String =
        "https://html.duckduckgo.com/html/?q=${URLEncoder.encode(query.trim(), "UTF-8")}"

    /**
     * Parses DuckDuckGo HTML Lite result blocks (`result__a` titles + `result__snippet` text).
     * Pure JVM, zero external HTML parser dependencies.
     */
    fun parseDuckDuckGoHtml(html: String, maxResults: Int = 4): List<WebSnippet> {
        val titles = TITLE_RE.findAll(html).map { cleanHtml(it.groupValues[1]) }.toList()
        val snippets = SNIPPET_RE.findAll(html).map { cleanHtml(it.groupValues[1]) }.toList()
        val count = minOf(titles.size, snippets.size, maxResults)
        return (0 until count).mapNotNull { i ->
            val t = titles[i]
            val s = snippets[i]
            if (t.isBlank() || s.isBlank()) null else WebSnippet(title = t, snippet = s)
        }
    }

    /**
     * Searches the web for [query] using DuckDuckGo HTML Lite, falling back to
     * [QuickWebClient.instantAnswer] (Wikipedia / DuckDuckGo Instant Answer).
     */
    fun search(
        query: String,
        maxResults: Int = 4,
        fetcher: (String) -> String? = { HttpFetcher.get(it, timeoutMs = 5_000) },
    ): List<WebSnippet> {
        val cleaned = query.trim().trimEnd('?')
        if (cleaned.isEmpty()) return emptyList()

        val html = fetcher(duckDuckGoHtmlUrl(cleaned))
        if (!html.isNullOrBlank()) {
            val parsed = parseDuckDuckGoHtml(html, maxResults)
            if (parsed.isNotEmpty()) return parsed
        }

        val instant = QuickWebClient.instantAnswer(cleaned, fetcher)
        if (!instant.isNullOrBlank()) {
            return listOf(WebSnippet(title = "Summary", snippet = instant))
        }
        return emptyList()
    }

    /**
     * Builds a compact, 1B-model-friendly grounded prompt (~900-1,100 chars max)
     * so small on-device models prefill quickly and summarize accurately.
     */
    fun buildGroundedPrompt(
        question: String,
        snippets: List<WebSnippet>,
        today: LocalDate = LocalDate.now(),
    ): String {
        val contextBlock = buildString {
            snippets.take(4).forEachIndexed { idx, s ->
                val line = "${idx + 1}. ${s.title.take(80)}: ${s.snippet.take(220)}"
                if (length + line.length <= MAX_CONTEXT_CHARS) {
                    appendLine(line)
                }
            }
        }.trim()

        return buildString {
            appendLine("Today's date is $today.")
            appendLine("Answer the user's question concisely in 2-4 sentences using the live web search results below. Do not invent facts not supported by the results.")
            appendLine()
            appendLine("Web search results:")
            appendLine(contextBlock)
            appendLine()
            append("User question: ")
            append(question.trim())
        }
    }

    private fun cleanHtml(raw: String): String = raw
        .replace(TAG_RE, " ")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#x27;", "'")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&nbsp;", " ")
        .replace(MULTI_SPACE_RE, " ")
        .trim()

    private const val MAX_CONTEXT_CHARS = 1050
    private val TITLE_RE = Regex("""<a[^>]*class="result__a"[^>]*>(.*?)</a>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val SNIPPET_RE = Regex("""<(?:a|div)[^>]*class="result__snippet"[^>]*>(.*?)</(?:a|div)>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val TAG_RE = Regex("""<[^>]+>""")
    private val MULTI_SPACE_RE = Regex("""\s+""")
}
