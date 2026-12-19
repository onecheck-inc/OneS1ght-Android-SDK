package co.onecheck.ones1ght.android.ble

//
//  BleFloorDetector.kt
//  들린 등록 기기의 세기로 「지금 어느 층인가」를 고른다.
//
//  · 층 점수 = 그 층 기기마다 (최근 3초에 가장 세게 들린 세기를 0~1 로 바꾼 값)의 합.
//    -100 dBm 이하는 0, -40 dBm 이상은 1 이다 — 가까운 기기 한 대가 먼 기기 여러 대보다 무겁다.
//  · 1등 층의 점수가 [MIN_SCORE] 이상이고 2등의 [WIN_RATIO] 배 이상인 판정이 [WIN_STREAK] 번 이어지면 그 층이다.
//    다른 층으로 바뀔 때도 같은 조건이라, 층 경계에서 한두 번 튀는 것으로는 바뀌지 않는다.
//  · 잡은 층의 기기가 [LOST_AFTER_MS] 동안 하나도 안 들리면 층을 잃은 것으로 본다.
//
//  규칙과 숫자는 Android·iOS 공통이다. 시계는 밖에서 받는다(상태만 든다 — JVM 테스트로 그대로 돈다).
//

/**
 * @param anchorCounts 층마다 등록된 기기 수. 층 번호·기기 번호는 [BleAnchorMatcher.Hit] 와 같다.
 */
internal class BleFloorDetector(anchorCounts: IntArray) {

    private val floorCount = anchorCounts.size

    // 기기마다 0.5초 칸 6개(= 3초)에 그 칸에서 가장 센 세기를 둔다.
    private val bucketMax = Array(floorCount) { f -> Array(anchorCounts[f]) { IntArray(BUCKETS) } }
    private val bucketId = Array(floorCount) { f -> Array(anchorCounts[f]) { LongArray(BUCKETS) { Long.MIN_VALUE } } }
    private val lastHeardMs = LongArray(floorCount) { Long.MIN_VALUE }
    private val scores = DoubleArray(floorCount)

    private var candidate = NONE
    private var streak = 0

    /** 지금 층 번호. 없으면 [NONE]. */
    var current: Int = NONE
        private set

    /** 등록 기기가 들렸다. */
    fun onHit(floor: Int, anchor: Int, rssi: Int, nowMs: Long) {
        if (floor !in 0 until floorCount || anchor !in bucketMax[floor].indices) return
        val id = Math.floorDiv(nowMs, BUCKET_MS)
        val slot = Math.floorMod(id, BUCKETS.toLong()).toInt()
        val ids = bucketId[floor][anchor]
        val maxes = bucketMax[floor][anchor]
        if (ids[slot] != id) {
            ids[slot] = id
            maxes[slot] = rssi
        } else if (rssi > maxes[slot]) {
            maxes[slot] = rssi
        }
        lastHeardMs[floor] = nowMs
    }

    /** 점수를 다시 매기고 층을 고른다 — [EVALUATE_EVERY_MS] 마다 부른다. @return 지금 층 번호([NONE] = 없음) */
    fun evaluate(nowMs: Long): Int {
        val nowId = Math.floorDiv(nowMs, BUCKET_MS)
        var best = NONE
        var bestScore = 0.0
        var secondScore = 0.0
        for (f in 0 until floorCount) {
            var sum = 0.0
            for (a in bucketMax[f].indices) {
                var strongest = Int.MIN_VALUE
                for (slot in 0 until BUCKETS) {
                    val id = bucketId[f][a][slot]
                    if (id > nowId - BUCKETS && id <= nowId && bucketMax[f][a][slot] > strongest) {
                        strongest = bucketMax[f][a][slot]
                    }
                }
                if (strongest != Int.MIN_VALUE) sum += ((strongest - RSSI_ZERO) / RSSI_SPAN).coerceIn(0.0, 1.0)
            }
            scores[f] = sum
            if (best == NONE || sum > bestScore) {
                if (best != NONE) secondScore = bestScore
                best = f
                bestScore = sum
            } else if (sum > secondScore) {
                secondScore = sum
            }
        }

        if (best != NONE && bestScore >= MIN_SCORE && bestScore >= WIN_RATIO * secondScore) {
            if (candidate == best) streak += 1 else { candidate = best; streak = 1 }
            if (streak >= WIN_STREAK) current = best
        } else {
            candidate = NONE
            streak = 0
        }

        if (current != NONE && nowMs - lastHeardMs[current] >= LOST_AFTER_MS) current = NONE
        return current
    }

    /** 마지막 [evaluate] 때 그 층의 점수. */
    fun scoreOf(floor: Int): Double = scores.getOrElse(floor) { 0.0 }

    internal companion object {
        const val NONE: Int = -1

        /** 점수를 다시 매기는 간격. */
        const val EVALUATE_EVERY_MS: Long = 500L

        const val RSSI_ZERO: Double = -100.0
        const val RSSI_SPAN: Double = 60.0

        /** 1등 층이 넘어야 하는 점수 — 약한 기기 한 대(예: -70 dBm = 0.5)만으로는 정하지 않는다. */
        const val MIN_SCORE: Double = 0.8

        /** 1등이 2등의 몇 배여야 하는가. */
        const val WIN_RATIO: Double = 1.5

        /** 같은 층이 몇 번 이어서 이겨야 하는가. */
        const val WIN_STREAK: Int = 2

        /** 잡은 층의 기기가 이만큼 안 들리면 층을 잃었다. */
        const val LOST_AFTER_MS: Long = 20_000L

        private const val BUCKET_MS = 500L
        private const val BUCKETS = 6
    }
}
