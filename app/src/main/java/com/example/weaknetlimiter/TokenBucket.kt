package com.example.weaknetlimiter

import kotlin.math.max

/** Thread-safe token bucket. Rate is bytes/second; capacity is one 512-byte quantum. */
class TokenBucket(private var bytesPerSecond: Long) {
    private val quantum = 512L
    private var tokens = quantum.toDouble()
    private var lastNanos = System.nanoTime()
    @Volatile var blocked: Boolean = false

    @Synchronized fun setRate(bytesPerSecond: Long) {
        this.bytesPerSecond = bytesPerSecond.coerceAtLeast(1)
        tokens = quantum.toDouble(); lastNanos = System.nanoTime()
    }

    /** Blocks until one <=512-byte chunk is allowed, or returns false when momentarily blocked. */
    @Synchronized fun awaitPermit(size: Int) {
        while (true) {
            if (blocked) return
            val now = System.nanoTime()
            val elapsed = max(0L, now - lastNanos) / 1_000_000_000.0
            tokens = (tokens + elapsed * bytesPerSecond).coerceAtMost(quantum.toDouble())
            lastNanos = now
            if (tokens >= size) { tokens -= size; return }
            val missing = size - tokens
            val sleepMs = (missing / bytesPerSecond * 1000.0).toLong().coerceAtLeast(1)
            try { Thread.sleep(sleepMs) } catch (_: InterruptedException) { return }
        }
    }

    @Synchronized fun wake() { /* sleep-based waits observe blocked on their next iteration */ }
}
