package com.assistant.intent.routing

import com.assistant.common.Calculator
import com.assistant.common.DateMathCalculator
import com.assistant.common.NormalizedText
import com.assistant.common.UnitConverter
import com.assistant.model.Arg
import com.assistant.model.ToolId

// ---- queries ---------------------------------------------------------

internal fun AssistantRules.queryRules(): List<RoutingRule> = listOf(
    RoutingRule(
        id = "query/time",
        regex = Regex("""^(?:what|whats)\s+(?:is\s+)?(?:the\s+)?(?:current\s+)?time(?:\s+in\s+(.+))?$"""),
        toolId = ToolId("query.time"),
        priority = 40,
        extract = { n, m -> placeOrNothing(n, m) },
    ),
    RoutingRule(
        id = "query/time-it",
        regex = Regex("""^what\s+time\s+is\s+it(?:\s+in\s+(.+))?$"""),
        toolId = ToolId("query.time"),
        priority = 39,
        extract = { n, m -> placeOrNothing(n, m) },
    ),
    RoutingRule(
        id = "query/date",
        regex = Regex("""^(?:what|whats)\s+(?:is\s+)?(?:today'?s?\s+)?(?:the\s+)?date(?:\s+in\s+(.+))?$"""),
        toolId = ToolId("query.date"),
        priority = 38,
        extract = { n, m -> placeOrNothing(n, m) },
    ),
    RoutingRule(
        id = "query/day",
        regex = Regex("""^what\s+day\s+is\s+(?:it|today)(?:\s+in\s+(.+))?$"""),
        toolId = ToolId("query.date"),
        priority = 37,
        extract = { n, m -> placeOrNothing(n, m) },
    ),
    RoutingRule(
        id = "query/battery",
        regex = Regex("""^(?:what|whats)\s+(?:is\s+)?(?:my\s+)?battery(?:\s+(?:level|status|life|percentage))?$"""),
        toolId = ToolId("query.battery"),
        priority = 36,
        extract = { _, _ -> noArgs(0.95f) },
    ),
    RoutingRule(
        id = "query/battery-how-much",
        regex = Regex("""^how\s+much\s+battery(?:\s+(?:do\s+i\s+have(?:\s+left)?|is\s+left|remains?))?$"""),
        toolId = ToolId("query.battery"),
        priority = 36,
        extract = { _, _ -> noArgs(0.95f) },
    ),
    RoutingRule(
        id = "query/convert-verb",
        regex = Regex("""^convert\s+(.+)$"""),
        toolId = ToolId("query.convert"),
        priority = 42,
        extract = { n, m -> conversionOrNothing(n, m) },
    ),
    RoutingRule(
        id = "query/random-coin",
        regex = Regex("""^(?:flip|toss)\s+a\s+coin$"""),
        toolId = ToolId("query.random"),
        priority = 41,
        extract = { _, _ -> filled("kind" to Arg.Text("coin")) },
    ),
    RoutingRule(
        id = "query/random-dice",
        regex = Regex("""^roll\s+(?:a\s+)?(?:die|dice|d(\d+))$"""),
        toolId = ToolId("query.random"),
        priority = 41,
        extract = { _, m ->
            val sides = m.groupValues[1].toDoubleOrNull() ?: 6.0
            filled("kind" to Arg.Text("dice"), "max" to Arg.Num(sides))
        },
    ),
    RoutingRule(
        id = "query/random-number",
        regex = Regex("""^(?:(?:pick|give\s+me)\s+a\s+)?random\s+number(?:\s+(?:between|from)\s+(\d+)\s+(?:and|to)\s+(\d+))?$"""),
        toolId = ToolId("query.random"),
        priority = 41,
        extract = { _, m ->
            val min = m.groupValues[1].toDoubleOrNull() ?: 1.0
            val max = m.groupValues[2].toDoubleOrNull() ?: 100.0
            filled("kind" to Arg.Text("number"), "min" to Arg.Num(min), "max" to Arg.Num(max))
        },
    ),
    RoutingRule(
        id = "query/convert-what",
        regex = Regex("""^(?:what(?:'s|s|\s+s|\s+is)?|how\s+much\s+is)\s+(.+)$"""),
        toolId = ToolId("query.convert"),
        priority = 31,
        extract = { n, m -> conversionOrNothing(n, m) },
    ),
    RoutingRule(
        id = "query/convert-bare",
        regex = Regex("""^(.+)$"""),
        toolId = ToolId("query.convert"),
        priority = 8,
        extract = { n, _ ->
            val raw = n.original.trim()
            when (UnitConverter.convert(raw)) {
                is UnitConverter.Result.Converted -> filled("expression" to Arg.Text(raw), confidence = 0.9f)
                is UnitConverter.Result.Invalid -> null
            }
        },
    ),
    RoutingRule(
        id = "query/calculate-bare",
        regex = Regex("""^(.+)$"""),
        toolId = ToolId("query.calculate"),
        priority = 7,
        extract = { n, _ ->
            val raw = n.original.trim()
            val hasOp = raw.any { it in "+-*/×÷%^√!=" } ||
                AssistantRules.MATH_WORD_RE.containsMatchIn(raw)
            if (!hasOp) null
            else when (Calculator.evaluate(raw)) {
                is Calculator.Result.Invalid -> null
                else -> filled("expression" to Arg.Text(raw), confidence = 0.9f)
            }
        },
    ),
    RoutingRule(
        id = "query/weather-natural",
        regex = Regex("""^(?:is\s+it\s+(?:raining|snowing|cold|hot|warm|sunny|cloudy)|how\s+(?:hot|cold|warm)\s+is\s+it|what(?:'s|s|\s+is)\s+the\s+temperature)(?:\s+(?:outside|right\s+now|now|today))?(?:\s+in\s+(.+))?$"""),
        toolId = ToolId("query.weather"),
        priority = 34,
        extract = { n, m -> placeOrNothing(n, m) },
    ),
    RoutingRule(
        id = "query/battery-bare",
        regex = Regex("""^battery(?:\s+(?:level|status|percentage))?$"""),
        toolId = ToolId("query.battery"),
        priority = 11,
        extract = { _, _ -> noArgs(0.85f) },
    ),
    // A sum is claimed only when it parses: anything else returns null
    // and the router moves on, so "what is the weather" can never be
    // eaten by the greedy what-is form below.
    RoutingRule(
        id = "query/calculate",
        regex = Regex("""^(?:calculate|compute|solve)\s+(.+)$"""),
        toolId = ToolId("query.calculate"),
        priority = 33,
        extract = { n, m -> expressionOrNothing(n, m) },
    ),
    RoutingRule(
        id = "query/calculate-what-is",
        regex = Regex("""^(?:what(?:'s|s|\s+s|\s+is)?|how\s+much\s+is)\s+(.+)$"""),
        toolId = ToolId("query.calculate"),
        priority = 32,
        extract = { n, m -> expressionOrNothing(n, m) },
    ),
    RoutingRule(
        id = "query/define",
        regex = Regex("""^(?:define|definition\s+of|meaning\s+of)\s+([a-z][a-z\-]{1,32})$"""),
        toolId = ToolId("query.define"),
        priority = 35,
        extract = { n, m -> filled("word" to Arg.Text(n.slice(m, 1))) },
    ),
    RoutingRule(
        id = "query/define-mean",
        regex = Regex("""^what\s+does\s+([a-z][a-z\-]{1,32})\s+mean$"""),
        toolId = ToolId("query.define"),
        priority = 35,
        extract = { n, m -> filled("word" to Arg.Text(n.slice(m, 1))) },
    ),
    RoutingRule(
        id = "query/date-math",
        regex = Regex("""^(.+)$"""),
        toolId = ToolId("query.datemath"),
        priority = 35,
        extract = { n, _ ->
            val raw = n.original.trim()
            when (com.assistant.common.DateMathCalculator.evaluate(raw, clock.now().toLocalDate())) {
                is com.assistant.common.DateMathCalculator.Result.Answer ->
                    filled("expression" to Arg.Text(raw), confidence = 0.92f)
                is com.assistant.common.DateMathCalculator.Result.Invalid -> null
            }
        },
    ),
    RoutingRule(
        id = "media/youtube",
        regex = Regex("""^(?:search\s+youtube\s+(?:for\s+)?|youtube\s+(?:search\s+)?|play\s+(.+?)\s+on\s+youtube$)(.*)$"""),
        toolId = ToolId("media.youtube"),
        priority = 65,
        extract = { n, m ->
            val q = n.slice(m, 1).ifBlank { n.slice(m, 2) }
            if (q.isBlank()) null else filled("query" to Arg.Text(q))
        },
    ),
    RoutingRule(
        id = "navigation/nearby",
        regex = Regex("""^(?:find|search\s+for|show(?:\s+me)?|where\s+(?:is|are)\s+(?:the\s+)?(?:nearest|closest))\s+(.+?)\s+(?:near\s+me|nearby|around\s+here|close\s+by)$|^(?:nearest|closest)\s+(.+)$"""),
        toolId = ToolId("navigation.nearby"),
        priority = 72,
        extract = { n, m ->
            val q = n.slice(m, 1).ifBlank { n.slice(m, 2) }
            if (q.isBlank()) null else filled("query" to Arg.Text(q))
        },
    ),
    RoutingRule(
        id = "query/search",
        regex = Regex("""^(?:search|google|look\s+up)\s+(?:for\s+)?(.+)$"""),
        toolId = ToolId("query.search"),
        priority = 35,
        extract = { n, m ->
            val query = n.slice(m, 1)
            if (query.isBlank()) incomplete(listOf("query"))
            else RuleOutcome.Filled(mapOf("query" to Arg.Text(query)), 0.9f)
        },
    ),
    // The verb alone means "…something". Ask which, never guess.
    RoutingRule(
        id = "query/search-bare",
        regex = Regex("""^(?:search|google)$"""),
        toolId = ToolId("query.search"),
        priority = 10,
        extract = { _, _ -> incomplete(listOf("query")) },
    ),
    RoutingRule(
        id = "query/weather",
        regex = Regex("""^(?:what|whats)\s+(?:is\s+)?(?:the\s+)?weather(?:\s+like)?(?:\s+(?:outside|today|now|here))?(?:\s+in\s+(.+))?$"""),
        toolId = ToolId("query.weather"),
        priority = 34,
        // A named place is the difference between answering for New York
        // and silently answering for home: without this slot the executor
        // can only ever use the device fix, and the city name dies here.
        extract = { n, m ->
            val place = n.slice(m, 1)
            if (place.isBlank()) noArgs(0.95f)
            else RuleOutcome.Filled(mapOf("place" to Arg.Text(place)), 0.95f)
        },
    ),
    // Bare "weather" names no time or place, but the answer is always
    // "here, now" — there is nothing to ask, unlike a bare "search".
    RoutingRule(
        id = "query/weather-bare",
        regex = Regex("""^weather$"""),
        toolId = ToolId("query.weather"),
        priority = 9,
        extract = { _, _ -> noArgs(0.85f) },
    ),
)

