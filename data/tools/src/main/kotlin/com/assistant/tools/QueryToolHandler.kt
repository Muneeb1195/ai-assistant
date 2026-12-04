package com.assistant.tools

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import com.assistant.common.Calculator
import com.assistant.common.Clock
import com.assistant.common.DateMathCalculator
import com.assistant.common.UnitConverter
import com.assistant.model.Arg
import com.assistant.model.ToolCall
import java.time.DayOfWeek
import java.time.Month
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Handles information queries: time, date, date math, calculator, units, random, battery, search, dictionary, weather. */
internal class QueryToolHandler(
    private val context: Context,
    private val clock: Clock,
    private val fetcherProvider: () -> (String) -> String?,
) {
    suspend fun tellTime(call: ToolCall): ToolOutcome {
        val place = call.text("place")
        if (place != null) return tellTimeForPlace(place)
        val now = clock.now()
        return ToolOutcome.Done(call.toolIdValue, speakTime(now.hour, now.minute, null))
    }

    suspend fun tellDate(call: ToolCall): ToolOutcome {
        val place = call.text("place")
        if (place != null) return tellDateForPlace(place)
        val now = clock.now()
        return ToolOutcome.Done(call.toolIdValue, speakDate(now.dayOfWeek, now.month, now.dayOfMonth, null))
    }

    fun dateMath(call: ToolCall): ToolOutcome {
        val expression = call.text("expression")
            ?: return ToolOutcome.Failed("query.datemath", "No date question was given")
        return when (val result = DateMathCalculator.evaluate(expression, clock.now().toLocalDate())) {
            is DateMathCalculator.Result.Answer -> ToolOutcome.Done("query.datemath", result.spoken)
            is DateMathCalculator.Result.Invalid -> ToolOutcome.Failed("query.datemath", "I couldn't calculate that date")
        }
    }

    fun calculate(call: ToolCall): ToolOutcome {
        val expression = call.text("expression")
            ?: return ToolOutcome.Failed("query.calculate", "No sum was given")
        return when (val result = Calculator.evaluate(expression)) {
            is Calculator.Result.Value ->
                ToolOutcome.Done("query.calculate", "It's ${Calculator.speak(result.number)}")
            is Calculator.Result.TextAnswer ->
                ToolOutcome.Done("query.calculate", result.spoken)
            is Calculator.Result.DivideByZero ->
                ToolOutcome.Failed("query.calculate", "That divides by zero, which has no answer")
            is Calculator.Result.Invalid ->
                ToolOutcome.Failed("query.calculate", "I could not work that out")
        }
    }

    fun convertUnits(call: ToolCall): ToolOutcome {
        val expression = call.text("expression")
            ?: return ToolOutcome.Failed("query.convert", "No conversion was given")
        return when (val r = UnitConverter.convert(expression)) {
            is UnitConverter.Result.Converted -> ToolOutcome.Done("query.convert", r.spoken)
            is UnitConverter.Result.Invalid -> ToolOutcome.Failed("query.convert", "I couldn't convert that")
        }
    }

    fun randomQuery(call: ToolCall): ToolOutcome = when (call.text("kind")?.lowercase()) {
        "coin" -> ToolOutcome.Done("query.random", "It's ${if (Random.nextBoolean()) "Heads" else "Tails"}")
        "dice" -> {
            val sides = ((call.args["max"] as? Arg.Num)?.value?.roundToInt() ?: 6).coerceIn(2, 1000)
            ToolOutcome.Done("query.random", "You rolled a ${Random.nextInt(1, sides + 1)}")
        }
        else -> {
            val lo = (call.args["min"] as? Arg.Num)?.value?.roundToInt() ?: 1
            val hi = (call.args["max"] as? Arg.Num)?.value?.roundToInt() ?: 100
            val pick = Random.nextInt(minOf(lo, hi), maxOf(lo, hi) + 1)
            ToolOutcome.Done("query.random", "Your random number is $pick")
        }
    }

    fun tellBattery(call: ToolCall): ToolOutcome {
        val percent = context.getSystemService(BatteryManager::class.java)
            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            ?: -1
        if (percent < 0) return ToolOutcome.Failed(call.toolIdValue, "Battery level isn't available")
        return ToolOutcome.Done(call.toolIdValue, "Battery is at $percent percent")
    }

    fun search(call: ToolCall): ToolOutcome {
        val query = call.text("query")
            ?: return ToolOutcome.Failed("query.search", "No search text was given")
        val intent = Intent(Intent.ACTION_WEB_SEARCH).apply {
            putExtra(SearchManager.QUERY, query)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return ToolOutcome.Delegate("query.search", intent, "Searching Google for $query")
    }

    suspend fun defineWord(call: ToolCall): ToolOutcome {
        val word = call.text("word")?.trim()
            ?: return ToolOutcome.Failed("query.define", "No word was given")
        val body = withContext(Dispatchers.IO) { fetcherProvider()(QuickWebClient.dictionaryUrl(word)) }
            ?: return ToolOutcome.Failed("query.define", "Couldn't reach the dictionary service")
        val def = QuickWebClient.parseDefinition(word, body)
            ?: return ToolOutcome.Failed("query.define", "I couldn't find a definition for $word")
        return ToolOutcome.Done("query.define", def)
    }

    suspend fun weather(call: ToolCall): ToolOutcome {
        val place = call.text("place")
        if (place != null) return weatherForPlace(place)
        if (ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.ACCESS_COARSE_LOCATION,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return ToolOutcome.PermissionRequired(
                "query.weather",
                android.Manifest.permission.ACCESS_COARSE_LOCATION,
                "Allow location access to check local weather",
            )
        }
        val location = withContext(Dispatchers.IO) { lastLocation() }
            ?: return ToolOutcome.Failed("query.weather", "No location fix yet")
        val body = withContext(Dispatchers.IO) {
            fetcherProvider()(WeatherClient.url(location.first, location.second))
        } ?: return ToolOutcome.Failed("query.weather", "The weather service did not answer")
        val report = WeatherClient.parse(body)
            ?: return ToolOutcome.Failed("query.weather", "The weather service answered but reported nothing usable")
        return ToolOutcome.Done("query.weather", WeatherClient.phrase(report))
    }

    private suspend fun weatherForPlace(place: String): ToolOutcome {
        val geo = lookupGeo(place) ?: return ToolOutcome.Failed("query.weather", "I could not find $place")
        val body = withContext(Dispatchers.IO) {
            fetcherProvider()(WeatherClient.url(geo.latitude, geo.longitude))
        } ?: return ToolOutcome.Failed("query.weather", "The weather service did not answer")
        val report = WeatherClient.parse(body)
            ?: return ToolOutcome.Failed("query.weather", "The weather service answered but reported nothing usable")
        return ToolOutcome.Done("query.weather", WeatherClient.phrase(report, geo.displayName))
    }

    private suspend fun tellTimeForPlace(place: String): ToolOutcome {
        val geo = lookupGeo(place) ?: return ToolOutcome.Failed("query.time", "I could not find $place")
        val zone = geo.timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() }
            ?: return ToolOutcome.Failed("query.time", "I found ${geo.displayName} but have no clock for it")
        val there = ZonedDateTime.now(zone).toLocalDateTime()
        return ToolOutcome.Done("query.time", speakTime(there.hour, there.minute, geo.displayName))
    }

    private suspend fun tellDateForPlace(place: String): ToolOutcome {
        val geo = lookupGeo(place) ?: return ToolOutcome.Failed("query.date", "I could not find $place")
        val zone = geo.timezone?.let { runCatching { ZoneId.of(it) }.getOrNull() }
            ?: return ToolOutcome.Failed("query.date", "I found ${geo.displayName} but have no clock for it")
        val there = ZonedDateTime.now(zone).toLocalDateTime()
        return ToolOutcome.Done("query.date", speakDate(there.dayOfWeek, there.month, there.dayOfMonth, geo.displayName))
    }

    private suspend fun lookupGeo(place: String) =
        withContext(Dispatchers.IO) { fetcherProvider()(WeatherClient.geoUrl(place)) }
            ?.let(WeatherClient::parseGeo)

    private fun speakTime(hour24: Int, minute: Int, placeName: String?): String {
        val hour12 = if (hour24 % 12 == 0) 12 else hour24 % 12
        val ampm = if (hour24 < 12) "AM" else "PM"
        val base = if (minute == 0) "It's $hour12 $ampm" else "It's $hour12:%02d $ampm".format(minute)
        return if (placeName == null) base else "$base in $placeName"
    }

    private fun speakDate(dayOfWeek: DayOfWeek, month: Month, dayOfMonth: Int, placeName: String?): String {
        val day = dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault())
        val monthName = month.getDisplayName(TextStyle.FULL, Locale.getDefault())
        val base = "It's $day, $monthName $dayOfMonth"
        return if (placeName == null) base else "$base in $placeName"
    }

    private fun lastLocation(): Pair<Double, Double>? {
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        val gps = runCatching { manager.getLastKnownLocation(LocationManager.GPS_PROVIDER) }.getOrNull()
        val network = runCatching { manager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull()
        val best = listOfNotNull(gps, network).maxByOrNull { it.time } ?: return null
        return best.latitude to best.longitude
    }
}
