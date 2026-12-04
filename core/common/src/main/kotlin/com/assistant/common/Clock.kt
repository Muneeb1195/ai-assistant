package com.assistant.common

import java.time.Duration
import java.time.LocalDateTime

/**
 * The app's only access to wall-clock time.
 *
 * Injected rather than statically read because the router makes
 * **time-relative decisions** — "set an alarm for 7" resolves differently at
 * 6 am than at 8 pm. Every one of those decisions must be reproducible in a
 * unit test, which is impossible if the router calls `LocalDateTime.now()`
 * directly.
 */
fun interface Clock {
    fun now(): LocalDateTime

    companion object {
        val SYSTEM: Clock = Clock { LocalDateTime.now() }

        fun fixed(instant: LocalDateTime): Clock = Clock { instant }

        /** A clock advanced by a fixed step on every read; handy in tests. */
        class Mutable(private var current: LocalDateTime) : Clock {
            fun set(value: LocalDateTime) {
                current = value
            }

            fun advance(duration: Duration) {
                current = current.plus(duration)
            }

            override fun now(): LocalDateTime = current
        }
    }
}
