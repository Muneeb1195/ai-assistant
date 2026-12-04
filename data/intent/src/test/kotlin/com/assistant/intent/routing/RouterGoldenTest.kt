package com.assistant.intent.routing

import com.assistant.common.Clock
import com.assistant.intent.IntentResolver
import com.assistant.model.Arg
import com.assistant.model.ResolvedIntent
import com.assistant.model.TimePoint
import com.assistant.model.ToolCall
import com.assistant.model.ToolDomain
import com.google.common.truth.Truth.assertThat
import org.junit.Before
import org.junit.Test
import java.time.LocalDateTime

/**
 * The golden suite for Tier 0.
 *
 * Every line in here is a sentence a real person would say out loud, paired
 * with the tool call it must produce. The value of the file is not the 200
 * assertions — it is that it is *boring*. Adding a phrasing is one line; a
 * regression is a red test with the exact utterance that broke.
 *
 * Two conventions the whole file leans on:
 *
 * - The clock is pinned, so "tomorrow" and "in ten minutes" are deterministic.
 * - Unqualified times resolve to the **soonest future reading**. At 10:00,
 *   "7" means 7pm; once both readings of an hour have passed, it rolls to
 *   tomorrow.
 */
class RouterGoldenTest {

    private lateinit var resolver: IntentResolver

    /** Fixed "now": 2026-10-11 10:00. Chosen so AM readings are still ahead
     *  and PM readings are ahead too, which makes most fixtures unambiguous. */
    private fun clockAt(hour: Int, minute: Int = 0) =
        Clock.fixed(LocalDateTime.of(2026, 10, 11, hour, minute))

    @Before
    fun setUp() {
        resolver = IntentResolver(clock = clockAt(10, 0))
    }

    // ---- harness ---------------------------------------------------------

    private fun action(text: String): ResolvedIntent.Action =
        resolver.resolve(text).let {
            assertThat(it).isInstanceOf(ResolvedIntent.Action::class.java)
            it as ResolvedIntent.Action
        }

    private fun clarify(text: String): ResolvedIntent.Clarify =
        resolver.resolve(text).let {
            assertThat(it).isInstanceOf(ResolvedIntent.Clarify::class.java)
            it as ResolvedIntent.Clarify
        }

    private fun escalate(text: String): ResolvedIntent.Escalate =
        resolver.resolve(text).let {
            assertThat(it).isInstanceOf(ResolvedIntent.Escalate::class.java)
            it as ResolvedIntent.Escalate
        }

    private fun unhandled(text: String): ResolvedIntent.Unhandled =
        resolver.resolve(text).let {
            assertThat(it).isInstanceOf(ResolvedIntent.Unhandled::class.java)
            it as ResolvedIntent.Unhandled
        }

    private fun ResolvedIntent.Clarify.tool(): String = partial.toolId.value

    private fun ResolvedIntent.Action.tool(): String = call.toolId.value

    private fun ResolvedIntent.Action.text(name: String): String =
        (call.args[name] as Arg.Text).value

    private fun ResolvedIntent.Action.time(name: String): TimePoint =
        (call.args[name] as Arg.Time).value

    private fun ResolvedIntent.Action.millis(name: String): Long =
        (call.args[name] as Arg.Duration).millis

    private fun ResolvedIntent.Action.on(): Boolean =
        (call.args["enabled"] as Arg.Bool).enabled

    private fun ResolvedIntent.Action.rule(): String = ruleId

    /** Arg helper for tests that want the raw map. */
    private fun ToolCall.arg(name: String): Arg = args.getValue(name)

    private fun assertNoArg(intent: ResolvedIntent.Action, name: String) {
        assertThat(intent.call.args).doesNotContainKey(name)
    }

    private fun assertTime(point: TimePoint, hour: Int, minute: Int, dayOffset: Int = 0) {
        assertThat(point).isEqualTo(TimePoint(hour, minute, 0, dayOffset))
    }

    /**
     * Runs the whole file at a different "now" to catch rules that only work
     * at one time of day. Used by [test_times_resolve_at_other_clocks].
     */
    private fun resolverAt(hour: Int, minute: Int = 0): IntentResolver =
        IntentResolver(clock = clockAt(hour, minute))

    // =====================================================================
    // alarms
    // =====================================================================

    @Test
    fun `alarm verb with explicit am`() {
        val a = action("set an alarm for 7am")
        assertThat(a.tool()).isEqualTo("time.alarm.set")
        assertThat(a.rule()).isEqualTo("alarm/verb")
        assertTime(a.time("time"), 7, 0, dayOffset = 1)
        assertNoArg(a, "label")
    }

    @Test
    fun `alarm wake up phrase prefers am`() {
        val a = action("wake me up at 6:30 in the morning")
        assertThat(a.rule()).isEqualTo("alarm/wake-up")
        assertTime(a.time("time"), 6, 30, dayOffset = 1)
    }

    @Test
    fun `alarm unqualified hour takes the soonest future reading`() {
        // 10:00 now → 7 is still ahead as 7pm.
        val a = action("set an alarm for 7")
        assertTime(a.time("time"), 19, 0)
    }

