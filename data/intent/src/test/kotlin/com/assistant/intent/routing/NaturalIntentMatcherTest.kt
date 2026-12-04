package com.assistant.intent.routing

import com.assistant.common.Clock
import com.assistant.intent.IntentResolver
import com.assistant.model.Arg
import com.assistant.model.ResolvedIntent
import com.google.common.truth.Truth.assertThat
import java.time.LocalDateTime
import org.junit.Test

/**
 * Verifies Stage 0B natural rephrasings resolve deterministically at Tier 0
 * while genuine open-ended AI questions still escalate cleanly.
 */
class NaturalIntentMatcherTest {

    private val resolver = IntentResolver(
        clock = Clock.fixed(LocalDateTime.of(2026, 10, 11, 10, 0)),
    )

    @Test
    fun `handles natural rephrasings across everyday assistant tasks`() {
        val cases = listOf(
            "wake me around 7:30 tomorrow morning" to "time.alarm.set",
            "I need an alarm at 6:15" to "time.alarm.set",
            "put a 5 minute countdown on" to "time.timer.set",
            "I need to remember to buy bread at 6pm" to "time.reminder.add",
            "don't let me forget to call Ali" to "time.reminder.add",
            "what reminders do I have" to "time.reminder.list",
            "shut off the wifi" to "network.wifi",
            "kill bluetooth" to "network.bluetooth",
            "turn my flashlight on" to "device.flashlight",
            "make the sound a little lower" to "device.volume",
            "crank up the volume" to "device.volume",
            "make the screen dimmer" to "device.brightness",
            "skip to the next track" to "media.next",
            "go to the previous song" to "media.previous",
            "pause what's playing" to "media.pause",
            "how's the weather looking in Lahore" to "query.weather",
            "how many miles is 15 km" to "query.convert",
            "check my battery" to "query.battery",
            "do you know what time it is in London" to "query.time",
            "can you call my mom" to "call.dial",
            "find directions to the airport" to "navigation.start",
            "search the web for best biryani nearby" to "query.search",
        )

        for ((utterance, expectedTool) in cases) {
            val result = resolver.resolve(utterance)
            assertThat(result).isInstanceOf(ResolvedIntent.Action::class.java)
            assertThat((result as ResolvedIntent.Action).call.toolId.value)
                .isEqualTo(expectedTool)
        }
    }

    @Test
    fun `extracts correct polarity and slots in Stage 0B`() {
        val wifi = resolver.resolve("shut off the wifi") as ResolvedIntent.Action
        assertThat((wifi.call.args["enabled"] as Arg.Bool).enabled).isFalse()

        val weather = resolver.resolve("how's the weather looking in Lahore") as ResolvedIntent.Action
        assertThat((weather.call.args["place"] as Arg.Text).value).isEqualTo("Lahore")
    }

    @Test
    fun `never steals open-ended knowledge questions from AI`() {
        listOf(
            "what is the capital of France",
            "explain quantum computing to me",
            "who wrote Hamlet",
            "why is the sky blue",
            "write a short poem about rain",
            "whats the weather like tomorrow",
        ).forEach { q ->
            assertThat(resolver.resolve(q)).isInstanceOf(ResolvedIntent.Escalate::class.java)
        }
    }
}
