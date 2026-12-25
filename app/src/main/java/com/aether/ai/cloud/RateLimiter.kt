package com.aether.ai.cloud

import android.os.SystemClock
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Shared sliding-window limiter for NVIDIA requests. Every chat turn, memory
 * extraction and probe goes through the same instance, so the configured RPM
 * (35 by default) holds across the whole app.
 */
class RateLimiter(permitsPerMinute: Int = DEFAULT_RPM) {
    companion object {
        const val DEFAULT_RPM = 35
        private const val WINDOW_MS = 60_000L
    }

    private val mutex = Mutex()
    private val stamps = ArrayDeque<Long>()
    private var blockedUntil = 0L

    @Volatile
    var permitsPerMinute: Int = permitsPerMinute.coerceIn(1, 600)

    /** Suspends until a request fits the window, then records it. */
    suspend fun acquire() {
        while (true) {
            val wait = mutex.withLock {
                val now = SystemClock.elapsedRealtime()
                while (stamps.isNotEmpty() && now - stamps.first() >= WINDOW_MS) stamps.removeFirst()
                val blocked = blockedUntil - now
                when {
                    blocked > 0 -> blocked
                    stamps.size < permitsPerMinute -> {
                        stamps.addLast(now)
                        return
                    }
                    else -> WINDOW_MS - (now - stamps.first()) + 20
                }
            }
            delay(wait.coerceIn(20, WINDOW_MS))
        }
    }

    /** Holds every caller back after a 429, honouring Retry-After when supplied. */
    suspend fun penalize(millis: Long) {
        if (millis <= 0) return
        mutex.withLock {
            blockedUntil = maxOf(blockedUntil, SystemClock.elapsedRealtime() + millis)
        }
    }

    fun usedInWindow(): Int = stamps.size

    fun reset() {
        stamps.clear()
        blockedUntil = 0L
    }
}