    @Test
    fun `alarm unqualified hour rolls to tomorrow once both readings pass`() {
        val a = resolverAt(23, 0).resolve("set an alarm for 7")
        assertThat(a).isInstanceOf(ResolvedIntent.Action::class.java)
        a as ResolvedIntent.Action
        assertTime(a.time("time"), 7, 0, dayOffset = 1)
    }

    @Test
    fun `alarm in the past rolls to tomorrow`() {
        val a = resolverAt(10, 0).resolve("set an alarm for 6am")
        a as ResolvedIntent.Action
        assertTime(a.time("time"), 6, 0, dayOffset = 1)
    }

    @Test
    fun `alarm noun form`() {
        val a = action("alarm at 5pm")
        assertThat(a.rule()).isEqualTo("alarm/noun")
        assertThat(a.tool()).isEqualTo("time.alarm.set")
        assertTime(a.time("time"), 17, 0)
    }

    @Test
    fun `alarm with label`() {
        val a = action("set an alarm for 6am labeled gym")
        assertTime(a.time("time"), 6, 0, dayOffset = 1)
        assertThat(a.text("label")).isEqualTo("gym")
    }

    @Test
    fun `alarm label strips article`() {
        val a = action("set an alarm for 8am for the dentist")
        assertTime(a.time("time"), 8, 0, dayOffset = 1)
        assertThat(a.text("label")).isEqualTo("dentist")
    }

    @Test
    fun `alarm label rejects junk`() {
        val a = action("set an alarm for 8am for tomorrow")
        assertTime(a.time("time"), 8, 0, dayOffset = 1)
        assertNoArg(a, "label")
    }

    @Test
    fun `alarm relative duration becomes a wall clock time`() {
        // 10:00 + 30 minutes = 10:30 today.
        val a = action("set an alarm in 30 minutes")
        assertThat(a.rule()).isEqualTo("alarm/verb")
        assertTime(a.time("time"), 10, 30)
    }

    @Test
    fun `alarm half past seven`() {
        val a = action("wake me up at half past seven")
        assertThat(a.rule()).isEqualTo("alarm/wake-up")
        assertTime(a.time("time"), 7, 30, dayOffset = 1)
    }

    @Test
    fun `alarm quarter to eight`() {
        val a = action("wake me up at quarter to 8")
        assertTime(a.time("time"), 7, 45, dayOffset = 1)
    }

    @Test
    fun `alarm noon`() {
        val a = action("set an alarm for noon")
        assertTime(a.time("time"), 12, 0, dayOffset = 0)
    }

    @Test
    fun `alarm midnight`() {
        val a = action("set an alarm for midnight")
        assertTime(a.time("time"), 0, 0, dayOffset = 1)
    }

    @Test
    fun `alarm compact 24h`() {
        val a = action("set an alarm for 19h45")
        assertTime(a.time("time"), 19, 45)
    }

    @Test
    fun `alarm with no parseable time asks for it`() {
        val c = clarify("set an alarm for later")
        assertThat(c.partial.toolId.value).isEqualTo("time.alarm.set")
        assertThat(c.missing).contains("time")
    }

    // =====================================================================
    // timers
    // =====================================================================

    @Test
    fun `timer verb`() {
        val a = action("set a timer for 10 minutes")
        assertThat(a.tool()).isEqualTo("time.timer.set")
        assertThat(a.rule()).isEqualTo("timer/verb")
        assertThat(a.millis("duration")).isEqualTo(600_000)
        assertNoArg(a, "label")
    }

    @Test
    fun `timer countdown`() {
        val a = action("count down for 90 seconds")
        assertThat(a.rule()).isEqualTo("timer/countdown")
        assertThat(a.millis("duration")).isEqualTo(90_000)
    }

    @Test
    fun `timer noun form`() {
        val a = action("timer for an hour and a half")
        assertThat(a.rule()).isEqualTo("timer/noun")
        assertThat(a.millis("duration")).isEqualTo(5_400_000)
    }

    @Test
    fun `timer half an hour`() {
        val a = action("start a timer for half an hour")
        assertThat(a.millis("duration")).isEqualTo(1_800_000)
    }

    @Test
    fun `timer compound accumulates`() {
        val a = action("set a timer for one hour thirty minutes")
        assertThat(a.millis("duration")).isEqualTo(5_400_000)
    }

    @Test
    fun `timer compact 1h30m`() {
        val a = action("timer for 1h30m")
        assertThat(a.millis("duration")).isEqualTo(5_400_000)
    }

    @Test
    fun `timer with label`() {
        val a = action("set a timer for 5 minutes labeled tea")
        assertThat(a.millis("duration")).isEqualTo(300_000)
        assertThat(a.text("label")).isEqualTo("tea")
    }

    @Test
    fun `timer without duration asks for it`() {
        val c = clarify("set a timer please")
        assertThat(c.partial.toolId.value).isEqualTo("time.timer.set")
        assertThat(c.missing).contains("duration")
    }

