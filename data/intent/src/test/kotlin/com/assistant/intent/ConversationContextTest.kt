package com.assistant.intent

import com.assistant.common.Clock
import com.assistant.model.Arg
import com.assistant.model.ResolvedIntent
import com.assistant.model.ToolCall
import com.assistant.model.ToolId
import com.google.common.truth.Truth.assertThat
import java.time.LocalDateTime
import org.junit.Test

class ConversationContextTest {

    private val resolver = IntentResolver(
        clock = Clock.fixed(LocalDateTime.of(2026, 10, 11, 10, 0)),
    )

    @Test
    fun `place switch carries over weather and time tools`() {
        val weather1 = resolver.resolve("what's the weather in Lahore") as ResolvedIntent.Action
        val ctx = ConversationContext.EMPTY.withTurn(weather1.call)

        val weather2 = resolver.resolveWithContext("what about Islamabad?", ctx) as ResolvedIntent.Action
        assertThat(weather2.call.toolId.value).isEqualTo("query.weather")
        assertThat((weather2.call.args["place"] as Arg.Text).value).isEqualTo("Islamabad")
    }

    @Test
    fun `pronoun substitution resolves him-her to last contact`() {
        val sms = resolver.resolve("text Ali Khan that I am on my way") as ResolvedIntent.Action
        val ctx = ConversationContext.EMPTY.withTurn(sms.call)

        val callHim = resolver.resolveWithContext("call him", ctx) as ResolvedIntent.Action
        assertThat(callHim.call.toolId.value).isEqualTo("call.dial")
        assertThat((callHim.call.args["recipient"] as Arg.Text).value).isEqualTo("Ali Khan")
    }

    @Test
    fun `toggle pronoun it reverses last toggle tool`() {
        val torchOn = resolver.resolve("turn on the flashlight") as ResolvedIntent.Action
        val ctx = ConversationContext.EMPTY.withTurn(torchOn.call)

        val off = resolver.resolveWithContext("turn it off", ctx) as ResolvedIntent.Action
        assertThat(off.call.toolId.value).isEqualTo("device.flashlight")
        assertThat((off.call.args["enabled"] as Arg.Bool).enabled).isFalse()
    }

    @Test
    fun `alarm and timer adjustments update time or duration`() {
        val alarm = resolver.resolve("set an alarm for 7am") as ResolvedIntent.Action
        val ctx = ConversationContext.EMPTY.withTurn(alarm.call)

        val adjusted = resolver.resolveWithContext("make it 7:30am instead", ctx) as ResolvedIntent.Action
        assertThat(adjusted.call.toolId.value).isEqualTo("time.alarm.set")
        val tp = (adjusted.call.args["time"] as Arg.Time).value
        assertThat(tp.hour).isEqualTo(7)
        assertThat(tp.minute).isEqualTo(30)
    }

    @Test
    fun `calculator memory chains arithmetic follow-ups`() {
        val calc = resolver.resolve("calculate 45 * 12") as ResolvedIntent.Action
        val ctx = ConversationContext.EMPTY.withTurn(calc.call)

        val chained = resolver.resolveWithContext("divide that by 3", ctx) as ResolvedIntent.Action
        assertThat(chained.call.toolId.value).isEqualTo("query.calculate")
        assertThat((chained.call.args["expression"] as Arg.Text).value).isEqualTo("540 / 3")
    }

    @Test
    fun `natural messaging resolves recipient and clarifies missing body`() {
        val full = resolver.resolve("send a message to Ali saying I'm outside") as ResolvedIntent.Action
        assertThat(full.call.toolId.value).isEqualTo("message.sms")
        assertThat((full.call.args["recipient"] as Arg.Text).value).isEqualTo("Ali")
        assertThat((full.call.args["body"] as Arg.Text).value).isEqualTo("I'm outside")

        val clarify = resolver.resolve("send Ali a message") as ResolvedIntent.Clarify
        assertThat(clarify.partial.toolId.value).isEqualTo("message.sms")
        assertThat(clarify.missing).containsExactly("body")
    }
}
