package co.onecheck.ones1ght.android.ble.tracking

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

//
//  HeadingAligner.kt
//  걸음 방향을 조금씩 바로잡는다.
//
//  곧게 몇 m 걸은 구간에서, 걸음으로 계산한 진행 방향과 좌표가 실제로 움직인 방향을 비교해
//  차이의 일부만큼 보정값을 돌려준다. 방향을 아직 확정하지 못했을 때는 더 짧은 구간 · 더 큰 비율로
//  보정하고, 차이가 작게 나온 횟수(confirmHits)를 센다.
//

internal class HeadingAligner {
    companion object {
        const val MIN_PATH_M = 4.0
        const val MIN_STRAIGHTNESS = 0.85
        const val MIN_ESTIMATE_MOVE_M = 2.0
        const val MAX_DIFF_DEG = 75.0
        const val GAIN = 0.2

        const val BOOT_MIN_PATH_M = 3.0
        const val BOOT_GAIN = 0.5

        const val CONFIRM_DIFF_DEG = 30.0
    }

    private var active = false
    private var startPdrX = 0.0
    private var startPdrY = 0.0
    private var startEstX = 0.0
    private var startEstY = 0.0
    private var pathLen = 0.0

    var corrections = 0
        private set
    var lastDiffDeg = 0.0
        private set

    var confirmHits = 0
        private set

    fun reset() {
        active = false
        pathLen = 0.0
        corrections = 0
        lastDiffDeg = 0.0
        confirmHits = 0
    }

    fun update(
        pdrX: Double,
        pdrY: Double,
        stepLengthThisTick: Double,
        estX: Double,
        estY: Double,
        isStationary: Boolean,
        headingConfirmed: Boolean = true
    ): Double {
        if (isStationary || estX.isNaN() || estY.isNaN()) {
            active = false
            return 0.0
        }
        if (!active) {
            active = true
            startPdrX = pdrX
            startPdrY = pdrY
            startEstX = estX
            startEstY = estY
            pathLen = 0.0
            return 0.0
        }
        pathLen += stepLengthThisTick
        val minPath = if (headingConfirmed) MIN_PATH_M else BOOT_MIN_PATH_M
        if (pathLen < minPath) return 0.0

        val px = pdrX - startPdrX
        val py = pdrY - startPdrY
        val ex = estX - startEstX
        val ey = estY - startEstY
        val pNet = hypot(px, py)
        val eNet = hypot(ex, ey)
        var correction = 0.0
        if (pNet / pathLen >= MIN_STRAIGHTNESS && eNet >= MIN_ESTIMATE_MOVE_M) {
            val diff = RadioMapIndex.norm180(
                Math.toDegrees(atan2(ex, ey)) - Math.toDegrees(atan2(px, py))
            )
            if (!headingConfirmed) {
                correction = BOOT_GAIN * diff
                corrections++
                lastDiffDeg = diff

                if (abs(diff) <= CONFIRM_DIFF_DEG) confirmHits++ else confirmHits = maxOf(0, confirmHits - 1)
            } else if (abs(diff) <= MAX_DIFF_DEG) {
                correction = GAIN * diff
                corrections++
                lastDiffDeg = diff
            }
        }
        startPdrX = pdrX
        startPdrY = pdrY
        startEstX = estX
        startEstY = estY
        pathLen = 0.0
        return correction
    }
}