    @Test
    fun `timer beats generic open`() {
        val a = action("start a timer for 5 minutes")
        assertThat(a.tool()).isEqualTo("time.timer.set")
    }

    // =====================================================================
    // messages — WhatsApp first, then SMS
    // =====================================================================

    @Test
    fun `whatsapp on whatsapp`() {
        val a = action("message mom on whatsapp that dinner is ready")
        assertThat(a.tool()).isEqualTo("message.whatsapp")
        assertThat(a.rule()).isEqualTo("message/whatsapp-on")
        assertThat(a.text("recipient")).isEqualTo("mom")
        assertThat(a.text("body")).isEqualTo("dinner is ready")
    }

    @Test
    fun `whatsapp send a whatsapp to`() {
        val a = action("send a whatsapp to dad that im on my way")
        assertThat(a.tool()).isEqualTo("message.whatsapp")
        assertThat(a.rule()).isEqualTo("message/whatsapp-send")
        assertThat(a.text("recipient")).isEqualTo("dad")
        assertThat(a.text("body")).isEqualTo("im on my way")
    }

    @Test
    fun `whatsapp direct`() {
        val a = action("whatsapp sarah saying see you at 8")
        assertThat(a.tool()).isEqualTo("message.whatsapp")
        assertThat(a.rule()).isEqualTo("message/whatsapp-direct")
        assertThat(a.text("recipient")).isEqualTo("sarah")
        assertThat(a.text("body")).isEqualTo("see you at 8")
    }

    @Test
    fun `whatsapp indirect send X a whatsapp message`() {
        val a = action("send alex a whatsapp message that i landed")
        assertThat(a.tool()).isEqualTo("message.whatsapp")
        assertThat(a.rule()).isEqualTo("message/whatsapp-indirect")
        assertThat(a.text("recipient")).isEqualTo("alex")
        assertThat(a.text("body")).isEqualTo("i landed")
    }

    @Test
    fun `sms send a text to`() {
        val a = action("send a text to mom that call me back")
        assertThat(a.tool()).isEqualTo("message.sms")
        assertThat(a.rule()).isEqualTo("message/sms-send")
        assertThat(a.text("recipient")).isEqualTo("mom")
        assertThat(a.text("body")).isEqualTo("call me back")
    }

    @Test
    fun `sms text that`() {
        val a = action("text bob that the meeting moved")
        assertThat(a.tool()).isEqualTo("message.sms")
        assertThat(a.rule()).isEqualTo("message/text-that")
        assertThat(a.text("recipient")).isEqualTo("bob")
        assertThat(a.text("body")).isEqualTo("the meeting moved")
    }

    @Test
    fun `sms tell that`() {
        val a = action("tell kate saying im late")
        assertThat(a.tool()).isEqualTo("message.sms")
        assertThat(a.rule()).isEqualTo("message/tell-that")
        assertThat(a.text("recipient")).isEqualTo("kate")
        assertThat(a.text("body")).isEqualTo("im late")
    }

    @Test
    fun `sms text short`() {
        val a = action("text mom ok")
        assertThat(a.tool()).isEqualTo("message.sms")
        assertThat(a.rule()).isEqualTo("message/text-short")
        assertThat(a.text("recipient")).isEqualTo("mom")
        assertThat(a.text("body")).isEqualTo("ok")
    }

    @Test
    fun `bare message falls through to sms`() {
        val a = action("message chris that happy birthday")
        assertThat(a.tool()).isEqualTo("message.sms")
        assertThat(a.rule()).isEqualTo("message/bare-that")
        assertThat(a.text("recipient")).isEqualTo("chris")
        assertThat(a.text("body")).isEqualTo("happy birthday")
    }

    @Test
    fun `recipient with no body asks for the body`() {
        val c = clarify("text mom")
        assertThat(c.partial.toolId.value).isEqualTo("message.sms")
        assertThat(c.missing).contains("body")
        assertThat(c.partial.args["recipient"]).isEqualTo(Arg.Text("mom"))
    }

    @Test
    fun `whatsapp recipient only asks for the body`() {
        val c = clarify("whatsapp mom")
        assertThat(c.partial.toolId.value).isEqualTo("message.whatsapp")
        assertThat(c.missing).contains("body")
        assertThat(c.partial.args["recipient"]).isEqualTo(Arg.Text("mom"))
    }

    @Test
    fun `whatsapp recipient casing is preserved`() {
        val a = action("text Mom That Dinner Is Ready")
        assertThat(a.text("recipient")).isEqualTo("Mom")
        assertThat(a.text("body")).isEqualTo("Dinner Is Ready")
    }

    // =====================================================================
    // calls
    // =====================================================================

    @Test
    fun `call give a call`() {
        val a = action("give mom a call")
        assertThat(a.tool()).isEqualTo("call.dial")
        assertThat(a.rule()).isEqualTo("call/give")
        assertThat(a.text("recipient")).isEqualTo("mom")
    }

