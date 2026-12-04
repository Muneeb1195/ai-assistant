package com.assistant.model

/**
 * An absolute wall-clock time of day.
 *
 * Time-of-day, not an instant: the caller lands this on a real date. [dayOffset]
 * carries the relative day the user asked about (0 = today, 1 = tomorrow), which
 * is how "wake me up at 7 tomorrow" survives a parse that happens before dawn.
 */
@kotlinx.serialization.Serializable
data class TimePoint(
    val hour: Int,
    val minute: Int = 0,
    val second: Int = 0,
    val dayOffset: Int = 0,
) {
    init {
        require(hour in 0..23) { "hour out of range: $hour" }
        require(minute in 0..59) { "minute out of range: $minute" }
        require(second in 0..59) { "second out of range: $second" }
        require(dayOffset >= 0) { "dayOffset must be non-negative: $dayOffset" }
    }

    /** Total minutes since midnight, handy for comparisons and display. */
    val minutesOfDay: Int get() = hour * 60 + minute

    /** `false` when the value lands strictly after noon. */
    val isAm: Boolean get() = hour < 12

    override fun toString(): String {
        val h = when {
            hour == 0 -> 12
            hour > 12 -> hour - 12
            else -> hour
        }
        val suffix = if (hour < 12) "am" else "pm"
        val day = if (dayOffset == 0) "" else " (+${dayOffset}d)"
        return if (minute == 0) "$h$suffix$day" else "$h:%${minute.toString().padStart(2, '0')}$suffix$day"
    }

    companion object {
        val NOON = TimePoint(12, 0)
        val MIDNIGHT = TimePoint(0, 0)

        fun of(hour24: Int, minute: Int = 0): TimePoint = TimePoint(hour24, minute)
    }
}
