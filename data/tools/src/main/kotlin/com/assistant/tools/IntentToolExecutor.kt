package com.assistant.tools

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.app.admin.DevicePolicyManager
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.provider.AlarmClock
import android.provider.Settings
import android.view.KeyEvent
import com.assistant.common.Calculator
import com.assistant.common.Clock
import com.assistant.model.Arg
import com.assistant.model.TimePoint
import com.assistant.model.ToolCall
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Translates a resolved [ToolCall] into something Android can actually do.
 *
 * Three shapes of tool live here, and knowing which is which is the point:
 *
 *  1. **Delegate.** Alarms, timers, calls, navigation, SMS, WhatsApp. There is no
 *     public API for any of these — Android only offers an *intent to suggest*.
 *     We hand the intent back and let the surface fire it. Sending a WhatsApp
 *     message is simply not possible any other way; see the plan.
 *  2. **Local.** Torch, media pause, clock/battery answers. These we really do.
 *  3. **Not implemented, honestly.** Toggles (bluetooth, airplane, DND,
 *     volume, brightness) open the matching settings panel rather than flipping
 *     the switch, because `Settings.Secure` writes need a system app. Wi-Fi is
 *     the one exception: it flips silently, but only while this app is enrolled
 *     as device owner (see `AssistantDeviceAdminReceiver`); otherwise it opens
 *     its panel like the rest. Until enrolment, pretending is worse than a panel.
 *
 * Everything that touches the PackageManager goes to [Dispatchers.IO] — a
 * "launchable activities" query is measurable on a cold start.
 */
