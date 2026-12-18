package com.example.weaknetlimiter

/** Thread-safe token bucket. Rate is bytes/second; capacity is one 512-byte quantum. */
class TokenBucket(bytesPerSecond: Long) {
    private var bytesPerSecond = bytesPerSecond.coerceAtLeast(1)
    private val quantum = 512L
    private var tokens = quantum.toDouble()
    private var lastNanos = System.nanoTime()
    @Volatile var blocked: Boolean = false

    @Synchronized
    fun setRate(bytesPerSecond: Long) {
        this.bytesPerSecond = bytesPerSecond.coerceAtLeast(1)
        tokens = quantum.toDouble(); lastNanos = System.nanoTime()
    }

    /** Blocks until the requested bytes are allowed, in 512-byte chunks. */
    fun awaitPermit(size: Int) {
        var remaining = size.coerceAtLeast(0)
        while (remaining > 0) {
            if (blocked) return
            val chunk = minOf(remaining, quantum.toInt())
            val waitMs = takePermit(chunk)
            if (waitMs < 0) return
            if (waitMs > 0) {
                try {
                    Thread.sleep(waitMs)
                } catch (_: InterruptedException) {
                    return
                }
            } else {
                remaining -= chunk
            }
        }
    }

    @Synchronized
    private fun takePermit(size: Int): Long {
        if (blocked) return -1
        val now = System.nanoTime()
        val elapsedNanos = (now - lastNanos).coerceAtLeast(0L)
        tokens = (tokens + elapsedNanos / 1_000_000_000.0 * bytesPerSecond)
            .coerceAtMost(quantum.toDouble())
        lastNanos = now
        if (tokens >= size) {
            tokens -= size
            return 0
        }
        val missing = size - tokens
        val waitNanos = kotlin.math.ceil(missing * 1_000_000_000.0 / bytesPerSecond).toLong()
        return (waitNanos / 1_000_000L).coerceAtLeast(1L)
    }

    @Synchronized fun wake() { /* sleep-based waits observe blocked on their next iteration */ }
}
