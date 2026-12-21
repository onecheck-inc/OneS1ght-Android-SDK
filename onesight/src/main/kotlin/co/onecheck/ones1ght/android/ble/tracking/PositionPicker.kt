package co.onecheck.ones1ght.android.ble.tracking

import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.ESTIMATE_TOP_K
import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.FAR_JUMP_RATIO_MOVING
import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.FAR_JUMP_RATIO_STILL
import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.LOW_CONF_THRESHOLD
import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.STILL_DEADBAND_M
import kotlin.math.abs
import kotlin.math.hypot

//
//  PositionPicker.kt
//  좌표 계산 3단계: 칸별 확률에서 위치 하나를 고르고, 점이 튀지 않게 다듬는다.
//
//  - 칸마다 둘레(estimateRadiusM) 확률을 더해 가장 큰 덩어리를 고른다.
//  - 지금 자리에서 멀리 떨어진 덩어리가 이기면 바로 옮기지 않는다. 몇 배 더 강한 상태가 몇 tick
//    이어져야 옮긴다(아주 멀면 더 까다롭게). 지금 자리가 약하면 바로 옮긴다.
//  - 고른 칸 둘레 상위 몇 칸의 가중 평균이 다듬기 전 좌표다. 점은 그쪽으로 한 tick 에 정해진 만큼만
//    다가간다. 서 있을 때는 아주 작은 차이는 무시하고, 멀고 약한 쪽은 헛것으로 보고 안 따라간다.
//

