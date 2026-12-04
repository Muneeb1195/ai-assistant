package com.assistant.intent.routing

import com.assistant.common.Calculator
import com.assistant.common.DateMathCalculator
import com.assistant.common.NormalizedText
import com.assistant.common.UnitConverter
import com.assistant.model.Arg
import com.assistant.model.ToolId

// ---- messages --------------------------------------------------------

// WhatsApp first: "message X on whatsapp ..." must not fall through to the
// generic SMS verb and send a real text.
internal fun AssistantRules.messageRules(): List<RoutingRule> = listOf(
    RoutingRule(
        id = "message/whatsapp-on",
        regex = Regex("""^(?:message|text|send)\s+(.+?)\s+on\s+whatsapp\s+(?:that|saying)?\s*(.+)$"""),
        toolId = ToolId("message.whatsapp"),
        priority = 93,
        extract = { n, m -> messageFrom(n, m) },
    ),
    RoutingRule(
        id = "message/whatsapp-send",
        regex = Regex("""^send\s+(?:a\s+)?(?:whatsapp|wa)\s+(?:message\s+)?(?:to\s+)?(.+?)\s+(?:that|saying|to say)\s+(.+)$"""),
        toolId = ToolId("message.whatsapp"),
        priority = 92,
        extract = { n, m -> messageFrom(n, m) },
    ),
    RoutingRule(
        id = "message/whatsapp-direct",
        regex = Regex("""^whatsapp\s+(.+?)\s+(?:that|saying|to say)\s+(.+)$"""),
        toolId = ToolId("message.whatsapp"),
        priority = 91,
        extract = { n, m -> messageFrom(n, m) },
    ),
    RoutingRule(
        id = "message/whatsapp-indirect",
        regex = Regex("""^send\s+(.+?)\s+(?:a\s+)?(?:whatsapp|wa)\s+(?:message\s+)?(?:that|saying)\s+(.+)$"""),
        toolId = ToolId("message.whatsapp"),
        priority = 90,
        extract = { n, m -> messageFrom(n, m) },
    ),

    RoutingRule(
        id = "message/sms-send",
        regex = Regex("""^(?:send|shoot)\s+(?:a\s+)?(?:text|sms|message)\s+to\s+(.+?)\s+(?:that|saying|to say)\s+(.+)$"""),
        toolId = ToolId("message.sms"),
        priority = 85,
        extract = { n, m -> messageFrom(n, m) },
    ),
    RoutingRule(
        id = "message/text-that",
        regex = Regex("""^text\s+(.+?)\s+(?:that|saying|to say)\s+(.+)$"""),
        toolId = ToolId("message.sms"),
        priority = 84,
        extract = { n, m -> messageFrom(n, m) },
    ),
    RoutingRule(
        id = "message/tell-that",
        regex = Regex("""^tell\s+(.+?)\s+(?:that|saying)\s+(.+)$"""),
        toolId = ToolId("message.sms"),
        priority = 83,
        extract = { n, m -> messageFrom(n, m) },
    ),
    RoutingRule(
        id = "message/text-short",
        regex = Regex("""^text\s+(\S+)\s+(.+)$"""),
        toolId = ToolId("message.sms"),
        priority = 81,
        extract = { n, m -> messageFrom(n, m) },
    ),
    // Generic "message X that Y" sits below every WhatsApp variant.
    RoutingRule(
        id = "message/bare-that",
        regex = Regex("""^message\s+(.+?)\s+(?:that|saying|to say)\s+(.+)$"""),
        toolId = ToolId("message.sms"),
        priority = 50,
        extract = { n, m -> messageFrom(n, m) },
    ),

    // Recipient with no body — ask, never guess.
    RoutingRule(
        id = "message/whatsapp-recipient-only",
        regex = Regex("""^(?:send\s+(?:a\s+)?(?:whatsapp|wa)\s+(?:message\s+)?(?:to\s+)?|whatsapp\s+)(\S+)$"""),
        toolId = ToolId("message.whatsapp"),
        priority = 45,
        extract = { n, m -> messageRecipientOnly(n, m) },
    ),
    RoutingRule(
        id = "message/recipient-only",
        regex = Regex("""^(?:text|message)\s+(\S+)$"""),
        toolId = ToolId("message.sms"),
        priority = 44,
        extract = { n, m -> messageRecipientOnly(n, m) },
    ),
)

