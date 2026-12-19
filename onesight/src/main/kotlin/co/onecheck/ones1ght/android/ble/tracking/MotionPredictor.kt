package co.onecheck.ones1ght.android.ble.tracking

import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.MIN_DISPLACEMENT_M
import kotlin.math.exp
import kotlin.math.hypot

//
//  MotionPredictor.kt
//  좌표 계산 1단계: 폰이 움직인 만큼 칸별 확률을 옮긴다.
//
//  - 서 있음: 대부분 제자리, 조금만 이웃 칸으로 번진다.
//  - 흔들림(걸음 없음): 제자리 둘레로 고르게 퍼진다.
//  - 걸음: 걸음 방향 · 거리만큼 옮긴다. 방향을 아직 모르면(또는 주머니 모드) 거리만 쓰고
//    둘레 고리 모양으로 퍼뜨린다.
//  끝에 모든 칸에 아주 작은 확률을 깔아 둔다 — 한 곳에 갇혀 못 빠져나오는 걸 막는다.
//

internal class MotionPredictor(
    private val graph: CellGraph,
    private val settings: GridHmmSettings,
    private val tuning: GridHmmTuning,
) {
    private val n = graph.n
    private val cx = graph.cx
    private val cy = graph.cy
    private val next = DoubleArray(n)
    private val wScratch = DoubleArray(n)

    /** [belief] 를 제자리에서 바꾼다. [directional] 이 false 면 걸음 방향을 안 쓴다. */
    fun predict(belief: DoubleArray, dispX: Double, dispY: Double, motion: MotionState, directional: Boolean) {
        next.fill(0.0)
        val dist = hypot(dispX, dispY)
        if (dist < MIN_DISPLACEMENT_M && motion == MotionState.MOVING) {
            spread(belief, 0.0, 0.0, tuning.movingDiffusionSigmaM, ring = false)
        } else if (dist < MIN_DISPLACEMENT_M) {
            for (i in 0 until n) {
                val bi = belief[i]
                val nb = graph.neighbors[i]
                if (nb.isEmpty()) {
                    next[i] += bi
                    continue
                }
                next[i] += bi * tuning.stayStationary
                val share = bi * (1.0 - tuning.stayStationary) / nb.size
                for (j in nb) next[j] += share
            }
        } else {
            val ring = settings.pocketMode || !directional
            val sigma = if (ring) tuning.pocketSigmaM else tuning.walkSigmaM
            spread(belief, dispX, dispY, sigma, ring)
        }

        var s = 0.0
        for (i in 0 until n) s += next[i]
        val uFloor = if (motion == MotionState.STATIONARY) tuning.uniformFloorStationary else tuning.uniformFloor
        val floorP = uFloor / n
        if (s <= 1e-15 || s.isNaN()) {
            for (i in 0 until n) belief[i] = (1.0 - uFloor) * belief[i] + floorP
        } else {
            for (i in 0 until n) belief[i] = (1.0 - uFloor) * next[i] / s + floorP
        }
    }

    /**
     * 칸마다 (dispX, dispY) 만큼 떨어진 곳을 중심으로 [sigma] 폭의 종 모양으로 나눠 준다.
     * [ring] 이면 방향 없이 거리만 맞는 둘레로 나눠 준다. 갈 수 있는 칸이 하나도 안 맞으면 제자리에 둔다.
     */
    private fun spread(belief: DoubleArray, dispX: Double, dispY: Double, sigma: Double, ring: Boolean) {
        val dist = hypot(dispX, dispY)
        val inv2s2 = 1.0 / (2.0 * sigma * sigma)
        val useNear = dist + 3.0 * sigma <= graph.nearRadiusM
        for (i in 0 until n) {
            val bi = belief[i]
            val targets = if (useNear) graph.near[i] else graph.allPassable[i]
            var wsum = 0.0
            for (k in targets.indices) {
                val j = targets[k]
                val dx = cx[j] - cx[i]
                val dy = cy[j] - cy[i]
                val e = if (ring) {
                    val r = hypot(dx, dy) - dist
                    r * r
                } else {
                    val ex = dx - dispX
                    val ey = dy - dispY
                    ex * ex + ey * ey
                }
                val w = exp(-e * inv2s2)
                wScratch[k] = w
                wsum += w
            }
            if (wsum < 1e-12) {
                next[i] += bi
                continue
            }
            val scale = bi / wsum
            for (k in targets.indices) next[targets[k]] += wScratch[k] * scale
        }
    }
}