    @Test
    fun `call make a phone call to`() {
        val a = action("make a phone call to the dentist")
        assertThat(a.tool()).isEqualTo("call.dial")
        assertThat(a.rule()).isEqualTo("call/make")
        assertThat(a.text("recipient")).isEqualTo("the dentist")
    }

    @Test
    fun `call verb`() {
        val a = action("call 911")
        assertThat(a.tool()).isEqualTo("call.dial")
        assertThat(a.rule()).isEqualTo("call/verb")
        assertThat(a.text("recipient")).isEqualTo("911")
    }

    @Test
    fun `dial contacts page`() {
        val a = action("dial Sam")
        assertThat(a.tool()).isEqualTo("call.dial")
        assertThat(a.text("recipient")).isEqualTo("Sam")
    }

    // =====================================================================
    // navigation
    // =====================================================================

    @Test
    fun `nav saved home`() {
        val a = action("navigate to home")
        assertThat(a.tool()).isEqualTo("navigation.start")
        assertThat(a.rule()).isEqualTo("nav/saved")
        assertThat(a.text("destination")).isEqualTo("home")
        assertNoArg(a, "mode")
    }

    @Test
    fun `nav take me to work`() {
        val a = action("take me to work")
        assertThat(a.tool()).isEqualTo("navigation.start")
        assertThat(a.rule()).isEqualTo("nav/saved")
        assertThat(a.text("destination")).isEqualTo("work")
    }

    @Test
    fun `nav take me to the airport`() {
        val a = action("take me to the airport")
        assertThat(a.rule()).isEqualTo("nav/take-me")
        assertThat(a.text("destination")).isEqualTo("the airport")
    }

    @Test
    fun `nav with walking mode`() {
        val a = action("navigate to the station on foot")
        assertThat(a.text("destination")).isEqualTo("the station")
        assertThat(a.text("mode")).isEqualTo("walking")
    }

    @Test
    fun `nav with cycling mode`() {
        val a = action("take me to the lake by bike")
        assertThat(a.text("destination")).isEqualTo("the lake")
        assertThat(a.text("mode")).isEqualTo("cycling")
    }

    @Test
    fun `nav with transit mode`() {
        val a = action("directions to downtown by bus")
        assertThat(a.text("destination")).isEqualTo("downtown")
        assertThat(a.text("mode")).isEqualTo("transit")
    }

    // =====================================================================
    // media
    // =====================================================================

    @Test
    fun `media pause`() {
        val a = action("pause the music")
        assertThat(a.tool()).isEqualTo("media.pause")
        assertThat(a.rule()).isEqualTo("media/pause")
        assertNoArg(a, "query")
    }

    @Test
    fun `media stop playback`() {
        val a = action("stop the playback")
        assertThat(a.tool()).isEqualTo("media.pause")
    }

    @Test
    fun `media resume`() {
        val a = action("resume")
        assertThat(a.tool()).isEqualTo("media.play")
        assertThat(a.rule()).isEqualTo("media/resume")
        assertNoArg(a, "query")
    }

    @Test
    fun `media resume the music`() {
        val a = action("resume the music")
        assertThat(a.tool()).isEqualTo("media.play")
        assertThat(a.rule()).isEqualTo("media/resume")
    }

    @Test
    fun `media play something`() {
        val a = action("play some music")
        assertThat(a.tool()).isEqualTo("media.play")
        assertThat(a.rule()).isEqualTo("media/play-something")
    }

    @Test
    fun `media play a query with an app`() {
        val a = action("play bohemian rhapsody on spotify")
        assertThat(a.tool()).isEqualTo("media.play")
        assertThat(a.rule()).isEqualTo("media/play-verb")
        assertThat(a.text("query")).isEqualTo("bohemian rhapsody")
        assertThat(a.text("app")).isEqualTo("spotify")
    }

    @Test
    fun `media play a query without an app`() {
        val a = action("play the beatles")
        assertThat(a.tool()).isEqualTo("media.play")
        assertThat(a.text("query")).isEqualTo("the beatles")
        assertNoArg(a, "app")
    }

    @Test
    fun `media bare pause is a low confidence guess`() {
        val a = action("pause")
        assertThat(a.tool()).isEqualTo("media.pause")
        assertThat(a.rule()).isEqualTo("media/pause-bare")
        assertThat(a.confidence).isLessThan(0.9f)
    }

    // =====================================================================
    // device — torch, volume, brightness
    // =====================================================================

    @Test
    fun `torch turn on`() {
        val a = action("turn on the flashlight")
        assertThat(a.tool()).isEqualTo("device.flashlight")
        assertThat(a.rule()).isEqualTo("device/torch-turn")
        assertThat(a.on()).isTrue()
    }

    @Test
    fun `torch turn off`() {
        val a = action("turn off the torch")
        assertThat(a.tool()).isEqualTo("device.flashlight")
        assertThat(a.on()).isFalse()
    }