private fun AssistantRules.messageFrom(n: NormalizedText, m: MatchResult): RuleOutcome {
    val recipient = n.slice(m, 1)
    val body = n.slice(m, 2)
    val missing = listOfNotNull(
        "recipient".takeIf { recipient.isBlank() },
        "body".takeIf { body.isBlank() },
    )
    if (missing.isNotEmpty()) return RuleOutcome.Incomplete(emptyMap(), missing)

    return RuleOutcome.Filled(
        mapOf(
            "recipient" to Arg.Text(recipient),
            "body" to Arg.Text(body),
        ),
        0.93f,
    )
}

private fun AssistantRules.messageRecipientOnly(n: NormalizedText, m: MatchResult): RuleOutcome {
    val recipient = n.slice(m, 1)
    return if (recipient.isBlank()) {
        incomplete(listOf("recipient", "body"))
    } else {
        RuleOutcome.Incomplete(mapOf("recipient" to Arg.Text(recipient)), listOf("body"))
    }
}

// ---- calls -----------------------------------------------------------

internal fun AssistantRules.callRules(): List<RoutingRule> = listOf(
    RoutingRule(
        id = "call/give",
        regex = Regex("""^give\s+(.+?)\s+a\s+(?:call|ring|phone call)$"""),
        toolId = ToolId("call.dial"),
        priority = 78,
        extract = { n, m -> filled("recipient" to Arg.Text(n.slice(m, 1))) },
    ),
    RoutingRule(
        id = "call/make",
        regex = Regex("""^make\s+(?:a\s+)?(?:phone\s+)?call\s+to\s+(.+)$"""),
        toolId = ToolId("call.dial"),
        priority = 76,
        extract = { n, m -> filled("recipient" to Arg.Text(n.slice(m, 1))) },
    ),
    RoutingRule(
        id = "call/verb",
        regex = Regex("""^(?:call|dial|phone|ring)\s+(.+)$"""),
        toolId = ToolId("call.dial"),
        priority = 75,
        extract = { n, m -> filled("recipient" to Arg.Text(n.slice(m, 1))) },
    ),
)

// ---- navigation ------------------------------------------------------

private val navSuffixes = mapOf(
    "on foot" to "walking", "by walking" to "walking", "by foot" to "walking",
    "on a bike" to "cycling", "by bike" to "cycling", "by cycling" to "cycling",
    "by transit" to "transit", "by bus" to "transit", "by train" to "transit",
)

internal fun AssistantRules.navigationRules(): List<RoutingRule> = listOf(
    RoutingRule(
        id = "nav/saved",
        regex = Regex("""^(?:go\s+to|navigate\s+to|drive\s+to|take\s+me\s+to|take\s+me|head\s+to)\s+(home|work)$"""),
        toolId = ToolId("navigation.start"),
        priority = 74,
        extract = { n, m -> filled("destination" to Arg.Text(n.slice(m, 1))) },
    ),
    RoutingRule(
        id = "nav/take-me",
        regex = Regex("""^take\s+me\s+to\s+(.+)$"""),
        toolId = ToolId("navigation.start"),
        priority = 73,
        extract = { n, m -> navFrom(n, m) },
    ),
    RoutingRule(
        id = "nav/navigate-to",
        regex = Regex("""^(?:navigate|directions?)\s+(?:to|me to|for)\s+(.+)$"""),
        toolId = ToolId("navigation.start"),
        priority = 72,
        extract = { n, m -> navFrom(n, m) },
    ),
    RoutingRule(
        id = "nav/route",
        regex = Regex("""^(?:how\s+do\s+i\s+get\s+to|route\s+to|drive\s+to|walk\s+to)\s+(.+)$"""),
        toolId = ToolId("navigation.start"),
        priority = 71,
        extract = { n, m -> navFrom(n, m) },
    ),
)

private fun AssistantRules.navFrom(n: NormalizedText, m: MatchResult): RuleOutcome {
    var destination = n.slice(m, 1)
    var mode: String? = null
    for ((suffix, value) in navSuffixes) {
        if (destination.endsWith(suffix)) {
            mode = value
            destination = destination.removeSuffix(suffix).trim()
            break
        }
    }
    val args = mutableMapOf<String, Arg>("destination" to Arg.Text(destination))
    mode?.let { args["mode"] = Arg.Text(it) }
    return RuleOutcome.Filled(args, 0.93f)
}

