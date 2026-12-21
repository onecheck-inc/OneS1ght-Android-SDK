package co.onecheck.ones1ght.android.ble

//
//  BleFloorDetector.kt
//  들린 등록 기기의 세기로 「지금 어느 층인가」를 고른다.
//
//  · 세기 값 = 최근 3초에 가장 세게 들린 세기를 0~1 로 바꾼 것. -100 dBm 이하는 0, -40 dBm 이상은 1 이다.
//  · **마스터가 먼저다**(2026-12-19 사용자: 층마다 BLE 기기 하나를 마스터로 지정 — 들어오면 자동으로 수신).
//    이번 판정에서 들리는 층(합 점수 > 0)이 모두 마스터를 가졌고, 어느 층 마스터든 [MIN_MASTER_SCORE] 이상으로 들리면
//    층 점수 = 그 층 마스터의 세기 값이다. 그렇지 않을 때(마스터 없는 층이 하나라도 들린다 · 마스터가 멀다)는
//    층 점수 = 그 층 기기들 세기 값의 합(예전 규칙)으로 고른다.
//    ⚠️ 합 규칙은 등록 기기가 많은 층으로 쏠린다 — 내 층 2대 -62 dBm(1.27점)보다 위층 8대 -85 dBm(2.0점)이 이긴다.
//       마스터는 층마다 한 대라 그 쏠림이 없다.
//  · 1등 층의 점수가 최소 점수(마스터 [MIN_MASTER_SCORE] · 합 [MIN_SCORE]) 이상이고 2등의 [WIN_RATIO] 배 이상인 판정이
//    [WIN_STREAK] 번 이어지면 그 층이다. 다른 층으로 바뀔 때도 같은 조건이라, 층 경계에서 한두 번 튀는 것으로는 바뀌지 않는다.
//  · 잡은 층의 기기가 [LOST_AFTER_MS] 동안 하나도 안 들리면 층을 잃은 것으로 본다.
//
//  규칙과 숫자는 Android·iOS 공통이다. 시계는 밖에서 받는다(상태만 든다 — JVM 테스트로 그대로 돈다).
//

/**
 * @param anchorCounts 층마다 등록된 기기 수. 층 번호·기기 번호는 [BleAnchorMatcher.Hit] 와 같다.
 * @param masters 층마다 마스터 기기의 번호(그 층 안의 순서). 마스터가 없는 층은 -1.
 */
internal class BleFloorDetector(anchorCounts: IntArray, private val masters: IntArray = IntArray(anchorCounts.size) { NONE }) {

    private val floorCount = anchorCounts.size

    // 기기마다 0.5초 칸 6개(= 3초)에 그 칸에서 가장 센 세기를 둔다.
    private val bucketMax = Array(floorCount) { f -> Array(anchorCounts[f]) { IntArray(BUCKETS) } }
    private val bucketId = Array(floorCount) { f -> Array(anchorCounts[f]) { LongArray(BUCKETS) { Long.MIN_VALUE } } }
    private val lastHeardMs = LongArray(floorCount) { Long.MIN_VALUE }
    private val scores = DoubleArray(floorCount)
    private val sumScores = DoubleArray(floorCount)
    private val masterScores = DoubleArray(floorCount)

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
        var strongestMaster = 0.0
        var heardFloorWithoutMaster = false
        for (f in 0 until floorCount) {
            var sum = 0.0
            for (a in bucketMax[f].indices) sum += strength(f, a, nowId)
            sumScores[f] = sum
            val m = masters.getOrElse(f) { NONE }
            val hasMaster = m in bucketMax[f].indices
            masterScores[f] = if (hasMaster) strength(f, m, nowId) else 0.0
            if (masterScores[f] > strongestMaster) strongestMaster = masterScores[f]
            if (sum > 0.0 && !hasMaster) heardFloorWithoutMaster = true
        }
        // 들리는 층(합 점수 > 0)이 모두 마스터를 가졌고 마스터가 충분히 세게 들리면 마스터끼리 겨룬다. 아니면 예전처럼
        // 층마다 합으로 겨룬다 —
        // · 바닥 너머로 약하게 새는 다른 층 마스터 하나 때문에 층을 못 정하는 일이 없게.
        // · 마스터를 일부 층에만 정했을 때, 마스터 없는 층은 마스터 점수가 늘 0 이라 그 층에 서 있어도 절대 못 고르는 일이
        //   없게(리뷰 ④ — 1층 마스터 없음·기기 8대 세게, 2층 마스터 -80 dBm 이면 2층으로 갔다).
        byMaster = !heardFloorWithoutMaster && strongestMaster >= MIN_MASTER_SCORE
        val source = if (byMaster) masterScores else sumScores
        val minScore = if (byMaster) MIN_MASTER_SCORE else MIN_SCORE
        var best = NONE
        var bestScore = 0.0
        var secondScore = 0.0
        for (f in 0 until floorCount) {
            val v = source[f]
            scores[f] = v
            if (best == NONE || v > bestScore) {
                if (best != NONE) secondScore = bestScore
                best = f
                bestScore = v
            } else if (v > secondScore) {
                secondScore = v
            }
        }

