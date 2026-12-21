package co.onecheck.ones1ght.android.ble.tracking

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

internal class CompassNorthSeed(val compassOffsetDeg: Double) {
    companion object {
        const val REFINE_WINDOW_MS = 3_000L
        const val MAX_TURN_DPS = 30.0

        fun frameYawDeg(rMag: FloatArray, rGame: FloatArray): Double {
            var m01 = 0.0
            var m11 = 0.0
            for (k in 0 until 3) {
                m01 += rMag[k] * rGame[3 + k]
                m11 += rMag[3 + k] * rGame[3 + k]
            }
            return Math.toDegrees(atan2(m01, m11))
        }
    }

    private var startMs = -1L
    private var sumSin = 0.0
    private var sumCos = 0.0
    private var accSum = 0.0
    private var accN = 0

    var samples = 0
        private set

    var done = false
        private set

    fun start(nowMs: Long) {
        startMs = nowMs
        sumSin = 0.0
        sumCos = 0.0
        accSum = 0.0
        accN = 0
        samples = 0
        done = false
    }

    fun onSample(nowMs: Long, frameYawDeg: Double, accuracyDeg: Double, turnRateDps: Double): Double {
        if (done || startMs < 0 || frameYawDeg.isNaN()) return Double.NaN
        if (samples > 0 && nowMs - startMs > REFINE_WINDOW_MS) {
            done = true
            return Double.NaN
        }
        if (samples > 0 && turnRateDps > MAX_TURN_DPS) return Double.NaN
        val r = Math.toRadians(frameYawDeg)
        sumSin += sin(r)
        sumCos += cos(r)
        samples++
        if (!accuracyDeg.isNaN()) {
            accSum += accuracyDeg
            accN++
        }
        return RadioMapIndex.norm180(Math.toDegrees(atan2(sumSin, sumCos)) - compassOffsetDeg)
    }

    val spreadDeg: Double
        get() = if (samples == 0) Double.NaN else Math.toDegrees(sqrt(-2.0 * ln((hypot(sumSin, sumCos) / samples).coerceIn(1e-9, 1.0))))

    val accuracyDeg: Double get() = if (accN == 0) Double.NaN else accSum / accN
}