    @Test
    fun `torch noun first`() {
        val a = action("flashlight off")
        assertThat(a.tool()).isEqualTo("device.flashlight")
        assertThat(a.rule()).isEqualTo("device/torch-noun-first")
        assertThat(a.on()).isFalse()
    }

    @Test
    fun `torch enable`() {
        val a = action("enable the torch")
        assertThat(a.tool()).isEqualTo("device.flashlight")
        assertThat(a.rule()).isEqualTo("device/torch-enable")
        assertThat(a.on()).isTrue()
    }

    @Test
    fun `torch bare`() {
        val a = action("flashlight")
        assertThat(a.tool()).isEqualTo("device.flashlight")
        assertThat(a.rule()).isEqualTo("device/torch-bare")
        assertThat(a.on()).isTrue()
        assertThat(a.confidence).isLessThan(0.9f)
    }

    @Test
    fun `volume up`() {
        val a = action("volume up")
        assertThat(a.tool()).isEqualTo("device.volume")
        assertThat(a.text("direction")).isEqualTo("up")
    }

    @Test
    fun `volume turn down`() {
        val a = action("turn the volume down")
        assertThat(a.tool()).isEqualTo("device.volume")
        assertThat(a.text("direction")).isEqualTo("down")
    }

    @Test
    fun `volume the volume noun first`() {
        val a = action("volume up")
        assertThat(a.tool()).isEqualTo("device.volume")
        assertThat(a.text("direction")).isEqualTo("up")
    }

    @Test
    fun `mute`() {
        val a = action("mute")
        assertThat(a.tool()).isEqualTo("device.volume")
        assertThat(a.rule()).isEqualTo("device/mute")
        assertThat(a.text("direction")).isEqualTo("mute")
    }

    @Test
    fun `make it louder`() {
        val a = action("make it louder")
        assertThat(a.tool()).isEqualTo("device.volume")
        assertThat(a.text("direction")).isEqualTo("up")
    }

    @Test
    fun `brightness to 50 percent`() {
        val a = action("set brightness to 50 percent")
        assertThat(a.tool()).isEqualTo("device.brightness")
        assertThat(a.rule()).isEqualTo("device/brightness-set")
        assertThat((a.call.arg("percent") as Arg.Num).value).isWithin(0.001).of(50.0)
    }

    @Test
    fun `brightness up`() {
        val a = action("brightness up")
        assertThat(a.tool()).isEqualTo("device.brightness")
        assertThat(a.rule()).isEqualTo("device/brightness-noun-first")
        assertThat(a.text("direction")).isEqualTo("up")
    }

    @Test
    fun `dim the screen`() {
        val a = action("dim the screen")
        assertThat(a.tool()).isEqualTo("device.brightness")
        assertThat(a.rule()).isEqualTo("device/dim-screen")
        assertThat(a.text("direction")).isEqualTo("down")
    }

    // =====================================================================
    // connectivity
    // =====================================================================

    @Test
    fun `turn on wifi`() {
        val a = action("turn on wifi")
        assertThat(a.tool()).isEqualTo("network.wifi")
        assertThat(a.rule()).isEqualTo("network/wifi/turn")
        assertThat(a.on()).isTrue()
    }

    @Test
    fun `turn off wifi`() {
        val a = action("turn off the wifi")
        assertThat(a.tool()).isEqualTo("network.wifi")
        assertThat(a.rule()).isEqualTo("network/wifi/turn")
        assertThat(a.on()).isFalse()
    }

    @Test
    fun `wifi noun first`() {
        val a = action("wifi on")
        assertThat(a.tool()).isEqualTo("network.wifi")
        assertThat(a.rule()).isEqualTo("network/wifi/noun-first")
        assertThat(a.on()).isTrue()
    }

    @Test
    fun `disable bluetooth`() {
        val a = action("disable bluetooth")
        assertThat(a.tool()).isEqualTo("network.bluetooth")
        assertThat(a.rule()).isEqualTo("network/bluetooth/enable")
        assertThat(a.on()).isFalse()
    }

    @Test
    fun `bluetooth on noun first`() {
        val a = action("bluetooth on")
        assertThat(a.tool()).isEqualTo("network.bluetooth")
        assertThat(a.on()).isTrue()
    }

    // =====================================================================
    // verb-noun-polarity word order — the measured gap
    //
    // `turn on wifi` matches `network/wifi/turn` because that pattern wants the
    // polarity IMMEDIATELY after the verb. The equally natural order — verb, noun,
    // polarity — matched nothing, so on the shipped INT4 bundle these two exact
    // phrasings fell through to Tier 1, which answered `enabled=true` (wrong),
    // while `turn off wifi` and `disable wifi` were answered correctly. Tier 0 and
    // Tier 1 failing on exactly the same two word orders is what proved this was a
    // coverage gap and not a quantization problem.
    // =====================================================================

    @Test
    fun `switch wifi off is the device regression`() {
        val a = action("switch wifi off")
        assertThat(a.tool()).isEqualTo("network.wifi")
        assertThat(a.rule()).isEqualTo("network/wifi/noun-last")
        assertThat(a.on()).isFalse()
    }

