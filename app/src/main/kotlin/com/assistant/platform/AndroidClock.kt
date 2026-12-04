package com.assistant.platform

import com.assistant.common.Clock
import java.time.LocalDateTime

/**
 * The real wall clock.
 *
 * Lives in `:app` because it is the one Clock implementation that must never be
 * used by a test — every pure-JVM test passes `Clock.fixed(...)`, and putting the
 * system clock on the same classpath as those tests is an invitation to forget.
 */
object AndroidClock : Clock {
    override fun now(): LocalDateTime = LocalDateTime.now()
}
