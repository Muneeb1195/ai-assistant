package com.assistant.tools

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.SearchManager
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
import android.provider.CalendarContract
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import com.assistant.common.Calculator
import com.assistant.common.Clock
import com.assistant.common.UnitConverter
import com.assistant.model.Arg
import com.assistant.model.TimePoint
import com.assistant.model.ToolCall
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.roundToInt
import kotlin.random.Random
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
    private val reminderStore: ReminderStore by lazy { ReminderStore(context) }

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
            "time.reminder.add" -> addReminder(call)
            "time.reminder.list" -> listReminders()
            "calendar.add" -> addCalendarEvent(call)
            "call.dial" -> dial(call)
            "navigation.start" -> navigate(call)
            "navigation.nearby" -> nearby(call)
            "message.sms" -> sms(call)
            "message.whatsapp" -> whatsapp(call)
            "app.open" -> openApp(call)
            "web.open" -> openWebsite(call)
            "camera.open" -> openCamera(call)
            "media.play" -> mediaPlay(call)
            "media.youtube" -> searchYouTube(call)
            "media.pause" -> dispatchMediaKey("media.pause", KeyEvent.KEYCODE_MEDIA_PAUSE, "Paused")
            "media.next" -> dispatchMediaKey("media.next", KeyEvent.KEYCODE_MEDIA_NEXT, "Skipped to next track")
            "media.previous" -> dispatchMediaKey("media.previous", KeyEvent.KEYCODE_MEDIA_PREVIOUS, "Back to previous track")
            "device.flashlight" -> torch(call)
            "device.volume" -> adjustVolume(call)
            "setting.dnd" -> setDnd(call)
            "settings.open" -> openSettings(call)
            "query.time" -> tellTime(call)
            "query.date" -> tellDate(call)
            "query.datemath" -> dateMath(call)
            "query.calculate" -> calculate(call)
            "query.convert" -> convertUnits(call)
            "query.random" -> randomQuery(call)
            "query.battery" -> tellBattery(call)
            "query.search" -> search(call)
            "query.define" -> defineWord(call)
            "network.wifi" -> wifi(call)
            "query.weather" -> weather(call)
            "network.bluetooth",
            "network.airplane",
            "device.brightness",
            "notification.read",
            "screen.summarize",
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

    /** Test seam for contact resolution without a live ContactsProvider. */
    internal var contactLookup: (String) -> ContactLookupResult = { query ->
        ContactResolver.lookup(context, query)
    }

    private suspend fun lookupRecipientOrOutcome(
        toolId: String,
        rawRecipient: String,
        actionVerb: String,
    ): Any {
        if (rawRecipient.isPhoneNumber()) {
            val normalized = ContactResolver.normalizePhone(rawRecipient)
            return ContactEntry(displayName = rawRecipient, phoneNumber = normalized)
        }
        return when (val res = withContext(Dispatchers.IO) { contactLookup(rawRecipient) }) {
            is ContactLookupResult.Resolved -> res.contact
            is ContactLookupResult.Ambiguous -> ToolOutcome.Disambiguate(
                toolId = toolId,
                slotName = "recipient",
                prompt = "Which $rawRecipient did you want to $actionVerb?",
                options = res.candidates.take(4).map { it.displayName } + "Cancel",
            )
            is ContactLookupResult.NotFound -> ToolOutcome.Failed(
                toolId,
                "I couldn't find $rawRecipient in your contacts",
            )
            ContactLookupResult.PermissionMissing -> ToolOutcome.PermissionRequired(
                toolId = toolId,
                permission = android.Manifest.permission.READ_CONTACTS,
                message = "Allow contacts access so I can find $rawRecipient",
            )
        }
    }

    private suspend fun dial(call: ToolCall): ToolOutcome {
        val recipient = call.text("recipient")
            ?: return ToolOutcome.Failed("call.dial", "No recipient was resolved")
        val resolved = lookupRecipientOrOutcome("call.dial", recipient, "call")
        if (resolved is ToolOutcome) return resolved
        val contact = resolved as ContactEntry
        // ACTION_DIAL, never ACTION_CALL: the user confirms in the phone app, so
        // we need no CALL_PHONE permission and can never dial by accident.
        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(contact.phoneNumber)}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return ToolOutcome.Delegate("call.dial", intent, "Calling ${contact.displayName}")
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

    private suspend fun sms(call: ToolCall): ToolOutcome {
        val recipient = call.text("recipient")
            ?: return ToolOutcome.Failed("message.sms", "No recipient was resolved")
        val body = call.text("body")
            ?: return ToolOutcome.Failed("message.sms", "No message was resolved")
        val resolved = lookupRecipientOrOutcome("message.sms", recipient, "text")
        if (resolved is ToolOutcome) return resolved
        val contact = resolved as ContactEntry
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(contact.phoneNumber)}")).apply {
            putExtra(EXTRA_SMS_BODY, body)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return ToolOutcome.Delegate("message.sms", intent, "Texting ${contact.displayName}")
    }

    private suspend fun whatsapp(call: ToolCall): ToolOutcome {
        val recipient = call.text("recipient")
            ?: return ToolOutcome.Failed("message.whatsapp", "No recipient was resolved")
        val body = call.text("body")
            ?: return ToolOutcome.Failed("message.whatsapp", "No message was resolved")

        val target = firstInstalled(WHATSAPP, WHATSAPP_BUSINESS)
            ?: return ToolOutcome.Failed("message.whatsapp", "WhatsApp isn't installed")

        val resolved = lookupRecipientOrOutcome("message.whatsapp", recipient, "message on WhatsApp")
        if (resolved is ToolOutcome) return resolved
        val contact = resolved as ContactEntry

        val digits = ContactResolver.whatsappDigits(contact.phoneNumber)
        val query = buildString {
            append("whatsapp://send?")
            if (digits.isNotBlank()) {
                append("phone=${Uri.encode(digits)}&")
            }
            append("text=${Uri.encode(body)}")
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(query)).apply {
            setPackage(target)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return ToolOutcome.Delegate("message.whatsapp", intent, "Messaging ${contact.displayName} on WhatsApp")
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

    private fun dispatchMediaKey(toolId: String, keyCode: Int, spoken: String): ToolOutcome {
        val audio = context.getSystemService(AudioManager::class.java)
            ?: return ToolOutcome.Failed(toolId, "No audio service")
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        return ToolOutcome.Done(toolId, spoken)
    }

    private fun adjustVolume(call: ToolCall): ToolOutcome {
        val audio = context.getSystemService(AudioManager::class.java)
            ?: return ToolOutcome.Failed("device.volume", "No audio service")
        val percent = (call.args["percent"] as? Arg.Num)?.value
        if (percent != null) {
            val clamped = percent.coerceIn(0.0, 100.0)
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val target = ((clamped / 100.0) * max).roundToInt().coerceIn(0, max)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
            return ToolOutcome.Done("device.volume", "Volume set to ${clamped.roundToInt()}%")
        }
        val direction = call.text("direction")?.lowercase() ?: "up"
        val (flag, spoken) = when (direction) {
            "up" -> AudioManager.ADJUST_RAISE to "Volume up"
            "down" -> AudioManager.ADJUST_LOWER to "Volume down"
            "mute" -> AudioManager.ADJUST_MUTE to "Muted"
            "unmute" -> AudioManager.ADJUST_UNMUTE to "Unmuted"
            else -> AudioManager.ADJUST_RAISE to "Volume adjusted"
        }
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, flag, AudioManager.FLAG_SHOW_UI)
        return ToolOutcome.Done("device.volume", spoken)
    }

    private fun setDnd(call: ToolCall): ToolOutcome {
        val enabled = call.boolOr("enabled", true)
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm != null && nm.isNotificationPolicyAccessGranted) {
            nm.setInterruptionFilter(
                if (enabled) NotificationManager.INTERRUPTION_FILTER_PRIORITY
                else NotificationManager.INTERRUPTION_FILTER_ALL,
            )
            return ToolOutcome.Done(
                "setting.dnd",
                if (enabled) "Do Not Disturb on" else "Do Not Disturb off",
            )
        }
        val intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return ToolOutcome.Delegate(
            "setting.dnd",
            intent,
            "Allow Do Not Disturb access to toggle silently",
        )
    }

    private suspend fun addReminder(call: ToolCall): ToolOutcome {
        val text = call.text("text")
            ?: return ToolOutcome.Failed("time.reminder.add", "What should I remind you about?")
        val timePoint = call.timeArg()
        if (timePoint != null && androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return ToolOutcome.PermissionRequired(
                "time.reminder.add",
                android.Manifest.permission.POST_NOTIFICATIONS,
                "Allow notifications so I can alert you for this reminder",
            )
        }
        val triggerMs = timePoint?.let { toEpochMillis(it) }
        val timeLabel = timePoint?.friendly()
        val item = withContext(Dispatchers.IO) {
            reminderStore.add(text = text, triggerAtEpochMs = triggerMs, timeLabel = timeLabel)
        }
        if (triggerMs != null) {
            scheduleReminderAlarm(item.id, item.text, triggerMs)
        }
        val msg = if (timeLabel != null) {
            "Reminder saved: \"$text\" for $timeLabel"
        } else {
            "Reminder saved: \"$text\""
        }
        return ToolOutcome.Done("time.reminder.add", msg)
    }

    private suspend fun listReminders(): ToolOutcome {
        val items = withContext(Dispatchers.IO) { reminderStore.listActive() }
        if (items.isEmpty()) {
            return ToolOutcome.Done("time.reminder.list", "You have no active reminders")
        }
        val summary = items.joinToString("\n") { r ->
            if (r.timeLabel != null) "• ${r.text} (${r.timeLabel})" else "• ${r.text}"
        }
        return ToolOutcome.Done(
            "time.reminder.list",
            "You have ${items.size} reminder${plural(items.size.toLong())}:\n$summary",
        )
    }

    private fun scheduleReminderAlarm(id: Long, text: String, triggerMs: Long) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            putExtra(ReminderReceiver.EXTRA_ID, id)
            putExtra(ReminderReceiver.EXTRA_TEXT, text)
        }
        val pi = PendingIntent.getBroadcast(
            context,
            id.toInt(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pi) }
    }

    private fun toEpochMillis(point: TimePoint): Long {
        val base = clock.now().toLocalDate().plusDays(point.dayOffset.toLong())
        val ldt = LocalDateTime.of(base.year, base.month, base.dayOfMonth, point.hour, point.minute, point.second)
        return ldt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }

    private fun addCalendarEvent(call: ToolCall): ToolOutcome {
        val title = call.text("title")
            ?: return ToolOutcome.Failed("calendar.add", "No event title was given")
        val time = call.timeArg()
        val intent = Intent(Intent.ACTION_INSERT).apply {
            data = CalendarContract.Events.CONTENT_URI
            putExtra(CalendarContract.Events.TITLE, title)
            time?.let { putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, toEpochMillis(it)) }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val whenStr = time?.let { " for ${it.friendly()}" }.orEmpty()
        return ToolOutcome.Delegate("calendar.add", intent, "Creating calendar event \"$title\"$whenStr")
    }

    private fun openCamera(call: ToolCall): ToolOutcome {
        val mode = call.text("mode")?.lowercase() ?: "photo"
        val intent = when (mode) {
            "video" -> Intent(MediaStore.INTENT_ACTION_VIDEO_CAMERA)
            "selfie" -> Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).apply {
                putExtra("android.intent.extras.CAMERA_FACING", 1)
                putExtra("android.intent.extras.LENS_FACING_FRONT", 1)
                putExtra("android.intent.extra.USE_FRONT_CAMERA", true)
            }
            else -> Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val spoken = when (mode) {
            "video" -> "Opening video camera"
            "selfie" -> "Opening selfie camera"
            else -> "Opening camera"
        }
        return ToolOutcome.Delegate("camera.open", intent, spoken)
    }

    private fun openSettings(call: ToolCall): ToolOutcome {
        val section = call.text("section")?.lowercase()
        val action = when (section) {
            "battery" -> Intent.ACTION_POWER_USAGE_SUMMARY
            "storage" -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
            "sound", "audio" -> Settings.ACTION_SOUND_SETTINGS
            "display", "screen" -> Settings.ACTION_DISPLAY_SETTINGS
            "apps", "applications" -> Settings.ACTION_APPLICATION_SETTINGS
            "security" -> Settings.ACTION_SECURITY_SETTINGS
            "privacy" -> Settings.ACTION_PRIVACY_SETTINGS
            "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "wifi", "network" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val label = section?.let { "$it settings" } ?: "Settings"
        return ToolOutcome.Delegate("settings.open", intent, "Opening $label")
    }

    private fun convertUnits(call: ToolCall): ToolOutcome {
        val expression = call.text("expression")
            ?: return ToolOutcome.Failed("query.convert", "No conversion was given")
        return when (val r = UnitConverter.convert(expression)) {
            is UnitConverter.Result.Converted -> ToolOutcome.Done("query.convert", r.spoken)
            is UnitConverter.Result.Invalid -> ToolOutcome.Failed("query.convert", "I couldn't convert that")
        }
    }

    private fun randomQuery(call: ToolCall): ToolOutcome {
        return when (call.text("kind")?.lowercase()) {
            "coin" -> {
                val side = if (Random.nextBoolean()) "Heads" else "Tails"
                ToolOutcome.Done("query.random", "It's $side")
            }
            "dice" -> {
                val sides = ((call.args["max"] as? Arg.Num)?.value?.roundToInt() ?: 6).coerceIn(2, 1000)
                val roll = Random.nextInt(1, sides + 1)
                ToolOutcome.Done("query.random", "You rolled a $roll")
            }
            else -> {
                val lo = (call.args["min"] as? Arg.Num)?.value?.roundToInt() ?: 1
                val hi = (call.args["max"] as? Arg.Num)?.value?.roundToInt() ?: 100
                val low = minOf(lo, hi)
                val high = maxOf(lo, hi)
                val pick = Random.nextInt(low, high + 1)
                ToolOutcome.Done("query.random", "Your random number is $pick")
            }
        }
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
            is Calculator.Result.TextAnswer ->
                ToolOutcome.Done("query.calculate", result.spoken)
            is Calculator.Result.DivideByZero ->
                ToolOutcome.Failed("query.calculate", "That divides by zero, which has no answer")
            is Calculator.Result.Invalid ->
                ToolOutcome.Failed("query.calculate", "I could not work that out")
        }
    }

    private fun dateMath(call: ToolCall): ToolOutcome {
        val expression = call.text("expression")
            ?: return ToolOutcome.Failed("query.datemath", "No date question was given")
        return when (val result = com.assistant.common.DateMathCalculator.evaluate(expression, clock.now().toLocalDate())) {
            is com.assistant.common.DateMathCalculator.Result.Answer ->
                ToolOutcome.Done("query.datemath", result.spoken)
            is com.assistant.common.DateMathCalculator.Result.Invalid ->
                ToolOutcome.Failed("query.datemath", "I couldn't calculate that date")
        }
    }

    private suspend fun defineWord(call: ToolCall): ToolOutcome {
        val word = call.text("word")?.trim()
            ?: return ToolOutcome.Failed("query.define", "No word was given")
        val body = withContext(Dispatchers.IO) {
            fetcher(QuickWebClient.dictionaryUrl(word))
        } ?: return ToolOutcome.Failed("query.define", "Couldn't reach the dictionary service")
        val def = QuickWebClient.parseDefinition(word, body)
            ?: return ToolOutcome.Failed("query.define", "I couldn't find a definition for $word")
        return ToolOutcome.Done("query.define", def)
    }

    private fun nearby(call: ToolCall): ToolOutcome {
        val query = call.text("query")?.trim()
            ?: return ToolOutcome.Failed("navigation.nearby", "No place type was given")
        val uri = Uri.parse("geo:0,0?q=${Uri.encode(query)}")
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return ToolOutcome.Delegate("navigation.nearby", intent, "Searching nearby for $query")
    }

    private fun searchYouTube(call: ToolCall): ToolOutcome {
        val query = call.text("query")?.trim()
            ?: return ToolOutcome.Failed("media.youtube", "No video query was given")
        val uri = Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}")
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return ToolOutcome.Delegate("media.youtube", intent, "Searching YouTube for $query")
    }

    private fun openWebsite(call: ToolCall): ToolOutcome {
        val raw = call.text("url")?.trim()
            ?: return ToolOutcome.Failed("web.open", "No website was given")
        val normalized = if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "https://$raw"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(normalized)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return ToolOutcome.Delegate("web.open", intent, "Opening $raw")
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
        return ToolOutcome.Delegate("query.search", intent, "Searching Google for $query")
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
            return ToolOutcome.PermissionRequired(
                "query.weather",
                android.Manifest.permission.ACCESS_COARSE_LOCATION,
                "Allow location access to check local weather",
            )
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
        val query = call.text("query")?.takeIf { it.isNotBlank() }
        val app = call.text("app")?.takeIf { it.isNotBlank() }
        if (query == null && app == null) {
            return dispatchMediaKey("media.play", KeyEvent.KEYCODE_MEDIA_PLAY, "Resuming playback")
        }
        if (query == null && app != null) {
            return openApp(ToolCall(toolId = com.assistant.model.ToolId("app.open"), mapOf("appName" to Arg.Text(app))))
        }
        val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            putExtra(SearchManager.QUERY, query)
            putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val suffix = app?.let { " on $it" }.orEmpty()
        return ToolOutcome.Delegate("media.play", intent, "Playing $query$suffix")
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