class IntentToolExecutor(
    private val context: Context,
    private val clock: Clock,
) : ToolExecutor {

    private val packageManager: PackageManager get() = context.packageManager

    override suspend fun execute(call: ToolCall): ToolOutcome {
        Timber.d("exec %s %s", call.toolId.value, call.args)
        return try {
            dispatch(call)
        } catch (e: ActivityNotFoundException) {
            ToolOutcome.Failed(call.toolId.value, "Nothing on this phone can do that")
        } catch (e: RuntimeException) {
            Timber.w(e, "tool %s blew up", call.toolId.value)
            ToolOutcome.Failed(call.toolId.value, e.message ?: "Something went wrong")
        }
    }

    private suspend fun dispatch(call: ToolCall): ToolOutcome {
        val id = call.toolIdValue
        return when (id) {
            "time.alarm.set" -> setAlarm(call)
            "time.timer.set" -> setTimer(call)
            "call.dial" -> dial(call)
            "navigation.start" -> navigate(call)
            "message.sms" -> sms(call)
            "message.whatsapp" -> whatsapp(call)
            "app.open" -> openApp(call)
            "media.pause" -> pauseMedia()
            "device.flashlight" -> torch(call)
            "query.time" -> tellTime(call)
            "query.date" -> tellDate(call)
            "query.calculate" -> calculate(call)
            "query.battery" -> tellBattery(call)
            "query.search" -> search(call)
            "network.wifi" -> wifi(call)
            "query.weather" -> weather(call)
            "network.bluetooth",
            "network.airplane",
            "setting.dnd",
            "device.volume",
            "device.brightness",
            "media.play",
            "notification.read",
            "screen.summarize",
            "time.reminder.add",
            -> settingsPanel(id, call)
            else -> ToolOutcome.NotImplemented(id, "No executor for '$id' yet")
        }
    }

    // ---- alarms & timers ------------------------------------------------

    private fun setAlarm(call: ToolCall): ToolOutcome {
        val point = call.timeArg()
            ?: return ToolOutcome.Failed("time.alarm.set", "No time was resolved")
        val label = call.text("label") ?: "Alarm"
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, point.hour)
            putExtra(AlarmClock.EXTRA_MINUTES, point.minute)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            // Skipping the clock UI needs SET_ALARM, a normal permission, so it
            // is granted at install. Without it the Clock app opens instead.
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val whenSaid = "for ${point.friendly()}"
        return ToolOutcome.Delegate("time.alarm.set", intent, "Setting an alarm $whenSaid")
    }

    private fun setTimer(call: ToolCall): ToolOutcome {
        val millis = call.durationArg()
            ?: return ToolOutcome.Failed("time.timer.set", "No duration was resolved")
        val label = call.text("label") ?: "Timer"
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, millis / 1000)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return ToolOutcome.Delegate("time.timer.set", intent, timerMessage(millis))
    }

    // ---- calls, navigation, messaging -----------------------------------

    private fun dial(call: ToolCall): ToolOutcome {
        val recipient = call.text("recipient")
            ?: return ToolOutcome.Failed("call.dial", "No recipient was resolved")
        // ACTION_DIAL, never ACTION_CALL: the user confirms in the phone app, so
        // we need no CALL_PHONE permission and can never dial by accident.
        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(recipient)}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return ToolOutcome.Delegate("call.dial", intent, "Calling $recipient")
    }

    private fun navigate(call: ToolCall): ToolOutcome {
        val destination = call.text("destination")
            ?: return ToolOutcome.Failed("navigation.start", "No destination was resolved")
        val mode = when (call.text("mode")) {
            "walking" -> "w"
            "cycling" -> "b"
            "transit" -> "r"
            else -> null
        }
        val uri = "google.navigation:q=${Uri.encode(destination)}" +
            (mode?.let { "&mode=$it" } ?: "")
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return ToolOutcome.Delegate("navigation.start", intent, "Directions to $destination")
    }

    private fun sms(call: ToolCall): ToolOutcome {
        val recipient = call.text("recipient")
            ?: return ToolOutcome.Failed("message.sms", "No recipient was resolved")
        val body = call.text("body")
            ?: return ToolOutcome.Failed("message.sms", "No message was resolved")
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(recipient)}")).apply {
            putExtra(EXTRA_SMS_BODY, body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return ToolOutcome.Delegate("message.sms", intent, "Texting $recipient")
    }

    private suspend fun whatsapp(call: ToolCall): ToolOutcome {
        val recipient = call.text("recipient")
            ?: return ToolOutcome.Failed("message.whatsapp", "No recipient was resolved")
        val body = call.text("body")
            ?: return ToolOutcome.Failed("message.whatsapp", "No message was resolved")

        val target = firstInstalled(WHATSAPP, WHATSAPP_BUSINESS)
            ?: return ToolOutcome.Failed("message.whatsapp", "WhatsApp isn't installed")

        // Only `phone` + `text` are public on the whatsapp:// scheme. A phone
        // number gives a straight handoff; a name gives a pre-filled picker.
        val query = buildString {
            append("whatsapp://send?")
            if (recipient.isPhoneNumber()) {
                append("phone=${Uri.encode(recipient)}")
                append("&")
            }
            append("text=${Uri.encode(body)}")
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(query)).apply {
            setPackage(target)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return ToolOutcome.Delegate("message.whatsapp", intent, "Opening WhatsApp")
    }

    // ---- apps ------------------------------------------------------------

    private suspend fun openApp(call: ToolCall): ToolOutcome {
        val name = call.text("appName")
            ?: return ToolOutcome.Failed("app.open", "No app was named")
        val match = withContext(Dispatchers.IO) {
            apps().firstOrNull { it.label.equals(name, ignoreCase = true) }
                ?: apps().firstOrNull {
                    it.label.contains(name, ignoreCase = true)
                }?.takeIf { it.label.length <= name.length + 6 }        }
        if (match == null) {
            return ToolOutcome.Failed("app.open", "Couldn't find an app called $name")
        }
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            component = match.component
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return ToolOutcome.Delegate("app.open", intent, "Opening ${match.label}")
    }

    private data class LaunchableApp(val label: String, val component: android.content.ComponentName)

    /**
     * Cached for the process lifetime: the query is slow, and the user's app
     * list cannot change behind a running assistant.
     */
    private val appsCache: List<LaunchableApp> by lazy {
        packageManager
            .queryIntentActivities(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
                0,
            )
            .mapNotNull { resolveInfo ->
                resolveInfo.activityInfo?.let { info ->
                    LaunchableApp(
                        label = info.loadLabel(packageManager).toString(),
                        component = android.content.ComponentName(info.packageName, info.name),
                    )
                }
            }
            .sortedBy { it.label.lowercase() }
    }

    private fun apps(): List<LaunchableApp> = appsCache

    // ---- things we really control ---------------------------------------

    private fun pauseMedia(): ToolOutcome {
        val audio = context.getSystemService(AudioManager::class.java)
            ?: return ToolOutcome.Failed("media.pause", "No audio service")
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
        return ToolOutcome.Done("media.pause", "Paused")
    }

    private val flashCameraId: String? by lazy {
        val manager = context.getSystemService(CameraManager::class.java) ?: return@lazy null
        manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }
    }

    private fun torch(call: ToolCall): ToolOutcome {
        val on = call.boolOr("enabled", true)
        val cameraId = flashCameraId
            ?: return ToolOutcome.Failed("device.flashlight", "This phone has no torch")
        return try {
            context.getSystemService(CameraManager::class.java).setTorchMode(cameraId, on)
            ToolOutcome.Done("device.flashlight", if (on) "Torch on" else "Torch off")
        } catch (e: CameraAccessException) {
            ToolOutcome.Failed("device.flashlight", "Another app is using the camera")
        }
    }

    private suspend fun tellTime(call: ToolCall): ToolOutcome {
        // A named place answers for THERE — same rule as weather: dropping the
        // name and answering for home is the silent fault, so the lookup
        // happens before anything device-local is touched.
        val place = call.text("place")
        if (place != null) return tellTimeForPlace(place)
        val now = clock.now()
        return ToolOutcome.Done(call.toolIdValue, speakTime(now.hour, now.minute, null))
    }

    private suspend fun tellTimeForPlace(place: String): ToolOutcome {
        val geo = withContext(Dispatchers.IO) { fetcher(WeatherClient.geoUrl(place)) }
            ?.let(WeatherClient::parseGeo)
            ?: return ToolOutcome.Failed("query.time", "I could not find $place")
        val zone = geo.timezone?.let { runCatching { java.time.ZoneId.of(it) }.getOrNull() }
            ?: return ToolOutcome.Failed(
                "query.time",
                "I found ${geo.displayName} but have no clock for it",
            )
        val there = java.time.ZonedDateTime.now(zone).toLocalDateTime()
        return ToolOutcome.Done(
            "query.time",
            speakTime(there.hour, there.minute, geo.displayName),
        )
    }

    private fun speakTime(hour24: Int, minute: Int, placeName: String?): String {
        val hour12 = if (hour24 % 12 == 0) 12 else hour24 % 12
        val ampm = if (hour24 < 12) "AM" else "PM"
        val base = if (minute == 0) "It's $hour12 $ampm"
            else "It's $hour12:%02d $ampm".format(minute)
        return if (placeName == null) base else "$base in $placeName"
    }

    private suspend fun tellDate(call: ToolCall): ToolOutcome {
        val place = call.text("place")
        if (place != null) return tellDateForPlace(place)
        val now = clock.now()
        return ToolOutcome.Done(call.toolIdValue, speakDate(now.dayOfWeek, now.month, now.dayOfMonth, null))
    }

    private suspend fun tellDateForPlace(place: String): ToolOutcome {
        val geo = withContext(Dispatchers.IO) { fetcher(WeatherClient.geoUrl(place)) }
            ?.let(WeatherClient::parseGeo)
            ?: return ToolOutcome.Failed("query.date", "I could not find $place")
        val zone = geo.timezone?.let { runCatching { java.time.ZoneId.of(it) }.getOrNull() }
            ?: return ToolOutcome.Failed(
                "query.date",
                "I found ${geo.displayName} but have no clock for it",
            )
        val there = java.time.ZonedDateTime.now(zone).toLocalDateTime()
        return ToolOutcome.Done(
            "query.date",
            speakDate(there.dayOfWeek, there.month, there.dayOfMonth, geo.displayName),
        )
    }

    private fun speakDate(
        dayOfWeek: java.time.DayOfWeek,
        month: java.time.Month,
        dayOfMonth: Int,
        placeName: String?,
    ): String {
        val day = dayOfWeek.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.getDefault())
        val monthName = month.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.getDefault())
        val base = "It's $day, $monthName $dayOfMonth"
        return if (placeName == null) base else "$base in $placeName"
    }

    /**
     * Exact arithmetic, computed here — never asked of a model. The Tier 0
     * rule only claims what parses, but Tier 1 can name this tool with
     * anything, so Invalid and DivideByZero are both answered honestly.
     */
    private fun calculate(call: ToolCall): ToolOutcome {
        val expression = call.text("expression")
            ?: return ToolOutcome.Failed("query.calculate", "No sum was given")
        return when (val result = Calculator.evaluate(expression)) {
            is Calculator.Result.Value ->
                ToolOutcome.Done("query.calculate", "It's ${Calculator.speak(result.number)}")
            is Calculator.Result.DivideByZero ->
                ToolOutcome.Failed("query.calculate", "That divides by zero, which has no answer")
            is Calculator.Result.Invalid ->
                ToolOutcome.Failed("query.calculate", "I could not work that out")
        }
    }

    private fun tellBattery(call: ToolCall): ToolOutcome {
        val percent = context.getSystemService(BatteryManager::class.java)
            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            ?: -1
        if (percent < 0) {
            return ToolOutcome.Failed(call.toolIdValue, "Battery level isn't available")
        }
        return ToolOutcome.Done(call.toolIdValue, "Battery is at $percent percent")
    }

    /**
     * Hands the query to whatever search app the user has, via
     * `ACTION_WEB_SEARCH`. This needs no permission and no network code of its
     * own: the browser does the online part, so the assistant stays honest
     * about what it did — it opened results, it did not answer from memory.
     */
    private fun search(call: ToolCall): ToolOutcome {
        val query = call.text("query")
            ?: return ToolOutcome.Failed("query.search", "No search text was given")
        val intent = Intent(Intent.ACTION_WEB_SEARCH).apply {
            putExtra(android.app.SearchManager.QUERY, query)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return ToolOutcome.Delegate("query.search", intent, "Searching for $query")
    }

    /**
     * Current weather from Open-Meteo (keyless, CC-BY 4.0 data licence).
     *
     * Three honest failures, in order: no coarse-location permission (a
     * dangerous permission the user grants separately — without it there is
     * nothing to forecast *for*); no location fix yet; network or parse
     * failure. None of them guesses: a weather answer from memory would be a
     * lie told confidently, which is exactly what this tier exists to stop.
     */
    /**
     * Test seam: the network behind a replaceable lambda, so the place branch
     * is provable with canned JSON instead of a live service.
     */
    internal var fetcher: (String) -> String? = ::fetchUrl

    private suspend fun weather(call: ToolCall): ToolOutcome {
        // A named place answers for THERE, so no location permission and no
        // device fix are involved at all. Dropping the name and answering for
        // home instead is exactly the silent fault this branch exists to stop.
        val place = call.text("place")
        if (place != null) return weatherForPlace(place)
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.ACCESS_COARSE_LOCATION,
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return ToolOutcome.Failed("query.weather", "Weather needs location permission")
        }
        val location = withContext(Dispatchers.IO) { lastLocation() }
            ?: return ToolOutcome.Failed("query.weather", "No location fix yet")
        val body = withContext(Dispatchers.IO) {
            fetcher(WeatherClient.url(location.first, location.second))
        } ?: return ToolOutcome.Failed("query.weather", "The weather service did not answer")
        val report = WeatherClient.parse(body)
            ?: return ToolOutcome.Failed(
                "query.weather",
                "The weather service answered but reported nothing usable",
            )
        return ToolOutcome.Done("query.weather", WeatherClient.phrase(report))
    }

    private suspend fun weatherForPlace(place: String): ToolOutcome {
        val geo = withContext(Dispatchers.IO) { fetcher(WeatherClient.geoUrl(place)) }
            ?.let(WeatherClient::parseGeo)
            ?: return ToolOutcome.Failed("query.weather", "I could not find $place")
        val body = withContext(Dispatchers.IO) {
            fetcher(WeatherClient.url(geo.latitude, geo.longitude))
        } ?: return ToolOutcome.Failed("query.weather", "The weather service did not answer")
        val report = WeatherClient.parse(body)
            ?: return ToolOutcome.Failed(
                "query.weather",
                "The weather service answered but reported nothing usable",
            )
        return ToolOutcome.Done("query.weather", WeatherClient.phrase(report, geo.displayName))
    }

    private fun fetchUrl(url: String): String? = runCatching {
        val connection =
            java.net.URL(url).openConnection() as java.net.HttpURLConnection
        try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            if (connection.responseCode != java.net.HttpURLConnection.HTTP_OK) return null
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }.getOrNull()

    private fun lastLocation(): Pair<Double, Double>? {
        val manager = context.getSystemService(android.location.LocationManager::class.java)
            ?: return null
        val gps = runCatching {
            manager.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER)
        }.getOrNull()
        val network = runCatching {
            manager.getLastKnownLocation(android.location.LocationManager.NETWORK_PROVIDER)
        }.getOrNull()
        // Newest fix wins; a stale GPS point is worse than a fresh coarse one.
        val best = listOfNotNull(gps, network).maxByOrNull { it.time } ?: return null
        return best.latitude to best.longitude
    }

    // ---- things that legitimately need another app -----------------------

    /**
     * Wi-Fi, the one toggle with a silent route — but only under enrolment.
     *
     * `WifiManager.setWifiEnabled` always returns `false` for normal apps
     * targeting API 29+; a device owner is exempt. So when this app is
     * enrolled ([AssistantDeviceAdminReceiver]) the radio is flipped and the
     * result reported truthfully; otherwise — or when no polarity was
     * resolved — it falls back to the Wi-Fi panel, whose reply says the
     * switch is the user's to flip rather than claiming it already happened.
     */
    private suspend fun wifi(call: ToolCall): ToolOutcome {
        val requested = call.boolOr("enabled", true)
        if (WifiControl.resolve(requested, isDeviceOwner()) is WifiAction.ToggleSilently &&
            setWifiSilent(requested)
        ) {
            return ToolOutcome.Done(
                "network.wifi",
                if (requested) "Wi-Fi on" else "Wi-Fi off",
            )
        }
        // Not enrolled, no polarity, or the radio refused: the panel is the
        // supported route, and its reply says the switch is the user's to
        // flip rather than claiming it already happened.
        return settingsPanel("network.wifi", call)
    }

    private fun isDeviceOwner(): Boolean {
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
            ?: return false
        return dpm.isDeviceOwnerApp(context.packageName)
    }

    @Suppress("DEPRECATION")
    private fun setWifiSilent(enabled: Boolean): Boolean {
        val wifi = context.getSystemService(WifiManager::class.java)
            ?: return false
        // Deprecated since API 29 AND the only silent route: it is a no-op
        // returning false for normal apps, and live for a device owner.
        // The boolean is honoured either way, never assumed.
        return wifi.setWifiEnabled(enabled).also { ok ->
            if (!ok) Timber.w("setWifiEnabled returned false; not enrolled as device owner?")
        }
    }

    private suspend fun settingsPanel(toolId: String, call: ToolCall): ToolOutcome {
        val action = when (toolId) {
            "network.wifi" -> Settings.Panel.ACTION_WIFI
            "device.volume" -> Settings.Panel.ACTION_VOLUME
            "network.bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "network.airplane" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
            "setting.dnd" -> Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS
            "device.brightness" -> Settings.ACTION_DISPLAY_SETTINGS
            "media.play" -> return mediaPlay(call)
            "notification.read" -> return ToolOutcome.NotImplemented(
                toolId,
                "Reading notifications needs the notification-listener role (Phase 4)",
            )
            "screen.summarize" -> return ToolOutcome.NotImplemented(
                toolId,
                "Screen context needs AssistStructure wired through the session (Phase 4)",
            )
            "time.reminder.add" -> return ToolOutcome.NotImplemented(
                toolId,
                "Reminders need a local store (Phase 4)",
            )
            else -> return ToolOutcome.NotImplemented(toolId, "No settings panel mapped")
        }
        val intent = Intent(action).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        return ToolOutcome.Delegate(
            toolId,
            intent,
            "Opening ${toolId.substringAfter('.').replace('.', ' ')} settings",
        )
    }

    private suspend fun mediaPlay(call: ToolCall): ToolOutcome {
        val app = call.text("app")
            ?: return ToolOutcome.NotImplemented(
                "media.play",
                "Name the app to play from — there's no public media-search intent",
            )
        return openApp(ToolCall(toolId = com.assistant.model.ToolId("app.open"), mapOf("appName" to Arg.Text(app))))
    }

    // ---- helpers ---------------------------------------------------------

    private fun firstInstalled(vararg packages: String): String? =
        packages.firstOrNull { installed(it) }

    private fun installed(packageName: String): Boolean = try {
        packageManager.getPackageInfo(packageName, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    private fun TimePoint.friendly(): String {
        val ampm = if (hour < 12) "am" else "pm"
        val h12 = when (val h = hour % 12) {
            0 -> 12
            else -> h
        }
        return if (minute == 0) "$h12$ampm" else "$h12:%02d$ampm".format(minute)
    }

    private fun java.time.LocalDateTime.hour12(): Int {
        val h12 = hour % 12
        return if (h12 == 0) 12 else h12
    }

    /**
     * Two most significant units. "1 hour 30 minutes" beats a full breakdown
     * ("1 hour 30 minutes 0 seconds") even though the second is strictly more
     * precise — this string gets spoken aloud.
     */
    private fun timerMessage(millis: Long): String {
        val seconds = millis / 1000
        val units = buildList {
            val hours = seconds / 3600
            val minutes = (seconds % 3600) / 60
            val secs = seconds % 60
            if (hours > 0) add("$hours hour${plural(hours)}")
            if (minutes > 0) add("$minutes minute${plural(minutes)}")
            if (secs > 0) add("$secs second${plural(secs)}")
        }
        val spoken = units.take(2).joinToString(" ")
        return if (spoken.isEmpty()) "Setting a timer" else "Setting a timer for $spoken"
    }

    private fun plural(n: Long) = if (n == 1L) "" else "s"

    private fun String.isPhoneNumber(): Boolean =
        isNotBlank() && all { it.isDigit() || it == '+' || it == '-' || it == ' ' || it == '(' || it == ')' }

    private companion object {
        const val WHATSAPP = "com.whatsapp"
        const val WHATSAPP_BUSINESS = "com.whatsapp.w4b"
        const val EXTRA_SMS_BODY = "sms_body"
    }
}
