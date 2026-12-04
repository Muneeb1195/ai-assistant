package com.assistant.llm

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * Regression tests for [FunctionCallParser].
 *
 * The real string below was captured from the Pixel 8 on 2026-10-14 and is the
 * whole reason this file exists: the model emitted a perfect call, LiteRT-LM
 * left `reply.toolCalls` empty because we asked for `automaticToolCalling =
 * false`, and we downgraded the turn to prose. Every "the model cannot call
 * tools" conclusion in the preceding investigation was this bug.
 */
class FunctionCallParserTest {

    /** Verbatim from logcat: `Tier 1 declined: … <start_function_call>call:network.wifi{…}`. */
    private val deviceString =
        "<start_function_call>call:network.wifi{enabled:<escape>true<escape>}<end_function_call>"

    @Test
    fun `parses the exact string the device produced`() {
        val r = FunctionCallParser.parse(deviceString)

        assertThat(r).isNotNull()
        assertThat(r!!.name).isEqualTo("network.wifi")
        assertThat(r.arguments).containsExactly("enabled", true)
        assertThat(r.arguments["enabled"]).isEqualTo(true)
    }

    @Test
    fun `boolean false is not coerced to the string false`() {
        val r = FunctionCallParser.parse(
            "<start_function_call>call:network.wifi{enabled:<escape>false<escape>}<end_function_call>",
        )
        assertThat(r!!.arguments["enabled"]).isEqualTo(false)
    }

    @Test
    fun `parses a multi-argument call`() {
        val r = FunctionCallParser.parse(
            "<start_function_call>call:time.alarm.set{hour:<escape>7<escape>,minute:<escape>30<escape>}<end_function_call>",
        )
        assertThat(r!!.name).isEqualTo("time.alarm.set")
        assertThat(r.arguments).containsExactly("hour", 7L, "minute", 30L)
    }

    @Test
    fun `an escaped value containing a comma stays one argument`() {
        val r = FunctionCallParser.parse(
            "<start_function_call>call:message.sms{text:<escape>hi, bye<escape>}<end_function_call>",
        )
        assertThat(r!!.arguments).containsExactly("text", "hi, bye")
    }

    @Test
    fun `a quoted value containing a comma stays one argument`() {
        val r = FunctionCallParser.parse(
            """<start_function_call>call:message.sms{text:"hi, bye"}<end_function_call>""",
        )
        assertThat(r!!.arguments).containsExactly("text", "hi, bye")
    }

    @Test
    fun `nested object argument survives`() {
        val r = FunctionCallParser.parse(
            "<start_function_call>call:time.reminder.add{when:{hour:6,minute:0},text:<escape>plants<escape>}<end_function_call>",
        )
        assertThat(r!!.arguments["text"]).isEqualTo("plants")
        @Suppress("UNCHECKED_CAST")
        val whenArg = r.arguments["when"] as Map<String, Any?>
        assertThat(whenArg["hour"]).isEqualTo(6L)
    }

    @Test
    fun `prose containing no markers is not a call`() {
        assertThat(FunctionCallParser.parse("Sure, I will turn Wi-Fi on.")).isNull()
    }

    @Test
    fun `unterminated markers are not a call`() {
        assertThat(
            FunctionCallParser.parse("<start_function_call>call:network.wifi{enabled:true}"),
        ).isNull()
    }

    @Test
    fun `missing call prefix is not a call`() {
        assertThat(
            FunctionCallParser.parse("<start_function_call>network.wifi{enabled:true}<end_function_call>"),
        ).isNull()
    }

    @Test
    fun `trailing prose after the call is tolerated`() {
        val r = FunctionCallParser.parse(deviceString + " Hope that helps!")
        assertThat(r!!.name).isEqualTo("network.wifi")
    }

    @Test
    fun `empty argument object yields no arguments and still names the tool`() {
        val r = FunctionCallParser.parse("<start_function_call>call:app.open{}<end_function_call>")
        assertThat(r!!.name).isEqualTo("app.open")
        assertThat(r.arguments).isEmpty()
    }

    @Test
    fun `looksLikeCall only fires on both markers`() {
        assertThat(FunctionCallParser.looksLikeCall(deviceString)).isTrue()
        assertThat(FunctionCallParser.looksLikeCall("<start_function_call>")).isFalse()
        assertThat(FunctionCallParser.looksLikeCall("plain prose")).isFalse()
    }

    @Test
    fun `malformed input never throws`() {
        val nasty = listOf(
            "<start_function_call>call:<end_function_call>",
            "<start_function_call>call:x{enabled:<escape><escape>}<end_function_call>",
            "<start_function_call>call:x{:=}<end_function_call>",
            "<start_function_call>call:x{a:1,<end_function_call>",
            "<start_function_call>call:x{unterminated<end_function_call>",
        )
        for (t in nasty) {
            // Must not throw; may legitimately return null.
            FunctionCallParser.parse(t)
        }
    }
}