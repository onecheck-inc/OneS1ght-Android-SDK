package co.onecheck.ones1ght.android.ble.tracking

internal class BleScanWatchdog {
    companion object {
        const val STALL_MS = 5_000L
        const val MIN_RESTART_INTERVAL_MS = 10_000L
        const val MAX_RESTART_INTERVAL_MS = 60_000L

        const val REFRESH_FORCE_AFTER_MS = 180_000L
    }

    private var intervalMs = MIN_RESTART_INTERVAL_MS

    var restarts = 0
        private set

    var refreshes = 0
        private set

    fun reset() {
        intervalMs = MIN_RESTART_INTERVAL_MS
        restarts = 0
        refreshes = 0
    }

    fun shouldRefresh(nowMs: Long, scanStartedMs: Long): Boolean {
        val age = nowMs - scanStartedMs
        if (age >= REFRESH_FORCE_AFTER_MS) {
            refreshes++
            return true
        }
        return false
    }

    fun shouldRestart(nowMs: Long, lastAnchorPacketMs: Long, scanStartedMs: Long): Boolean {
        val heardSinceStart = lastAnchorPacketMs >= scanStartedMs

        if (heardSinceStart && nowMs - lastAnchorPacketMs < STALL_MS) {
            intervalMs = MIN_RESTART_INTERVAL_MS
            return false
        }
        val silentSince = maxOf(lastAnchorPacketMs, scanStartedMs)
        if (nowMs - silentSince < STALL_MS) return false
        if (nowMs - scanStartedMs < intervalMs) return false
        restarts++
        intervalMs = (intervalMs * 2).coerceAtMost(MAX_RESTART_INTERVAL_MS)
        return true
    }
}
