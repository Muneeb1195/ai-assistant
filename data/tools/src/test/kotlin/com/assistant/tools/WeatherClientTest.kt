package com.assistant.tools

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Tests for [WeatherClient]. Pure JSON in, phrases out — no device needed.
 *
 * Runs under Robolectric (not plain JUnit) because `org.json` lives in the
 * Android framework: on a bare JVM the import throws and `parse` would return
 * null for every reply, failing the two positive tests below.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WeatherClientTest {

    @Test
    fun `a full reply parses and phrases`() {
        val body = """{"current":{"time":"2026-10-15T23:30","temperature_2m":21.5,"weather_code":0,"wind_speed_10m":12.0}}"""
        val report = WeatherClient.parse(body)
        assertThat(report).isNotNull()
        assertThat(WeatherClient.phrase(report!!)).contains("22 degrees")
        assertThat(WeatherClient.phrase(report)).contains("clear sky")
    }

    @Test
    fun `a reply without a current block is not weather`() {
        assertThat(WeatherClient.parse("""{"latitude":31.5}""")).isNull()
    }

    @Test
    fun `a reply with neither temperature nor code is not weather`() {
        assertThat(WeatherClient.parse("""{"current":{"time":"2026-10-15T23:30"}}""")).isNull()
    }

    @Test
    fun `an unknown weather code omits the condition instead of guessing`() {
        val report = WeatherClient.parse("""{"current":{"temperature_2m":18.0,"weather_code":999}}""")
        assertThat(report).isNotNull()
        assertThat(report!!.condition).isNull()
        assertThat(WeatherClient.phrase(report)).contains("18 degrees")
    }

    @Test
    fun `a report with nothing usable says so honestly`() {
        // Unreachable via parse (which requires temp or code), but phrase must
        // still never emit an empty "It is ".
        assertThat(WeatherClient.phrase(WeatherClient.Report(null, null, null)))
            .contains("nothing usable")
    }

    @Test
    fun `the url carries the coordinates and the fields we parse`() {
        val url = WeatherClient.url(31.5, 74.3)
        assertThat(url).contains("latitude=31.5")
        assertThat(url).contains("longitude=74.3")
        assertThat(url).contains("temperature_2m")
        assertThat(url).contains("weather_code")
    }

    @Test
    fun `the geocode url names the city for the geocoder`() {
        val url = WeatherClient.geoUrl("new york")
        assertThat(url).contains("geocoding-api.open-meteo.com")
        assertThat(url).contains("name=new+york")
    }

    @Test
    fun `geocoding takes the first result with its spoken name`() {
        val place = WeatherClient.parseGeo(
            """{"results":[{"name":"New York","latitude":40.71427,"longitude":-74.00597,"country":"United States"}]}""",
        )
        assertThat(place).isNotNull()
        assertThat(place!!.latitude).isWithin(0.001).of(40.71427)
        assertThat(place.displayName).isEqualTo("New York, United States")
    }

    @Test
    fun `geocoding with no results resolves to nothing`() {
        assertThat(WeatherClient.parseGeo("""{"results":[]}""")).isNull()
        assertThat(WeatherClient.parseGeo("""{}""")).isNull()
    }
}
