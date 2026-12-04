package com.assistant.intent.routing

import com.assistant.common.Clock
import com.assistant.intent.FollowUpOutcome
import com.assistant.intent.IntentResolver
import com.assistant.intent.PendingClarification
import com.assistant.model.Arg
import com.assistant.model.ResolvedIntent
import com.google.common.truth.Truth.assertThat
import java.time.LocalDateTime
import org.junit.Test

/**
 * Verifies the Tier 0 upgrades targeting >=90% deterministic coverage:
 * conversational filler stripping, multi-turn slot filling, and expanded tools.
 */
class Tier0UpgradesTest {

    private val clock = Clock.fixed(LocalDateTime.of(2026, 10, 11, 10, 0))
    private val resolver = IntentResolver(clock = clock)

    @Test
    fun `strips conversational fillers while preserving original slots`() {
        val alarm = resolver.resolve("Hey, can you please set an alarm for 7am for me?")
        assertThat(alarm).isInstanceOf(ResolvedIntent.Action::class.java)
        assertThat((alarm as ResolvedIntent.Action).call.toolId.value).isEqualTo("time.alarm.set")

        val wifi = resolver.resolve("Could you turn off wifi please")
        assertThat(wifi).isInstanceOf(ResolvedIntent.Action::class.java)
        val wifiAction = wifi as ResolvedIntent.Action
        assertThat(wifiAction.call.toolId.value).isEqualTo("network.wifi")
        assertThat((wifiAction.call.args["enabled"] as Arg.Bool).enabled).isFalse()

        val sms = resolver.resolve("Hey assistant, text Mom that Dinner IS ready")
        assertThat(sms).isInstanceOf(ResolvedIntent.Action::class.java)
        val smsAction = sms as ResolvedIntent.Action
        assertThat((smsAction.call.args["recipient"] as Arg.Text).value).isEqualTo("Mom")
        assertThat((smsAction.call.args["body"] as Arg.Text).value).isEqualTo("Dinner IS ready")
    }

    @Test
    fun `resolves reminders, calendar, media next-prev, camera, settings, convert, random`() {
        val r1 = resolver.resolve("remind me to buy milk at 6pm") as ResolvedIntent.Action
        assertThat(r1.call.toolId.value).isEqualTo("time.reminder.add")
        assertThat((r1.call.args["text"] as Arg.Text).value).isEqualTo("buy milk")
        assertThat(r1.call.args["time"]).isInstanceOf(Arg.Time::class.java)

        val r2 = resolver.resolve("show my reminders") as ResolvedIntent.Action
        assertThat(r2.call.toolId.value).isEqualTo("time.reminder.list")

        val cal = resolver.resolve("schedule a meeting with Sarah at 3pm") as ResolvedIntent.Action
        assertThat(cal.call.toolId.value).isEqualTo("calendar.add")
        assertThat((cal.call.args["title"] as Arg.Text).value).isEqualTo("with Sarah")

        val next = resolver.resolve("skip this song") as ResolvedIntent.Action
        assertThat(next.call.toolId.value).isEqualTo("media.next")

        val prev = resolver.resolve("previous track") as ResolvedIntent.Action
        assertThat(prev.call.toolId.value).isEqualTo("media.previous")

        val cam = resolver.resolve("take a selfie") as ResolvedIntent.Action
        assertThat(cam.call.toolId.value).isEqualTo("camera.open")
        assertThat((cam.call.args["mode"] as Arg.Text).value).isEqualTo("selfie")

        val set = resolver.resolve("open battery settings") as ResolvedIntent.Action
        assertThat(set.call.toolId.value).isEqualTo("settings.open")
        assertThat((set.call.args["section"] as Arg.Text).value).isEqualTo("battery")

        val conv = resolver.resolve("convert 10 km to miles") as ResolvedIntent.Action
        assertThat(conv.call.toolId.value).isEqualTo("query.convert")

        val pct = resolver.resolve("15% of 240") as ResolvedIntent.Action
        assertThat(pct.call.toolId.value).isEqualTo("query.convert")

        val bareCalc = resolver.resolve("45 * 12") as ResolvedIntent.Action
        assertThat(bareCalc.call.toolId.value).isEqualTo("query.calculate")

        val coin = resolver.resolve("flip a coin") as ResolvedIntent.Action
        assertThat(coin.call.toolId.value).isEqualTo("query.random")
        assertThat((coin.call.args["kind"] as Arg.Text).value).isEqualTo("coin")

        val vol = resolver.resolve("set volume to 65%") as ResolvedIntent.Action
        assertThat(vol.call.toolId.value).isEqualTo("device.volume")
        assertThat((vol.call.args["percent"] as Arg.Num).value).isWithin(0.01).of(65.0)
    }

    @Test
    fun `multi-turn follow-up completes missing slots and handles cancel or topic switch`() {
        val clarify = resolver.resolve("set an alarm") as ResolvedIntent.Clarify
        val pending = PendingClarification(clarify.partial, clarify.missing, clarify.ruleId)

        val filled = resolver.resolveFollowUp(pending, "7:30am")
        assertThat(filled).isInstanceOf(FollowUpOutcome.Resolved::class.java)
        val action = (filled as FollowUpOutcome.Resolved).action
        assertThat(action.call.toolId.value).isEqualTo("time.alarm.set")
        val time = (action.call.args["time"] as Arg.Time).value
        assertThat(time.hour).isEqualTo(7)
        assertThat(time.minute).isEqualTo(30)

        assertThat(resolver.resolveFollowUp(pending, "never mind"))
            .isEqualTo(FollowUpOutcome.Cancelled)

        assertThat(resolver.resolveFollowUp(pending, "turn on the flashlight"))
            .isEqualTo(FollowUpOutcome.NotAFollowUp)
    }

    @Test
    fun `natural phrasings for timer, alarm, battery, weather`() {
        assertThat((resolver.resolve("5 minute timer for pasta") as ResolvedIntent.Action).call.toolId.value)
            .isEqualTo("time.timer.set")
        assertThat((resolver.resolve("set a 6:30am alarm") as ResolvedIntent.Action).call.toolId.value)
            .isEqualTo("time.alarm.set")
        assertThat((resolver.resolve("how much battery do I have left?") as ResolvedIntent.Action).call.toolId.value)
            .isEqualTo("query.battery")
        assertThat((resolver.resolve("is it raining in Seattle") as ResolvedIntent.Action).call.toolId.value)
            .isEqualTo("query.weather")
    }
}