    @Test
    fun `turn the wifi off is the device regression`() {
        val a = action("turn the wifi off")
        assertThat(a.tool()).isEqualTo("network.wifi")
        assertThat(a.rule()).isEqualTo("network/wifi/noun-last")
        assertThat(a.on()).isFalse()
    }

    @Test
    fun `the article does not change the polarity`() {
        // The regression was specifically about "the" appearing between verb and noun.
        assertThat(action("turn wifi off").on()).isFalse()
        assertThat(action("turn the wifi off").on()).isFalse()
        assertThat(action("turn wifi on").on()).isTrue()
        assertThat(action("turn the wifi on").on()).isTrue()
    }

    @Test
    fun `noun-last polarity is parsed for every toggle tool`() {
        assertThat(action("switch bluetooth off").on()).isFalse()
        assertThat(action("switch bluetooth on").on()).isTrue()
        assertThat(action("put airplane mode off").on()).isFalse()
        assertThat(action("put airplane mode on").on()).isTrue()
        assertThat(action("turn do not disturb off").on()).isFalse()
        assertThat(action("turn do not disturb on").on()).isTrue()
    }

    @Test
    fun `noun-last does not swallow trailing words`() {
        // The `$` anchor must hold, or "turn wifi on the tv" would silently toggle
        // wifi. The right outcome is Escalate — no deterministic rule matched, so the
        // cascade hands it to Tier 1 rather than guessing.
        val e = escalate("turn wifi on the tv please")
        assertThat(e.domains).doesNotContain("CONNECTIVITY")
    }

    @Test
    fun `enable-last word order is also covered`() {
        val a = action("disable wifi off")
        assertThat(a.rule()).isEqualTo("network/wifi/enable-last")
        assertThat(a.on()).isFalse()
    }

    @Test
    fun `turn on airplane mode`() {
        val a = action("turn on airplane mode")
        assertThat(a.tool()).isEqualTo("network.airplane")
        assertThat(a.on()).isTrue()
    }

    @Test
    fun `aeroplane mode off`() {
        val a = action("aeroplane mode off")
        assertThat(a.tool()).isEqualTo("network.airplane")
        assertThat(a.on()).isFalse()
    }

    @Test
    fun `turn on do not disturb`() {
        val a = action("turn on do not disturb")
        assertThat(a.tool()).isEqualTo("setting.dnd")
        assertThat(a.on()).isTrue()
    }

    @Test
    fun `dnd off`() {
        val a = action("dnd off")
        assertThat(a.tool()).isEqualTo("setting.dnd")
        assertThat(a.rule()).isEqualTo("setting/dnd/noun-first")
        assertThat(a.on()).isFalse()
    }

    @Test
    fun `enable dnd`() {
        val a = action("enable dnd")
        assertThat(a.tool()).isEqualTo("setting.dnd")
        assertThat(a.on()).isTrue()
    }

    // ---- setting/dnd/silence ------------------------------------------------
    // "silence my phone" names no setting, so toggleRules cannot reach it: every
    // generated form needs the literal noun. Unmapped, it fell through to Tier 1,
    // which answered `call:network.dial` on device - the wrong tool. The rule
    // below claims it. Each case is mutation-verified: deleting the rule, or
    // flipping onOff(true) to onOff(false), breaks these.

    @Test
    fun `silence my phone is do not disturb on`() {
        val a = action("silence my phone")
        assertThat(a.tool()).isEqualTo("setting.dnd")
        assertThat(a.rule()).isEqualTo("setting/dnd/silence")
        assertThat(a.on()).isTrue()
    }

    @Test
    fun `please silence the phone is do not disturb on`() {
        val a = action("please silence the phone")
        assertThat(a.tool()).isEqualTo("setting.dnd")
        assertThat(a.rule()).isEqualTo("setting/dnd/silence")
        assertThat(a.on()).isTrue()
    }

    /**
     * The rule claims only the affirmative. "unsilence my phone" is a negative
     * polarity on a phrase with no noun, which is exactly the shape that inverts a
     * toggle rule if it is guessed at. It must stay unclaimed so Tier 1, not the
     * router, decides what it means.
     */
    @Test
    fun `unsilence my phone is not claimed by the silence rule`() {
        val e = escalate("unsilence my phone")
        assertThat(e.domains).doesNotContain(ToolDomain.CONNECTIVITY)
    }

    @Test
    fun `the silence rule does not swallow a trailing word`() {
        val e = escalate("silence my phone now")
        assertThat(e.domains).doesNotContain(ToolDomain.CONNECTIVITY)
    }

    // =====================================================================
    // apps
    // =====================================================================

    @Test
    fun `open spotify`() {
        val a = action("open spotify")
        assertThat(a.tool()).isEqualTo("app.open")
        assertThat(a.rule()).isEqualTo("app/open")
        assertThat(a.text("appName")).isEqualTo("spotify")
    }

    @Test
    fun `launch the camera`() {
        val a = action("launch the camera")
        assertThat(a.tool()).isEqualTo("app.open")
        assertThat(a.text("appName")).isEqualTo("camera")
    }

