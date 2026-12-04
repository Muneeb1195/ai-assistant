package com.assistant.tools

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.AlarmClock
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import com.assistant.common.Clock
import com.assistant.model.TimePoint
import com.assistant.model.ToolCall
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Handles alarms, countdown timers, local reminders, and calendar events. */
internal class TimeToolHandler(
    private val context: Context,
    private val clock: Clock,
    private val reminderStore: ReminderStore,
) {
    fun setAlarm(call: ToolCall): ToolOutcome {
        val point = call.timeArg()
            ?: return ToolOutcome.Failed("time.alarm.set", "No time was resolved")
        val label = call.text("label") ?: "Alarm"
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, point.hour)
            putExtra(AlarmClock.EXTRA_MINUTES, point.minute)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val whenSaid = "for ${point.friendly()}"
        return ToolOutcome.Delegate("time.alarm.set", intent, "Setting an alarm $whenSaid")
    }

    fun setTimer(call: ToolCall): ToolOutcome {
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

    suspend fun addReminder(call: ToolCall): ToolOutcome {
        val text = call.text("text")
            ?: return ToolOutcome.Failed("time.reminder.add", "What should I remind you about?")
        val timePoint = call.timeArg()
        if (timePoint != null && ContextCompat.checkSelfPermission(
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

    suspend fun listReminders(): ToolOutcome {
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

    fun addCalendarEvent(call: ToolCall): ToolOutcome {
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
}
