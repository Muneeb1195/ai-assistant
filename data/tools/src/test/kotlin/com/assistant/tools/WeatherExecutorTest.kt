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
 * The weather tool answers from Open-Meteo or not at all. Without the
 * coarse-location permission there is nothing to forecast *for*, so it must
 * fail honestly before touching the network — never guess from memory.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WeatherExecutorTest {

    private val clock: Clock = Clock.fixed(LocalDateTime.of(2026, 10, 12, 14, 30))

    private fun executor() = IntentToolExecutor(
        context = RuntimeEnvironment.getApplication(),
        clock = clock,
    )

    @Test
    fun `weather without location permission requests location permission`() = runTest {
        // Robolectric grants no runtime permissions, so this is the
        // no-permission path: requests ACCESS_COARSE_LOCATION instead of failing silently.
        val outcome = executor().execute(ToolCall(ToolId("query.weather")))
        assertThat(outcome).isInstanceOf(ToolOutcome.PermissionRequired::class.java)
        val req = outcome as ToolOutcome.PermissionRequired
        assertThat(req.permission).isEqualTo(android.Manifest.permission.ACCESS_COARSE_LOCATION)
        assertThat(req.message).contains("location")
    }

    @Test
    fun `a named place answers for there without any permission`() = runTest {
        // The whole point: the city name must survive to the forecast, and
        // the reply must say which city was assumed. No location permission
        // is involved — the answer is not about here.
        val geo =
            """{"results":[{"name":"New York","latitude":40.71427,"longitude":-74.00597,"country":"United States"}]}"""
        val forecast =
            """{"current":{"temperature_2m":21.5,"weather_code":0,"wind_speed_10m":7.0}}"""
        val seen = mutableListOf<String>()
        val ex = executor()
        ex.fetcher = { url -> seen += url; if (url.contains("geocoding")) geo else forecast }
        val outcome = ex.execute(
            ToolCall(ToolId("query.weather"), mapOf("place" to Arg.Text("New York"))),
        )
        assertThat(outcome).isInstanceOf(ToolOutcome.Done::class.java)
        val message = (outcome as ToolOutcome.Done).message
        assertThat(message).contains("New York")
        assertThat(message).contains("22 degrees")
        assertThat(seen).hasSize(2)
    }

    @Test
    fun `an unresolvable place fails instead of answering for home`() = runTest {
        val ex = executor()
        ex.fetcher = { """{"results":[]}""" }
        val outcome = ex.execute(
            ToolCall(ToolId("query.weather"), mapOf("place" to Arg.Text("Nowhereshire"))),
        )
        assertThat(outcome).isInstanceOf(ToolOutcome.Failed::class.java)
        assertThat((outcome as ToolOutcome.Failed).reason).contains("could not find")
    }
}
