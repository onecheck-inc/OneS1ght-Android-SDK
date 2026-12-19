package co.onecheck.ones1ght.android.ble.tracking

import kotlin.math.pow
import kotlin.math.sqrt

internal class RssiWindow(
    private val walkWindowMs: Long = WALK_WINDOW_MS,
    private val walkHalfLifeMs: Double = WALK_HALF_LIFE_MS
) {
    companion object {
        const val KEEP_MS = 5_000L

        const val WALK_WINDOW_MS = 1_000L
        const val WALK_HALF_LIFE_MS = 300.0

        const val SPARSE_TIER1_WALK_WINDOW_MS = 2_500L
        const val SPARSE_TIER1_WALK_HALF_LIFE_MS = 900.0

        const val SPARSE_WALK_WINDOW_MS = 4_500L
        const val SPARSE_WALK_HALF_LIFE_MS = 1_500.0
        const val STILL_WINDOW_MS = 4_500L
        const val STILL_MIN_WINDOW_MS = 2_000L

        const val SPREAD_WINDOW_MS = 3_500L
        const val SPREAD_MIN_PACKETS = 3
    }

    private val times = ArrayDeque<Long>()
    private val values = ArrayDeque<Int>()

    @Volatile
    var lastSeenMs: Long = 0L
        private set

    @Volatile
    var lastRssi: Int = 0
        private set

    @Synchronized
    fun add(timeMs: Long, rssi: Int) {
        times.addLast(timeMs)
        values.addLast(rssi)
        if (timeMs > lastSeenMs) {
            lastSeenMs = timeMs
            lastRssi = rssi
        }
        prune(timeMs)
    }

    private fun prune(nowMs: Long) {
        while (times.isNotEmpty() && nowMs - times.first() > KEEP_MS) {
            times.removeFirst()
            values.removeFirst()
        }
    }

    @Synchronized
    fun clear() {
        times.clear()
        values.clear()
        lastSeenMs = 0L
    }

    @Synchronized
    fun estimate(nowMs: Long, stationary: Boolean, stationarySinceMs: Long = 0L): Double? {
        prune(nowMs)
        if (!stationary) return decayedTrimmedMean(nowMs)
        val sinceStill = if (stationarySinceMs > 0L) nowMs - stationarySinceMs else STILL_WINDOW_MS
        val window = sinceStill.coerceIn(STILL_MIN_WINDOW_MS, STILL_WINDOW_MS)
        return median(nowMs, window)
    }

    class Stats(val used: Int, val kept: Int, val meanIntervalMs: Double)

    @Synchronized
    fun stats(nowMs: Long, stationary: Boolean, stationarySinceMs: Long = 0L): Stats {
        prune(nowMs)
        val window = if (!stationary) walkWindowMs else {
            val sinceStill = if (stationarySinceMs > 0L) nowMs - stationarySinceMs else STILL_WINDOW_MS
            sinceStill.coerceIn(STILL_MIN_WINDOW_MS, STILL_WINDOW_MS)
        }
        var used = 0
        for (i in times.indices) if (nowMs - times[i] <= window) used++
        val n = times.size
        val interval = if (n >= 2) (times.last() - times.first()).toDouble() / (n - 1) else -1.0
        return Stats(used, n, interval)
    }

    @Synchronized
    fun spread(nowMs: Long): Double {
        prune(nowMs)
        var cnt = 0
        var sum = 0.0
        for (i in times.indices) if (nowMs - times[i] <= SPREAD_WINDOW_MS) {
            cnt++
            sum += values[i]
        }
        if (cnt < SPREAD_MIN_PACKETS) return 0.0
        val mean = sum / cnt
        var sq = 0.0
        for (i in times.indices) if (nowMs - times[i] <= SPREAD_WINDOW_MS) {
            val d = values[i] - mean
            sq += d * d
        }
        return sqrt(sq / cnt)
    }

    @Synchronized
    fun rawRecentMean(nowMs: Long, windowMs: Long = walkWindowMs): Double? {
        prune(nowMs)
        var sum = 0.0
        var cnt = 0
        for (i in times.indices) {
            if (nowMs - times[i] <= windowMs) {
                sum += values[i]
                cnt++
            }
        }
        return if (cnt > 0) sum / cnt else null
    }

    private fun median(nowMs: Long, windowMs: Long): Double? {
        val xs = ArrayList<Int>()
        for (i in times.indices) if (nowMs - times[i] <= windowMs) xs.add(values[i])
        if (xs.isEmpty()) return null
        xs.sort()
        val m = xs.size / 2
        return if (xs.size % 2 == 1) xs[m].toDouble() else (xs[m - 1] + xs[m]) / 2.0
    }

    private fun decayedTrimmedMean(nowMs: Long): Double? {
        val idx = ArrayList<Int>()
        for (i in times.indices) if (nowMs - times[i] <= walkWindowMs) idx.add(i)
        if (idx.isEmpty()) return null
        if (idx.size == 3) {
            val a = values[idx[0]]
            val b = values[idx[1]]
            val c = values[idx[2]]
            if (maxOf(a, b, c) - minOf(a, b, c) > 12) {
                return (a + b + c - maxOf(a, b, c) - minOf(a, b, c)).toDouble()
            }
        }
        var skipMax = -1
        var skipMin = -1
        if (idx.size >= 4) {
            skipMax = idx.maxBy { values[it] }
            skipMin = idx.filter { it != skipMax }.minBy { values[it] }
        }
        var w = 0.0
        var s = 0.0
        for (i in idx) {
            if (i == skipMax || i == skipMin) continue
            val age = (nowMs - times[i]).coerceAtLeast(0L).toDouble()
            val wi = 0.5.pow(age / walkHalfLifeMs)
            w += wi
            s += wi * values[i]
        }
        return if (w > 0) s / w else null
    }
}
