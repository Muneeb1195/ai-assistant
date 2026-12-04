package com.assistant.llm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Parses Gemma's inline function-call markup out of raw model text.
 *
 * ## Why this exists — a misdiagnosis caught in the act
 *
 * With `automaticToolCalling = false`, LiteRT-LM hands back the model's raw
 * output in `Content.Text` and leaves `reply.toolCalls` **empty**; the library
 * only populates `toolCalls` when it is doing the calling itself. Our code read
 * `reply.toolCalls`, found nothing, and classified every reply as prose:
 *
 * ```
 * ToolResult.Answered("<start_function_call>call:network.wifi{enabled:<escape>true<escape>}<end_function_call>")
 * ```
 *
 * That is a *perfect* tool call — right tool, right argument — thrown away. The
 * symptom was indistinguishable from "the model cannot call tools", and it is
 * why a long bisection campaign exonerated the QAT weights, the AOT compiler,
 * the rank-2 surgery, the embedder and the Tensor G3 itself: every bundle
 * "failed" for this one constant reason. Google's shipped int8 model survived
 * the same code path only because it is robust enough to be re-trained into the
 * assistant's behaviour; our fine-tune emits the marker faithfully and we
 * ignored it.
 *
 * So: read the library's structured field first, and fall back to this parser.
 * A generated tool call must never be silently downgraded to prose.
 *
 * ## Format
 * ```
 * <start_function_call>call:<name>{<key>:<value>,…}<end_function_call>
 * ```
 * Values may be wrapped in the `<escape>` sentinel — note it is the *same* token
 * opening and closing, not a tag pair:
 * ```
 * {enabled:<escape>true<escape>}
 * ```
 */
internal object FunctionCallParser {

    private const val START = "<start_function_call>"
    private const val END = "<end_function_call>"
    private const val ESCAPE = "<escape>"
    private const val CALL_PREFIX = "call:"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** A call name and its already-typed arguments. */
    data class Parsed(val name: String, val arguments: Map<String, Any?>)

    /**
     * @return the first function call in [text], or `null` if [text] is not a
     *   function call. Never throws: malformed markup is a model failure, and a
     *   parser that throws would replace "the model rambled" with a crash.
     */
    fun parse(text: String): Parsed? {
        val start = text.indexOf(START)
        if (start < 0) return null
        val end = text.indexOf(END, start)
        if (end < 0) return null
        return try {
            parseBody(text.substring(start + START.length, end).trim())
        } catch (_: Exception) {
            // A parser that throws would replace "the model rambled" with a crash.
            null
        }
    }

    /** True when [text] carries the function-call markers at all. */
    fun looksLikeCall(text: String): Boolean =
        text.contains(START) && text.contains(END)

    private fun parseBody(body: String): Parsed? {
        if (!body.startsWith(CALL_PREFIX)) return null
        val open = body.indexOf('{')
        if (open < 0) return null
        val name = body.substring(CALL_PREFIX.length, open).trim()
        if (name.isEmpty()) return null
        // Tolerate trailing prose after the closing brace rather than requiring
        // the body to be exactly one call; the brace span is found by scanning.
        val close = matchingBrace(body, open) ?: return null
        return Parsed(name, parseArguments(body.substring(open + 1, close)))
    }

    /** Index of the `}` closing the `{` at [open], or null if unbalanced. */
    private fun matchingBrace(s: String, open: Int): Int? {
        var depth = 0
        var i = open
        while (i < s.length) {
            when (s[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return null
    }

    private fun parseArguments(s: String): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for (part in splitTopLevel(s)) {
            val colon = part.indexOf(':')
            if (colon <= 0) continue
            val key = part.substring(0, colon).trim()
            if (key.isEmpty()) continue
            out[key] = coerce(part.substring(colon + 1).trim())
        }
        return out
    }

    /**
     * Splits on commas that are not inside braces, brackets, quotes or an
     * `<escape>` run — a model that writes `{text:<escape>a,b<escape>}` is
     * passing one argument, not two.
     */
    private fun splitTopLevel(s: String): List<String> {
        val parts = ArrayList<String>()
        val cur = StringBuilder()
        var depth = 0
        var inQuote = false
        var i = 0
        while (i < s.length) {
            // `<escape>` is a sentinel token; inside one, commas and quotes are
            // literal payload.
            if (s.startsWith(ESCAPE, i)) {
                cur.append(ESCAPE)
                val close = s.indexOf(ESCAPE, i + ESCAPE.length)
                if (close < 0) {
                    // Unterminated sentinel: take the rest verbatim.
                    cur.append(s, i + ESCAPE.length, s.length)
                    i = s.length
                    break
                }
                cur.append(s, i + ESCAPE.length, close)
                i = close + ESCAPE.length
                continue
            }
            when (val c = s[i]) {
                '"' -> {
                    inQuote = !inQuote
                    cur.append(c)
                }
                '\\' -> {
                    // Keep an escaped quote from toggling the quote state.
                    cur.append(c)
                    if (i + 1 < s.length) cur.append(s[i + 1])
                    i++
                }
                '{', '[' -> {
                    depth++
                    cur.append(c)
                }
                '}', ']' -> {
                    depth--
                    cur.append(c)
                }
                ',' -> if (depth == 0 && !inQuote) {
                    parts.add(cur.toString())
                    cur.setLength(0)
                } else {
                    cur.append(c)
                }
                else -> cur.append(c)
            }
            i++
        }
        if (cur.isNotBlank()) parts.add(cur.toString())
        return parts
    }

    /** Turns a raw value token into the most specific type the model meant. */
    private fun coerce(raw: String): Any? {
        var v = raw.trim()
        // `<escape>` is a sentinel, not a tag pair: strip one leading and one
        // trailing occurrence.
        if (v.startsWith(ESCAPE)) v = v.removePrefix(ESCAPE).trim()
        if (v.endsWith(ESCAPE)) v = v.removeSuffix(ESCAPE).trim()
        if (v.isEmpty()) return ""
        return runCatching { fromJson(v) }.getOrElse { v }
    }

    private fun fromJson(v: String): Any? = when (val e = json.parseToJsonElement(v)) {
        is JsonNull -> null
        is JsonPrimitive ->
            if (e.isString) e.content
            else when (e.content) {
                "true" -> true
                "false" -> false
                "null" -> null
                else -> e.content.toLongOrNull() ?: e.content.toDoubleOrNull() ?: e.content
            }
        is JsonObject -> e.toMap()
        is JsonArray -> e.toList()
    }

    private fun JsonObject.toMap(): Map<String, Any?> =
        entries.associate { (k, v) -> k to jsonElementToPlain(v) }

    private fun JsonArray.toList(): List<Any?> = map { jsonElementToPlain(it) }

    private fun jsonElementToPlain(e: kotlinx.serialization.json.JsonElement): Any? =
        when (e) {
            is JsonNull -> null
            is JsonPrimitive ->
                if (e.isString) e.content
                else when (e.content) {
                    "true" -> true
                    "false" -> false
                    else -> e.content.toLongOrNull() ?: e.content.toDoubleOrNull() ?: e.content
                }
            is JsonObject -> e.toMap()
            is JsonArray -> e.toList()
        }
}