    @Test
    fun `run maps`() {
        val a = action("run google maps")
        assertThat(a.tool()).isEqualTo("app.open")
        assertThat(a.text("appName")).isEqualTo("google maps")
    }

    @Test
    fun `open with no app name asks for it`() {
        val c = clarify("open")
        assertThat(c.partial.toolId.value).isEqualTo("app.open")
        assertThat(c.missing).contains("appName")
    }

    // =====================================================================
    // queries
    // =====================================================================

    @Test
    fun `what is the time`() {
        val a = action("whats the time")
        assertThat(a.tool()).isEqualTo("query.time")
        assertThat(a.rule()).isEqualTo("query/time")
    }

    @Test
    fun `what time is it`() {
        val a = action("what time is it")
        assertThat(a.tool()).isEqualTo("query.time")
        assertThat(a.rule()).isEqualTo("query/time-it")
    }

    @Test
    fun `time in a named place keeps the place`() {
        // Same fault as weather had: without the slot the city name dies
        // here and the executor can only ever answer for home.
        val a = action("what time is it in new york")
        assertThat(a.tool()).isEqualTo("query.time")
        assertThat(a.rule()).isEqualTo("query/time-it")
        assertThat(a.text("place")).isEqualTo("new york")
    }

    @Test
    fun `day in a named place keeps the place`() {
        val a = action("what day is it in tokyo")
        assertThat(a.tool()).isEqualTo("query.date")
        assertThat(a.rule()).isEqualTo("query/day")
        assertThat(a.text("place")).isEqualTo("tokyo")
    }

    @Test
    fun `calculate a sum`() {
        val a = action("calculate 12 times 8")
        assertThat(a.tool()).isEqualTo("query.calculate")
        assertThat(a.rule()).isEqualTo("query/calculate")
        assertThat(a.text("expression")).isEqualTo("12 times 8")
    }

    @Test
    fun `what-is form claims only real sums`() {
        val a = action("what is 10 percent of 200")
        assertThat(a.tool()).isEqualTo("query.calculate")
        assertThat(a.rule()).isEqualTo("query/calculate-what-is")
        assertThat(a.text("expression")).isEqualTo("10 percent of 200")
    }

    @Test
    fun `what-is-the-weather is not eaten by the calculator`() {
        // Decided by priority, not by parsing: query/weather (34) outranks
        // the greedy what-is form (32), so the weather rule wins first.
        val a = action("what is the weather like")
        assertThat(a.tool()).isEqualTo("query.weather")
        assertThat(a.rule()).isEqualTo("query/weather")
    }

    @Test
    fun `a what-is phrase that is not a sum keeps cascading`() {
        // THIS is the escape-hatch test: no higher rule matches, the greedy
        // form matches textually, and only the null return stops a garbage
        // Action. escalate() itself asserts the Escalate type, so reaching
        // this line IS the proof. If the hatch breaks, this throws.
        escalate("what is the meaning of life")
    }

    @Test
    fun `what is the date`() {
        val a = action("whats the date")
        assertThat(a.tool()).isEqualTo("query.date")
        assertThat(a.rule()).isEqualTo("query/date")
    }

    @Test
    fun `what day is it`() {
        val a = action("what day is it")
        assertThat(a.tool()).isEqualTo("query.date")
        assertThat(a.rule()).isEqualTo("query/day")
    }

    @Test
    fun `what day is today`() {
        val a = action("what day is today")
        assertThat(a.tool()).isEqualTo("query.date")
        assertThat(a.rule()).isEqualTo("query/day")
    }

    @Test
    fun `whats my battery level`() {
        val a = action("whats my battery level")
        assertThat(a.tool()).isEqualTo("query.battery")
        assertThat(a.rule()).isEqualTo("query/battery")
    }

    @Test
    fun `bare battery`() {
        val a = action("battery")
        assertThat(a.tool()).isEqualTo("query.battery")
        assertThat(a.rule()).isEqualTo("query/battery-bare")
        assertThat(a.confidence).isLessThan(0.9f)
    }

    @Test
    fun `search for something`() {
        val a = action("search for the nearest pharmacy")
        assertThat(a.tool()).isEqualTo("query.search")
        assertThat(a.rule()).isEqualTo("query/search")
        assertThat(a.text("query")).isEqualTo("the nearest pharmacy")
    }

    @Test
    fun `google something`() {
        val a = action("google who won the match")
        assertThat(a.tool()).isEqualTo("query.search")
        assertThat(a.rule()).isEqualTo("query/search")
        assertThat(a.text("query")).isEqualTo("who won the match")
    }

    @Test
    fun `bare search asks what to search for`() {
        val c = clarify("search")
        assertThat(c.partial.toolId.value).isEqualTo("query.search")
        assertThat(c.missing).contains("query")
    }

    @Test
    fun `what is the weather like`() {
        val a = action("what is the weather like")
        assertThat(a.tool()).isEqualTo("query.weather")
        assertThat(a.rule()).isEqualTo("query/weather")
    }

