package com.assistant.tools

import com.assistant.model.TimePoint

internal fun TimePoint.friendly(): String {
    val ampm = if (hour < 12) "am" else "pm"
    val h12 = when (val h = hour % 12) {
        0 -> 12
        else -> h
    }
    return if (minute == 0) "$h12$ampm" else "$h12:%02d$ampm".format(minute)
}

internal fun timerMessage(millis: Long): String {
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

internal fun plural(n: Long) = if (n == 1L) "" else "s"

internal fun String.isPhoneNumber(): Boolean =
    isNotBlank() && all { it.isDigit() || it == '+' || it == '-' || it == ' ' || it == '(' || it == ')' }
