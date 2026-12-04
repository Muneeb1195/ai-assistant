package com.assistant.tools

import com.assistant.common.Clock
import com.assistant.model.Arg
import com.assistant.model.ToolCall
import com.assistant.model.ToolId
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDateTime

/**
 * Time and date for a named city come from the geocoder's timezone, never
 * from the device clock. A city the geocoder cannot resolve — or resolves
 * without a timezone — must fail honestly rather than answer device time
 * as if it were local time there.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TimeExecutorTest {

    private val clock: Clock = Clock.fixed(LocalDateTime.of(2026, 10, 12, 14, 30))

    private fun executor() = IntentToolExecutor(
        context = RuntimeEnvironment.getApplication(),
        clock = clock,
    )

    private fun geo(name: String, timezone: String?) =
        """{"results":[{"name":"$name","latitude":40.71427,"longitude":-74.00597,"country":"United States"""" +
            (if (timezone == null) "" else ""","timezone":"$timezone"""") + "}]}"

    @Test
    fun `time in a named place answers in that zone`() = runTest {
        // No location permission is involved — the answer is about there,
        // and only one fetch (the geocode) happens. The reply must name
        // the city so a wrong assumption is heard, not inherited.
        val seen = mutableListOf<String>()
        val ex = executor()
        ex.fetcher = { url -> seen += url; geo("New York", "America/New_York") }
        val outcome = ex.execute(
            ToolCall(ToolId("query.time"), mapOf("place" to Arg.Text("New York"))),
        )
        assertThat(outcome).isInstanceOf(ToolOutcome.Done::class.java)
        val message = (outcome as ToolOutcome.Done).message
        assertThat(message).contains("New York")
        assertThat(message).containsMatch("AM|PM")
        assertThat(seen).hasSize(1)
    }

    @Test
    fun `date in a named place answers in that zone`() = runTest {
        val ex = executor()
        ex.fetcher = { geo("Tokyo", "Asia/Tokyo") }
        val outcome = ex.execute(
            ToolCall(ToolId("query.date"), mapOf("place" to Arg.Text("Tokyo"))),
        )
        assertThat(outcome).isInstanceOf(ToolOutcome.Done::class.java)
        assertThat((outcome as ToolOutcome.Done).message).contains("Tokyo")
    }

    @Test
    fun `an unresolvable place fails instead of answering device time`() = runTest {
        val ex = executor()
        ex.fetcher = { """{"results":[]}""" }
        val outcome = ex.execute(
            ToolCall(ToolId("query.time"), mapOf("place" to Arg.Text("Nowhereshire"))),
        )
        assertThat(outcome).isInstanceOf(ToolOutcome.Failed::class.java)
        assertThat((outcome as ToolOutcome.Failed).reason).contains("could not find")
    }

    @Test
    fun `a place without a timezone fails honestly`() = runTest {
        // Resolved but clockless: claiming device time here would be the
        // same silent fault with a different excuse.
        val ex = executor()
        ex.fetcher = { geo("New York", null) }
        val outcome = ex.execute(
            ToolCall(ToolId("query.time"), mapOf("place" to Arg.Text("New York"))),
        )
        assertThat(outcome).isInstanceOf(ToolOutcome.Failed::class.java)
        assertThat((outcome as ToolOutcome.Failed).reason).contains("no clock")
    }
}
