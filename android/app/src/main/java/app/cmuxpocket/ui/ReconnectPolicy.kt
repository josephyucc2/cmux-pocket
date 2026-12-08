package app.cmuxpocket.ui

/** Backoff for reconnecting. There is no last attempt: the app keeps trying every 30 s. */
object ReconnectPolicy {
    /** A rejected token rarely fixes itself, so those retries start at the slowest step. */
    const val slowestAttempt = 5

    fun delayMillis(attempt: Int): Long {
        require(attempt >= 0) { "attempt must be non-negative" }
        return when (attempt) {
            0 -> 1_000L
            1 -> 2_000L
            2 -> 4_000L
            3 -> 8_000L
            4 -> 15_000L
            else -> 30_000L
        }
    }
}

/** Shown while the app is getting the connection back. [retryAtNanos] (System.nanoTime) is null during an attempt. */
data class ReconnectState(val retryAtNanos: Long?, val authRejected: Boolean = false)
