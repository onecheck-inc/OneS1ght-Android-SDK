package co.onecheck.ones1ght.android.ble.tracking

internal class BleCoexGuard(
    private val anchorCount: Int,

    private val deviceOf: IntArray = IntArray(anchorCount) { it },
    private val ownBlankMs: Long = OWN_SCAN_BLANK_MS,
    private val sink: (anchorIndex: Int, timeMs: Long, rssi: Int) -> Unit
) {
    companion object {
        const val OWN_SCAN_BLANK_MS = 1_700L

        const val OWN_SCAN_GUARD_MS = 2_600L

        const val JUMP_DB = 15.0

        const val STRONG_DBM = -49

        const val BASELINE_PACKETS = 3
        const val BASELINE_KEEP_MS = 3_000L

        const val HOLD_MS = 1_700L
        const val EXTERNAL_BLANK_MS = 1_700L

        const val POST_BURST_MS = 1_000L

        const val FLUSH_SLACK_MS = 300L

        fun deviceGroups(index: RadioMapIndex): IntArray {
            val n = index.anchorCount
            val parent = IntArray(n) { it }
            fun find(x: Int): Int {
                var r = x
                while (parent[r] != r) r = parent[r]
                return r
            }
            val byLabel = HashMap<String, Int>()
            for (a in index.anchors) {
                byLabel[a.mac] = a.index
                if (a.name != "N/A" && a.name.isNotBlank()) byLabel[a.name] = a.index
            }
            for (c in index.correlations) {
                if (!c.downWeighted) continue
                val a = byLabel[c.nameA] ?: continue
                val b = byLabel[c.nameB] ?: continue
                parent[find(a)] = find(b)
            }
            return IntArray(n) { find(it) }
        }
    }

    private val recentT = Array(anchorCount) { LongArray(BASELINE_PACKETS) }
    private val recentV = Array(anchorCount) { IntArray(BASELINE_PACKETS) }
    private val recentN = IntArray(anchorCount)
    private val pendT = Array(anchorCount) { ArrayList<Long>(8) }
    private val pendV = Array(anchorCount) { ArrayList<Int>(8) }

    private val holdRef = DoubleArray(anchorCount) { Double.NaN }
    private val droppedInBurst = BooleanArray(anchorCount)

    private var ownScanAtMs = 0L
    private var burstUntilMs = 0L

    @Volatile
    var ownBlankDropped = 0L
        private set

    @Volatile
    var spikeDropped = 0L
        private set

    @Volatile
    var externalBursts = 0
        private set

    @Volatile
    var heldReleased = 0L
        private set

    @Synchronized
    fun reset() {
        for (i in 0 until anchorCount) {
            recentN[i] = 0
            pendT[i].clear()
            pendV[i].clear()
            holdRef[i] = Double.NaN
            droppedInBurst[i] = false
        }
        ownScanAtMs = 0L
        burstUntilMs = 0L
        ownBlankDropped = 0L
        spikeDropped = 0L
        externalBursts = 0
        heldReleased = 0L
    }

    @Synchronized
    fun onOwnScanStarted(timeMs: Long) {
        ownScanAtMs = timeMs
        burstUntilMs = maxOf(burstUntilMs, timeMs + OWN_SCAN_GUARD_MS)

        for (ai in 0 until anchorCount) {
            if (pendT[ai].isEmpty()) continue
            spikeDropped += pendT[ai].size
            pendT[ai].clear()
            pendV[ai].clear()
            droppedInBurst[ai] = true
        }
    }

    @Synchronized
    fun inOwnBlank(nowMs: Long): Boolean {
        val own = ownScanAtMs
        return own > 0L && nowMs >= own && nowMs - own < ownBlankMs
    }

    @Synchronized
    fun flush(nowMs: Long) = releaseExpired(nowMs - FLUSH_SLACK_MS)

    @Synchronized
    fun onPacket(ai: Int, timeMs: Long, rssi: Int) {
        if (ai !in 0 until anchorCount) return
        val own = ownScanAtMs
        if (own > 0L && timeMs >= own && timeMs - own < ownBlankMs) {
            ownBlankDropped++
            return
        }
        releaseExpired(timeMs)

        if (timeMs < burstUntilMs) {
            val ref = if (!holdRef[ai].isNaN()) holdRef[ai] else baseline(ai, timeMs)
            if (isSpike(rssi, ref)) {
                holdRef[ai] = ref
                droppedInBurst[ai] = true
                spikeDropped++
                return
            }

            holdRef[ai] = Double.NaN
            droppedInBurst[ai] = false
            accept(ai, timeMs, rssi)
            return
        }

        if (droppedInBurst[ai]) {
            droppedInBurst[ai] = false
            val ref = holdRef[ai]
            holdRef[ai] = Double.NaN
            if (timeMs - burstUntilMs < POST_BURST_MS && isSpike(rssi, ref)) {
                recentN[ai] = 0
                accept(ai, timeMs, rssi)
                return
            }
        }

        if (pendT[ai].isNotEmpty()) {
            if (isSpike(rssi, holdRef[ai])) {
                pendT[ai].add(timeMs)
                pendV[ai].add(rssi)
                confirmBurstIfPaired(ai)
                return
            }

            spikeDropped += pendT[ai].size
            pendT[ai].clear()
            pendV[ai].clear()
            holdRef[ai] = Double.NaN
            accept(ai, timeMs, rssi)
            return
        }

        val ref = baseline(ai, timeMs)
        if (isSpike(rssi, ref)) {
            holdRef[ai] = ref
            pendT[ai].add(timeMs)
            pendV[ai].add(rssi)
            confirmBurstIfPaired(ai)
            return
        }
        accept(ai, timeMs, rssi)
    }

    private fun isSpike(rssi: Int, ref: Double): Boolean = !ref.isNaN() && rssi >= STRONG_DBM && rssi - ref >= JUMP_DB

    private fun baseline(ai: Int, timeMs: Long): Double {
        val n = recentN[ai]
        if (n == 0) return Double.NaN
        val ts = recentT[ai]
        val vs = recentV[ai]
        var a = 0
        var b = 0
        var c = 0
        var k = 0
        var last = 0
        for (i in 0 until n) {
            if (timeMs - ts[i] > BASELINE_KEEP_MS) continue
            when (k) {
                0 -> a = vs[i]
                1 -> b = vs[i]
                else -> c = vs[i]
            }
            last = vs[i]
            k++
        }
        val median = when (k) {
            0 -> return Double.NaN
            1 -> a.toDouble()
            2 -> (a + b) / 2.0
            else -> (a + b + c - maxOf(a, b, c) - minOf(a, b, c)).toDouble()
        }
        return maxOf(last.toDouble(), median)
    }

    private fun accept(ai: Int, timeMs: Long, rssi: Int) {
        val ts = recentT[ai]
        val vs = recentV[ai]
        if (recentN[ai] == BASELINE_PACKETS) {
            for (i in 1 until BASELINE_PACKETS) {
                ts[i - 1] = ts[i]
                vs[i - 1] = vs[i]
            }
            recentN[ai]--
        }
        ts[recentN[ai]] = timeMs
        vs[recentN[ai]] = rssi
        recentN[ai]++
        sink(ai, timeMs, rssi)
    }

    private fun confirmBurstIfPaired(ai: Int) {
        var paired = false
        for (b in 0 until anchorCount) {
            if (b != ai && pendT[b].isNotEmpty() && deviceOf[b] != deviceOf[ai]) {
                paired = true
                break
            }
        }
        if (!paired) return
        var first = Long.MAX_VALUE
        for (b in 0 until anchorCount) if (pendT[b].isNotEmpty()) first = minOf(first, pendT[b][0])
        burstUntilMs = maxOf(burstUntilMs, first + EXTERNAL_BLANK_MS)
        externalBursts++
        for (b in 0 until anchorCount) {
            if (pendT[b].isEmpty()) continue
            spikeDropped += pendT[b].size
            pendT[b].clear()
            pendV[b].clear()
            droppedInBurst[b] = true
        }
    }

    private fun releaseExpired(timeMs: Long) {
        for (ai in 0 until anchorCount) {
            val pt = pendT[ai]
            if (pt.isEmpty() || timeMs - pt[0] < HOLD_MS) continue
            val pv = pendV[ai]
            recentN[ai] = 0
            holdRef[ai] = Double.NaN
            heldReleased += pt.size
            for (i in pt.indices) accept(ai, pt[i], pv[i])
            pt.clear()
            pv.clear()
        }
    }
}