// ---- notifications / screen -------------------------------------------

internal fun AssistantRules.screenRules(): List<RoutingRule> = listOf(
    RoutingRule(
        id = "notification/read",
        regex = Regex("""^(?:read|show|check|any)\s+(?:my\s+|the\s+)?(?:new\s+)?(?:notifications|notifs)$"""),
        toolId = ToolId("notification.read"),
        priority = 35,
        extract = { _, _ -> noArgs(0.95f) },
    ),
    RoutingRule(
        id = "notification/read-any",
        regex = Regex("""^(?:any|what|got)\s+(?:new\s+)?(?:notifications|notifs)$"""),
        toolId = ToolId("notification.read"),
        priority = 34,
        extract = { _, _ -> noArgs(0.95f) },
    ),
    RoutingRule(
        id = "notification/read-what",
        regex = Regex("""^what(?:s|\s+are|\s+is)\s+(?:my\s+|the\s+)?(?:new\s+)?(?:notifications|notifs)$"""),
        toolId = ToolId("notification.read"),
        priority = 33,
        extract = { _, _ -> noArgs(0.95f) },
    ),
    RoutingRule(
        id = "screen/summarize",
        regex = Regex(
            """^(?:what(?:s|\s+is)?\s+on\s+(?:my\s+|the\s+)?screen|""" +
                """summar(?:ise|ize)\s+(?:the\s+|this\s+|my\s+)?screen|""" +
                """describe\s+(?:this|the)\s+screen)$""",
        ),
        toolId = ToolId("screen.summarize"),
        priority = 32,
        extract = { _, _ -> noArgs(0.95f) },
    ),
)