    @Test
    fun `weather in a named place keeps the place`() {
        // The slot is the whole fix: without it the city name dies here and
        // the executor can only ever answer for home.
        val a = action("what is the weather like in new york")
        assertThat(a.tool()).isEqualTo("query.weather")
        assertThat(a.rule()).isEqualTo("query/weather")
        assertThat(a.text("place")).isEqualTo("new york")
    }

    @Test
    fun `bare weather answers directly for here and now`() {
        // Unlike a bare "search", there is nothing to ask: the answer is
        // always here-and-now, so this is an Action, not a Clarify.
        val a = action("weather")
        assertThat(a.tool()).isEqualTo("query.weather")
        assertThat(a.rule()).isEqualTo("query/weather-bare")
    }

    // =====================================================================
    // notifications / screen
    // =====================================================================

    @Test
    fun `read my notifications`() {
        val a = action("read my notifications")
        assertThat(a.tool()).isEqualTo("notification.read")
        assertThat(a.rule()).isEqualTo("notification/read")
    }

    @Test
    fun `check notifications`() {
        val a = action("check notifications")
        assertThat(a.tool()).isEqualTo("notification.read")
    }

    @Test
    fun `summarize the screen`() {
        val a = action("summarize the screen")
        assertThat(a.tool()).isEqualTo("screen.summarize")
    }

    @Test
    fun `whats on my screen`() {
        val a = action("whats on my screen")
        assertThat(a.tool()).isEqualTo("screen.summarize")
    }

    // =====================================================================
    // fallbacks
    // =====================================================================

    @Test
    fun `blank is unhandled`() {
        val u = unhandled("   ")
        assertThat(u).isInstanceOf(ResolvedIntent.Unhandled::class.java)
    }

    @Test
    fun `empty is unhandled`() {
        unhandled("")
    }

    @Test
    fun `unknown utterance escalates with a domain hint`() {
        val e = escalate("can you help me plan a trip to japan next spring")
        assertThat(e.domains).isNotNull()
    }

    @Test
    fun `weather escalates because no tool owns it`() {
        val e = escalate("whats the weather like tomorrow")
        // No tool owns weather, but the domain hint should at least say QUERY.
        assertThat(e.domains).contains(com.assistant.model.ToolDomain.QUERY)
    }

    @Test
    fun `escalate carries a reason`() {
        val e = escalate("explain quantum computing to me")
        assertThat(e.reason).isNotEmpty()
    }

    // =====================================================================
    // cross-cutting: tier, confidence, ordering
    // =====================================================================

    @Test
    fun `everything deterministic routes at tier ZERO`() {
        listOf(
            "set an alarm for 7am",
            "set a timer for 10 minutes",
            "text mom that dinner is ready",
            "message mom on whatsapp that hi",
            "call mom",
            "take me to work",
            "play some music",
            "pause the music",
            "turn on wifi",
            "open spotify",
            "whats the time",
            "read my notifications",
        ).forEach { phrase ->
            val a = action(phrase)
            assertThat(a.tier).isEqualTo(com.assistant.model.RoutingTier.DETERMINISTIC)
        }
    }

    @Test
    fun `confidence is always in range`() {
        listOf(
            "set an alarm for 7am",
            "pause",
            "battery",
            "open spotify",
        ).forEach { phrase ->
            val a = action(phrase)
            assertThat(a.confidence).isAtLeast(0f)
            assertThat(a.confidence).isAtMost(1f)
        }
    }

    @Test
    fun `punctuation and casing do not change the outcome`() {
        val a = action("Set an Alarm for 7AM!")
        assertThat(a.tool()).isEqualTo("time.alarm.set")
        assertTime(a.time("time"), 7, 0, dayOffset = 1)
    }

    @Test
    fun `extra whitespace is tolerated`() {
        val a = action("  text   mom    that    hi  ")
        assertThat(a.tool()).isEqualTo("message.sms")
        assertThat(a.text("recipient")).isEqualTo("mom")
        assertThat(a.text("body")).isEqualTo("hi")
    }

    @Test
    fun `times resolve consistently at several clocks`() {
        // Spot-check the "soonest future" rule isn't accidentally pinned to 10am.
        val morning = resolverAt(8, 15).resolve("set an alarm for 9")
        morning as ResolvedIntent.Action
        assertTime(morning.time("time"), 9, 0)

        val afternoon = resolverAt(14, 0).resolve("set an alarm for 3")
        afternoon as ResolvedIntent.Action
        assertTime(afternoon.time("time"), 15, 0)
    }

    @Test
    fun `relative timer does not depend on the clock`() {
        // A timer is a duration, so different clocks must give the same value.
        listOf(0, 6, 12, 18, 23).forEach { hour ->
            val a = resolverAt(hour, 30).resolve("set a timer for 10 minutes")
            a as ResolvedIntent.Action
            assertThat(a.millis("duration")).isEqualTo(600_000)
        }
    }
}