        if (best != NONE && bestScore >= minScore && bestScore >= WIN_RATIO * secondScore) {
            if (candidate == best) streak += 1 else { candidate = best; streak = 1 }
            if (streak >= WIN_STREAK) current = best
        } else {
            candidate = NONE
            streak = 0
        }

        if (current != NONE && nowMs - lastHeardMs[current] >= LOST_AFTER_MS) current = NONE
        return current
    }

    /**
     * 등록 목록이 바뀌었다(콘솔에서 기기 추가·수정·삭제·마스터 변경) — 스캔을 끊지 않고 판정기를 새로 만들 때, 남은 기기의
     * 최근 세기와 층 판정 상태(지금 층·이어 이긴 횟수)를 새 번호로 옮긴다. 옮기지 않으면 판정이 처음부터 다시 쌓이는 1초 남짓 동안
     * 잡은 층을 잃은 것으로 보인다. 마스터는 새 목록의 것을 쓴다 — 다음 [evaluate] 부터 바뀐 마스터로 고른다.
     *
     * @param old 바뀌기 전 판정기.
     * @param floorOf 새 층 번호마다 옛 층 번호(새로 생긴 층은 [NONE]).
     * @param anchorOf 새 층의 기기 번호마다 옛 기기 번호(새로 생긴 기기는 [NONE]).
     */
    fun carryOver(old: BleFloorDetector, floorOf: IntArray, anchorOf: Array<IntArray>) {
        val newFloorOf = HashMap<Int, Int>() // 옛 층 → 새 층
        for (f in 0 until floorCount) {
            val o = floorOf.getOrElse(f) { NONE }
            if (o < 0 || o >= old.floorCount) continue
            newFloorOf[o] = f
            lastHeardMs[f] = old.lastHeardMs[o]
            val row = anchorOf.getOrElse(f) { IntArray(0) }
            for (a in bucketMax[f].indices) {
                val oa = row.getOrElse(a) { NONE }
                if (oa < 0 || oa >= old.bucketMax[o].size) continue
                old.bucketMax[o][oa].copyInto(bucketMax[f][a])
                old.bucketId[o][oa].copyInto(bucketId[f][a])
            }
        }
        current = newFloorOf[old.current] ?: NONE
        candidate = newFloorOf[old.candidate] ?: NONE
        streak = if (candidate == NONE) 0 else old.streak
    }

    /** 이 기기의 최근 3초 가장 센 세기를 0~1 로. 안 들렸으면 0. */
    private fun strength(f: Int, a: Int, nowId: Long): Double {
        var strongest = Int.MIN_VALUE
        for (slot in 0 until BUCKETS) {
            val id = bucketId[f][a][slot]
            if (id > nowId - BUCKETS && id <= nowId && bucketMax[f][a][slot] > strongest) {
                strongest = bucketMax[f][a][slot]
            }
        }
        if (strongest == Int.MIN_VALUE) return 0.0
        return ((strongest - RSSI_ZERO) / RSSI_SPAN).coerceIn(0.0, 1.0)
    }

    /** 마지막 [evaluate] 가 마스터끼리 겨뤘는가(아니면 기기 합). */
    var byMaster: Boolean = false
        private set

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

        /**
         * 마스터로 고를 때 1등 마스터가 넘어야 하는 세기 값 — -82 dBm(0.3). 같은 층에서는 보통 이보다 세고,
         * 바닥·천장 너머 마스터는 대개 이보다 약하다. 2등의 [WIN_RATIO] 배 조건이 같이 걸린다.
         */
        const val MIN_MASTER_SCORE: Double = 0.3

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