internal class PositionPicker(
    private val index: RadioMapIndex,
    private val graph: CellGraph,
    private val settings: GridHmmSettings,
    private val tuning: GridHmmTuning,
) {
    private val n = graph.n
    private val cx = graph.cx
    private val cy = graph.cy
    private val within = graph.withinEstimateRadius
    private val estimateRadiusM = graph.estimateRadiusM

    private val clusterMass = DoubleArray(n)
    private val clusterScore = DoubleArray(n)
    private val topScratch = IntArray(ESTIMATE_TOP_K)

    private var hasSmooth = false
    private var smoothX = 0.0
    private var smoothY = 0.0
    private var lastPeak = -1
    private var challengerPeak = -1
    private var challengerStreak = 0

    fun reset() {
        hasSmooth = false
        forgetPeak()
    }

    /** 고른 칸만 잊는다. 점 위치는 그대로 둔다. */
    fun forgetPeak() {
        lastPeak = -1
        challengerPeak = -1
        challengerStreak = 0
    }

    /** [obsUpdates] 는 신호를 반영한 횟수 — 0 이면 아직 위치를 모른다. */
    fun pick(belief: DoubleArray, bleUsed: Int, motion: MotionState, obsUpdates: Int): Estimate {
        val isStationary = motion == MotionState.STATIONARY

        var candPeak = 0
        var bestScore = -1.0
        for (i in 0 until n) {
            var m = 0.0
            for (j in within[i]) m += belief[j]
            clusterMass[i] = m
            clusterScore[i] = m
            if (m > bestScore + 1e-12 || (abs(m - bestScore) <= 1e-12 && belief[i] > belief[candPeak])) {
                bestScore = m
                candPeak = i
            }
        }
        if (!settings.tech6AntiJump) return pickRawPeak(belief, bleUsed, obsUpdates)

        val peak: Int
        if (lastPeak < 0) {
            peak = candPeak
            challengerPeak = -1
            challengerStreak = 0
        } else {
            val dPeak = hypot(cx[candPeak] - cx[lastPeak], cy[candPeak] - cy[lastPeak])
            if (dPeak <= estimateRadiusM) {
                peak = candPeak
                challengerPeak = -1
                challengerStreak = 0
            } else {
                val curMass = clusterMass[lastPeak]
                val curScore = clusterScore[lastPeak]
                val newScore = clusterScore[candPeak]

                val lowConf = curMass < LOW_CONF_THRESHOLD
                val longJump = dPeak > tuning.farJumpLongDistM
                val reqRatio = when {
                    lowConf -> 1.15
                    longJump -> if (isStationary) tuning.farJumpLongRatioStill else tuning.farJumpLongRatioMoving
                    isStationary -> FAR_JUMP_RATIO_STILL
                    else -> FAR_JUMP_RATIO_MOVING
                }
                val reqStreak = when {
                    lowConf -> 1
                    longJump -> if (isStationary) tuning.farJumpLongStreakStill else tuning.farJumpLongStreakMoving
                    isStationary -> tuning.farJumpStreakStill
                    else -> tuning.farJumpStreakMoving
                }
                if (newScore >= curScore * reqRatio) {
                    if (challengerPeak >= 0 &&
                        hypot(cx[candPeak] - cx[challengerPeak], cy[candPeak] - cy[challengerPeak]) <= estimateRadiusM
                    ) {
                        challengerStreak++
                    } else {
                        challengerPeak = candPeak
                        challengerStreak = 1
                    }
                    if (challengerStreak >= reqStreak) {
                        peak = candPeak
                        challengerPeak = -1
                        challengerStreak = 0
                    } else {
                        peak = lastPeak
                    }
                } else {
                    challengerPeak = -1
                    challengerStreak = 0
                    peak = lastPeak
                }
            }
        }
        lastPeak = peak

        val px = cx[peak]
        val py = cy[peak]
        val conf = clusterMass[peak]

        // 고른 칸 둘레에서 확률 상위 ESTIMATE_TOP_K 칸.
        val topIdx = topScratch
        var topN = 0
        for (i in within[peak]) {
            val p = belief[i]
            if (topN < ESTIMATE_TOP_K) {
                topIdx[topN++] = i
            } else if (p > belief[topIdx[topN - 1]]) {
                topIdx[topN - 1] = i
            } else {
                continue
            }
            var k = topN - 1
            while (k > 0 && belief[topIdx[k]] > belief[topIdx[k - 1]]) {
                val t = topIdx[k]
                topIdx[k] = topIdx[k - 1]
                topIdx[k - 1] = t
                k--
            }
        }
        var w = 0.0
        var sx = 0.0
        var sy = 0.0
        for (k in 0 until topN) {
            val i = topIdx[k]
            w += belief[i]
            sx += belief[i] * cx[i]
            sy += belief[i] * cy[i]
        }
        val rawX = if (w > 0) sx / w else px
        val rawY = if (w > 0) sy / w else py
        val initialized = obsUpdates > 0
        if (!initialized) {
            smoothX = rawX
            smoothY = rawY
            lastPeak = -1
        } else if (!hasSmooth || obsUpdates <= tuning.initSnapTicks) {
            smoothX = rawX
            smoothY = rawY
            hasSmooth = true
        } else if (isStationary && settings.tech2MotionState) {
            val gap = hypot(rawX - smoothX, rawY - smoothY)
            val ghost = gap > tuning.stillGhostGapM && conf < tuning.stillGhostMaxConf
            if (gap >= STILL_DEADBAND_M && !ghost) {
                var dx = (1.0 - tuning.dotSmoothingStill) * (rawX - smoothX)
                var dy = (1.0 - tuning.dotSmoothingStill) * (rawY - smoothY)
                val step = hypot(dx, dy)
                if (step > tuning.maxStepStillM) {
                    val s = tuning.maxStepStillM / step
                    dx *= s
                    dy *= s
                }
                smoothX += dx
                smoothY += dy
            }
        } else {
            var dx = (1.0 - tuning.dotSmoothing) * (rawX - smoothX)
            var dy = (1.0 - tuning.dotSmoothing) * (rawY - smoothY)
            val step = hypot(dx, dy)
            val maxStep = if (motion == MotionState.WALKING) tuning.maxStepMoveM else tuning.maxStepNoStepM
            if (step > maxStep) {
                val s = maxStep / step
                dx *= s
                dy *= s
            }
            smoothX += dx
            smoothY += dy
        }
        val cell = index.cells[peak]
        return Estimate(
            x = smoothX,
            y = smoothY,
            rawX = rawX,
            rawY = rawY,
            peakIndex = peak,
            gridNo = cell.gridNo,
            gridX = cell.gridX,
            gridY = cell.gridY,
            confidence = conf,
            bleUsed = bleUsed,
            initialized = initialized,
        )
    }

    /** 멀리 튀기 막기를 끈 때: 확률이 가장 큰 칸을 그대로 쓴다. */
    private fun pickRawPeak(belief: DoubleArray, bleUsed: Int, obsUpdates: Int): Estimate {
        var rawPeak = 0
        for (i in 1 until n) if (belief[i] > belief[rawPeak]) rawPeak = i
        val px = cx[rawPeak]
        val py = cy[rawPeak]
        val initialized = obsUpdates > 0
        lastPeak = if (initialized) rawPeak else -1
        challengerPeak = -1
        challengerStreak = 0
        smoothX = px
        smoothY = py
        if (initialized) hasSmooth = true
        val cell = index.cells[rawPeak]
        return Estimate(
            x = px,
            y = py,
            rawX = px,
            rawY = py,
            peakIndex = rawPeak,
            gridNo = cell.gridNo,
            gridX = cell.gridX,
            gridY = cell.gridY,
            confidence = clusterMass[rawPeak],
            bleUsed = bleUsed,
            initialized = initialized,
        )
    }
}
