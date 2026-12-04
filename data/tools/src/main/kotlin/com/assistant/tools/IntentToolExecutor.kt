package com.assistant.tools

import android.app.NotificationManager
import android.app.SearchManager
import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import com.assistant.common.Clock
import com.assistant.model.Arg
import com.assistant.model.ToolCall
import com.assistant.model.ToolId
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Real Android implementation of [ToolExecutor].
 *
 * Delegates domain-specific tools to cohesive internal handlers
 * ([TimeToolHandler], [CommunicationToolHandler], [QueryToolHandler]) while
 * keeping device/app/media controls and test seams ([fetcher], [contactLookup])
 * right here on the public facade.
 */
class IntentToolExecutor(
    private val context: Context,
    private val clock: Clock,
) : ToolExecutor {

    private val packageManager: PackageManager get() = context.packageManager
    private val reminderStore: ReminderStore by lazy { ReminderStore(context) }

    /** Test seam for HTTP lookups without live network. */
    internal var fetcher: (String) -> String? = { HttpFetcher.get(it) }

    /** Test seam for contact resolution without a live ContactsProvider. */
    internal var contactLookup: (String) -> ContactLookupResult = { query ->
        ContactResolver.lookup(context, query)
    }

    private val timeHandler by lazy { TimeToolHandler(context, clock, reminderStore) }
    private val commHandler by lazy { CommunicationToolHandler(context) { contactLookup } }
    private val queryHandler by lazy { QueryToolHandler(context, clock) { fetcher } }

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

    private suspend fun dispatch(call: ToolCall): ToolOutcome = when (val id = call.toolIdValue) {
        // Time & planning
        "time.alarm.set" -> timeHandler.setAlarm(call)
        "time.timer.set" -> timeHandler.setTimer(call)
        "time.reminder.add" -> timeHandler.addReminder(call)
        "time.reminder.list" -> timeHandler.listReminders()
        "calendar.add" -> timeHandler.addCalendarEvent(call)

        // Communication & navigation
        "call.dial" -> commHandler.dial(call)
        "message.sms" -> commHandler.sms(call)
        "message.whatsapp" -> commHandler.whatsapp(call)
        "navigation.start" -> commHandler.navigate(call)
        "navigation.nearby" -> commHandler.nearby(call)

        // Queries & utilities
        "query.time" -> queryHandler.tellTime(call)
        "query.date" -> queryHandler.tellDate(call)
        "query.datemath" -> queryHandler.dateMath(call)
        "query.calculate" -> queryHandler.calculate(call)
        "query.convert" -> queryHandler.convertUnits(call)
        "query.random" -> queryHandler.randomQuery(call)
        "query.battery" -> queryHandler.tellBattery(call)
        "query.search" -> queryHandler.search(call)
        "query.define" -> queryHandler.defineWord(call)
        "query.weather" -> queryHandler.weather(call)

        // Apps, media, device & connectivity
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
        "network.wifi" -> wifi(call)
        "network.bluetooth",
        "network.airplane",
        "device.brightness",
        "notification.read",
        "screen.summarize",
        -> settingsPanel(id, call)
        else -> ToolOutcome.NotImplemented(id, "No executor for '$id' yet")
    }

    // ---- apps & web ------------------------------------------------------

    private suspend fun openApp(call: ToolCall): ToolOutcome {
        val name = call.text("appName")
            ?: return ToolOutcome.Failed("app.open", "No app was named")
        val match = withContext(Dispatchers.IO) {
            appsCache.firstOrNull { it.label.equals(name, ignoreCase = true) }
                ?: appsCache.firstOrNull {
                    it.label.contains(name, ignoreCase = true)
                }?.takeIf { it.label.length <= name.length + 6 }
        } ?: return ToolOutcome.Failed("app.open", "Couldn't find an app called $name")

        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            component = match.component
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return ToolOutcome.Delegate("app.open", intent, "Opening ${match.label}")
    }

    private fun openWebsite(call: ToolCall): ToolOutcome {
        val raw = call.text("url")?.trim()
            ?: return ToolOutcome.Failed("web.open", "No website was given")
        val normalized = if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "https://$raw"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(normalized)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return ToolOutcome.Delegate("web.open", intent, "Opening $raw")
    }

    private fun searchYouTube(call: ToolCall): ToolOutcome {
        val query = call.text("query")?.trim()
            ?: return ToolOutcome.Failed("media.youtube", "No video query was given")
        val uri = Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}")
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return ToolOutcome.Delegate("media.youtube", intent, "Searching YouTube for $query")
    }

    private data class LaunchableApp(val label: String, val component: ComponentName)

    private val appsCache: List<LaunchableApp> by lazy {
        packageManager
            .queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .mapNotNull { ri ->
                ri.activityInfo?.let { info ->
                    LaunchableApp(
                        label = info.loadLabel(packageManager).toString(),
                        component = ComponentName(info.packageName, info.name),
                    )
                }
            }
            .sortedBy { it.label.lowercase() }
    }

    // ---- media & device controls ----------------------------------------

    private fun dispatchMediaKey(toolId: String, keyCode: Int, spoken: String): ToolOutcome {
        val audio = context.getSystemService(AudioManager::class.java)
            ?: return ToolOutcome.Failed(toolId, "No audio service")
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        return ToolOutcome.Done(toolId, spoken)
    }

    private suspend fun mediaPlay(call: ToolCall): ToolOutcome {
        val query = call.text("query")?.takeIf { it.isNotBlank() }
        val app = call.text("app")?.takeIf { it.isNotBlank() }
        if (query == null && app == null) {
            return dispatchMediaKey("media.play", KeyEvent.KEYCODE_MEDIA_PLAY, "Resuming playback")
        }
        if (query == null && app != null) {
            return openApp(ToolCall(ToolId("app.open"), mapOf("appName" to Arg.Text(app))))
        }
        val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            putExtra(SearchManager.QUERY, query)
            putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val suffix = app?.let { " on $it" }.orEmpty()
        return ToolOutcome.Delegate("media.play", intent, "Playing $query$suffix")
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
        val (flag, spoken) = when (call.text("direction")?.lowercase() ?: "up") {
            "up" -> AudioManager.ADJUST_RAISE to "Volume up"
            "down" -> AudioManager.ADJUST_LOWER to "Volume down"
            "mute" -> AudioManager.ADJUST_MUTE to "Muted"
            "unmute" -> AudioManager.ADJUST_UNMUTE to "Unmuted"
            else -> AudioManager.ADJUST_RAISE to "Volume up"
        }
        audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, flag, AudioManager.FLAG_SHOW_UI)
        return ToolOutcome.Done("device.volume", spoken)
    }

    private fun setDnd(call: ToolCall): ToolOutcome {
        val enabled = call.boolOr("enabled", true)
        val nm = context.getSystemService(NotificationManager::class.java)
            ?: return ToolOutcome.Failed("setting.dnd", "Notification service unavailable")
        if (nm.isNotificationPolicyAccessGranted) {
            val filter = if (enabled) NotificationManager.INTERRUPTION_FILTER_PRIORITY
            else NotificationManager.INTERRUPTION_FILTER_ALL
            nm.setInterruptionFilter(filter)
            return ToolOutcome.Done("setting.dnd", if (enabled) "Do Not Disturb on" else "Do Not Disturb off")
        }
        val intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return ToolOutcome.Delegate("setting.dnd", intent, "Allow Do Not Disturb access to toggle silently")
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
        return ToolOutcome.Delegate("settings.open", intent, "Opening ${section?.let { "$it settings" } ?: "Settings"}")
    }

    private val flashCameraId: String? by lazy {
        val manager = context.getSystemService(CameraManager::class.java) ?: return@lazy null
        manager.cameraIdList.firstOrNull { id ->
            manager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }
    }

    private fun torch(call: ToolCall): ToolOutcome {
        val on = call.boolOr("enabled", true)
        val cameraId = flashCameraId
            ?: return ToolOutcome.Failed("device.flashlight", "This phone has no torch")
        return try {
            context.getSystemService(CameraManager::class.java).setTorchMode(cameraId, on)
            ToolOutcome.Done("device.flashlight", if (on) "Torch on" else "Torch off")
        } catch (_: CameraAccessException) {
            ToolOutcome.Failed("device.flashlight", "Another app is using the camera")
        }
    }

    private suspend fun wifi(call: ToolCall): ToolOutcome {
        val requested = call.boolOr("enabled", true)
        val isDeviceOwner = context.getSystemService(DevicePolicyManager::class.java)
            ?.isDeviceOwnerApp(context.packageName) == true
        if (WifiControl.resolve(requested, isDeviceOwner) is WifiAction.ToggleSilently && setWifiSilent(requested)) {
            return ToolOutcome.Done("network.wifi", if (requested) "Wi-Fi on" else "Wi-Fi off")
        }
        return settingsPanel("network.wifi", call)
    }

    @Suppress("DEPRECATION")
    private fun setWifiSilent(enabled: Boolean): Boolean {
        val wifi = context.getSystemService(WifiManager::class.java) ?: return false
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
                "Reading notifications needs the notification-listener role",
            )
            "screen.summarize" -> return ToolOutcome.NotImplemented(
                toolId,
                "Screen context needs AssistStructure wired through the session",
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
}
