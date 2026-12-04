package com.assistant.tools

import org.json.JSONObject

/**
 * Open-Meteo weather, kept pure so it is testable without a device.
 *
 * WHY OPEN-METEO: no API key, no sign-up, no credit card — a plain JSON GET.
 * Its data licence is CC-BY 4.0 (attribution only), so calling it imposes no
 * copyleft on this app. Verified live against the real endpoint.
 *
 * The network itself lives in [IntentToolExecutor]; this file only builds the
 * URL, parses the reply, and phrases the answer. All three are pure.
 */
object WeatherClient {

    /** Current conditions we actually speak. Null fields mean "not reported". */
    data class Report(
        val temperatureCelsius: Double?,
        val condition: String?,
        val windKph: Double?,
    )

    fun url(latitude: Double, longitude: Double): String =
        "https://api.open-meteo.com/v1/forecast" +
            "?latitude=$latitude&longitude=$longitude" +
            "&current=temperature_2m,weather_code,wind_speed_10m" +
            "&timezone=auto"

    /**
     * A named place resolved to coordinates. [displayName] is what the reply
     * speaks, so the user hears which city was assumed — silently answering
     * for the wrong Paris is worse than asking.
     */
    data class Place(
        val latitude: Double,
        val longitude: Double,
        val displayName: String,
        /**
         * IANA zone ("America/New_York") when the geocoder supplied one.
         * Defaulted so every existing caller keeps compiling; the time tools
         * are the first readers.
         */
        val timezone: String? = null,
    )

    /**
     * Open-Meteo geocoding, same keyless terms as the forecast. Takes the
     * first result: for a voice assistant the top hit plus a spoken name
     * beats a disambiguation dialogue.
     */
    fun geoUrl(place: String): String =
        "https://geocoding-api.open-meteo.com/v1/search" +
            "?name=${java.net.URLEncoder.encode(place, "UTF-8")}" +
            "&count=1&language=en&format=json"

    /** First result or null — empty results, missing fields, all honest nulls. */
    fun parseGeo(body: String): Place? {
        val first = runCatching {
            JSONObject(body).optJSONArray("results")?.optJSONObject(0)
        }.getOrNull() ?: return null
        val name = first.optString("name").takeUnless { it.isNullOrBlank() } ?: return null
        val lat = first.optDouble("latitude").takeUnless { it.isNaN() } ?: return null
        val lon = first.optDouble("longitude").takeUnless { it.isNaN() } ?: return null
        val country = first.optString("country").takeUnless { it.isNullOrBlank() }
        val timezone = first.optString("timezone").takeUnless { it.isNullOrBlank() }
        return Place(lat, lon, if (country != null) "$name, $country" else name, timezone)
    }

    /**
     * Parses an Open-Meteo forecast reply. Returns null when the reply has no
     * usable `current` block — the caller then says so honestly instead of
     * inventing weather.
     */
    fun parse(body: String): Report? {
        val current = runCatching { JSONObject(body).optJSONObject("current") }.getOrNull()
            ?: return null
        if (!current.has("temperature_2m") && !current.has("weather_code")) return null
        val temperature = current.optDouble("temperature_2m").takeUnless { it.isNaN() }
        val code = current.optInt("weather_code", -1).takeIf { it >= 0 }
        val wind = current.optDouble("wind_speed_10m").takeUnless { it.isNaN() }
        return Report(
            temperatureCelsius = temperature,
            condition = code?.let(::conditionFor),
            windKph = wind,
        )
    }

    /** One spoken sentence. Never mentions a field the reply did not contain. */
    fun phrase(report: Report, placeName: String? = null): String {
        val parts = mutableListOf<String>()
        report.temperatureCelsius?.let { parts += "%.0f degrees".format(it) }
        report.condition?.let { parts += it }
        report.windKph?.let { parts += "wind %.0f kilometres per hour".format(it) }
        if (parts.isEmpty()) return "The weather service answered but reported nothing usable"
        val opener = if (placeName != null) "In $placeName, it is " else "It is "
        return opener + parts.joinToString(", ")
    }

    /**
     * WMO weather-code to plain words. Ranges follow the WMO table; unknown
     * codes return null so the caller omits the condition rather than guessing.
     */
    internal fun conditionFor(code: Int): String? = when (code) {
        0 -> "clear sky"
        1 -> "mainly clear"
        2 -> "partly cloudy"
        3 -> "overcast"
        45, 48 -> "foggy"
        51, 53, 55 -> "drizzling"
        56, 57 -> "freezing drizzle"
        61, 63, 65 -> "raining"
        66, 67 -> "freezing rain"
        71, 73, 75 -> "snowing"
        77 -> "snow grains"
        80, 81, 82 -> "showers"
        85, 86 -> "snow showers"
        95 -> "thunderstorm"
        96, 99 -> "thunderstorm with hail"
        else -> null
    }
}
