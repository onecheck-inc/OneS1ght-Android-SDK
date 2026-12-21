package co.onecheck.ones1ght.android.ble.tracking

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

internal class StepDetector(

    private val weakSteps: Boolean = true,

    private val strongPairEntry: Boolean = false,

    private val entryRhythmSteps: Int = 4,

    private val entryMaxPeakMs2: Double = ENTRY_MAX_PEAK_MS2,

    private val entryMinIntervalMs: Long = WEAK_CHAIN_MIN_MS,

    private val entryAcceptBuffered: Boolean = true,

    private val chainMaxMs: Long = CHAIN_MAX_MS,

    private val candidateExpireMs: Long = CANDIDATE_EXPIRE_MS,

    private val walkHoldMs: Long = WALK_HOLD_MS,

    private val entryStrideRhythmTol: Double = STRIDE_RHYTHM_TOL,

    private val entryMaxYawRateDps: Double = MAX_YAW_RATE_DPS
) {
    class Step(
        val timeMs: Long,
        val swingMax: Double,
        val swingMin: Double,
        val mapHeadingDeg: Double,
        val rawGyroDeg: Double,

        val strong: Boolean = true
    )

    companion object {
        const val STEP_HIGH_MS2 = 0.36
        const val STEP_LOW_MS2 = 0.12
        const val STEP_PEAK_MIN_MS2 = 0.68
        const val STEP_PEAK_WEAK_MS2 = 0.45

        const val WEAK_TROUGH_MS2 = -0.30
        const val WEAK_MIN_VERT_STD_MS2 = 0.33

        const val STEP_TROUGH_MS2 = -0.20
        const val MIN_STEP_INTERVAL_MS = 350L

        const val PEAK_MIN_VERT_STD_MS2 = 0.25

        const val MAX_YAW_RATE_DPS = 90.0
        const val MAX_YAW_RATE_WALKING_DPS = 160.0

        const val SPARSE_ENTRY_RHYTHM_STEPS = 3
        const val SPARSE_ENTRY_MAX_YAW_RATE_DPS = 120.0

        const val YAW_WINDOW_MS = 300L
        const val YAW_MIN_SPAN_MS = 120L

        fun forSparseLargeStore(): StepDetector = StepDetector(
            strongPairEntry = true,
            entryRhythmSteps = SPARSE_ENTRY_RHYTHM_STEPS,
            entryMaxYawRateDps = SPARSE_ENTRY_MAX_YAW_RATE_DPS
        )

        const val CHAIN_MIN_MS = 350L
        const val CHAIN_MAX_MS = 1_400L
        const val CANDIDATE_EXPIRE_MS = 1_550L

        const val WEAK_CHAIN_MIN_MS = 360L
        const val WEAK_CHAIN_RHYTHM_TOL = 0.30
        const val STRIDE_RHYTHM_TOL = 0.25

        const val ENTRY_MAX_PEAK_MS2 = 2.6

        const val WALK_HOLD_MS = 1_900L

        const val MOTION_VERT_STD_MS2 = 0.42
        const val MOTION_SUSTAIN_MS = 1_200L
        const val MOTION_HOLD_MS = 1_000L

        private const val WINDOW = 50
        private const val MOTION_WINDOW = 25
        private const val GRAVITY = 9.80665
    }

    private val magWin = DoubleArray(WINDOW)
    private val vertWin = DoubleArray(WINDOW)
    private var winCount = 0
    private var winIdx = 0

    private var gravityBaseline = GRAVITY
    private var smoothVert = 0.0
    private var aboveHigh = false
    private var peakVert = 0.0
    private var seenTrough = false

    private var troughMin = 0.0
    private var peakYawMax = 0.0

    private var lastYawDeg = Double.NaN
    private var turnAngleDeg = 0.0
    private val turnSamples = ArrayDeque<Pair<Long, Double>>()
    private val prevR = FloatArray(9)
    private var hasPrevR = false

    private val candidates = ArrayDeque<Step>()
    private var lastPeakMs = 0L
    private var vertAboveSinceMs = 0L
    private var lastMotionMs = 0L

    var lastAcceptedStepMs = 0L
        private set

    var accelStd = 0.0
        private set

    var verticalStd = 0.0
        private set

    var yawRateDps = 0.0
        private set

    val turnAngleTotalDeg: Double get() = turnAngleDeg

    var lastVertical = 0.0
        private set
    var lastMagnitude = 0.0
        private set

    var weakStepsAccepted = 0
        private set

    var stepsAccepted = 0
        private set

    var candidatesDropped = 0
        private set

    var yawRejected = 0
        private set

    fun reset() {
        winCount = 0
        winIdx = 0
        gravityBaseline = GRAVITY
        smoothVert = 0.0
        aboveHigh = false
        peakVert = 0.0
        seenTrough = false
        troughMin = 0.0
        peakYawMax = 0.0
        lastYawDeg = Double.NaN
        turnAngleDeg = 0.0
        turnSamples.clear()
        hasPrevR = false
        candidates.clear()
        lastPeakMs = 0L
        vertAboveSinceMs = 0L
        lastMotionMs = 0L
        lastAcceptedStepMs = 0L
        accelStd = 0.0
        verticalStd = 0.0
        yawRateDps = 0.0
        stepsAccepted = 0
        weakStepsAccepted = 0
        candidatesDropped = 0
        yawRejected = 0
    }

    fun onYaw(tMs: Long, yawDeg: Double) {
        if (yawDeg.isNaN()) return
        if (!lastYawDeg.isNaN()) turnAngleDeg += RadioMapIndex.norm180(yawDeg - lastYawDeg)
        lastYawDeg = yawDeg
        pushTurn(tMs)
    }

    fun onRotation(tMs: Long, r: FloatArray) {
        if (r.size < 9) return
        if (hasPrevR) {
            val c = r[0] * prevR[0] + r[1] * prevR[1] + r[2] * prevR[2]
            val sn = r[3] * prevR[0] + r[4] * prevR[1] + r[5] * prevR[2]
            turnAngleDeg += Math.toDegrees(atan2(sn.toDouble(), c.toDouble()))
        }
        System.arraycopy(r, 0, prevR, 0, 9)
        hasPrevR = true
        pushTurn(tMs)
    }

    fun onTurnAngle(tMs: Long, totalDeg: Double) {
        turnAngleDeg = totalDeg
        pushTurn(tMs)
    }

    private fun pushTurn(tMs: Long) {
        if (turnSamples.isEmpty() || tMs >= turnSamples.last().first) turnSamples.addLast(Pair(tMs, turnAngleDeg))
        while (turnSamples.size > 1 && tMs - turnSamples.first().first > YAW_WINDOW_MS) turnSamples.removeFirst()
        val first = turnSamples.first()
        val spanMs = tMs - first.first
        yawRateDps = if (spanMs >= YAW_MIN_SPAN_MS) abs(turnAngleDeg - first.second) / (spanMs / 1000.0) else 0.0
    }

    fun isMoving(nowMs: Long): Boolean =
        (lastMotionMs > 0L && nowMs - lastMotionMs <= MOTION_HOLD_MS) ||
            (lastAcceptedStepMs > 0L && nowMs - lastAcceptedStepMs < walkHoldMs)

    fun onAccel(
        tMs: Long,
        ax: Double,
        ay: Double,
        az: Double,
        r: FloatArray?,
        mapHeadingDeg: Double,
        rawGyroDeg: Double
    ): List<Step> {
        val magnitude = sqrt(ax * ax + ay * ay + az * az)

        val vertical = if (r != null && r.size >= 9) r[6] * ax + r[7] * ay + r[8] * az else magnitude
        return onVertical(tMs, vertical, magnitude, mapHeadingDeg, rawGyroDeg)
    }

    fun onVertical(
        tMs: Long,
        vertical: Double,
        magnitude: Double,
        mapHeadingDeg: Double,
        rawGyroDeg: Double
    ): List<Step> {
        lastVertical = vertical
        lastMagnitude = magnitude
        gravityBaseline = 0.98 * gravityBaseline + 0.02 * vertical
        val linVert = vertical - gravityBaseline

        magWin[winIdx] = magnitude
        vertWin[winIdx] = linVert
        winIdx = (winIdx + 1) % WINDOW
        if (winCount < WINDOW) winCount++
        var mMean = 0.0
        var vMean = 0.0
        var winMin = Double.MAX_VALUE
        var winMax = -Double.MAX_VALUE
        for (i in 0 until winCount) {
            val m = magWin[i]
            mMean += m
            vMean += vertWin[i]
            if (m < winMin) winMin = m
            if (m > winMax) winMax = m
        }
        mMean /= winCount
        vMean /= winCount
        var mVar = 0.0
        var vVar = 0.0
        for (i in 0 until winCount) {
            val dm = magWin[i] - mMean
            val dv = vertWin[i] - vMean
            mVar += dm * dm
            vVar += dv * dv
        }
        accelStd = sqrt(mVar / winCount)
        verticalStd = sqrt(vVar / winCount)

        val shortN = minOf(winCount, MOTION_WINDOW)
        var sMean = 0.0
        for (k in 1..shortN) sMean += vertWin[(winIdx - k + WINDOW) % WINDOW]
        sMean /= shortN
        var sVar = 0.0
        for (k in 1..shortN) {
            val d = vertWin[(winIdx - k + WINDOW) % WINDOW] - sMean
            sVar += d * d
        }
        val shortVertStd = sqrt(sVar / shortN)
        if (shortN >= MOTION_WINDOW && shortVertStd >= MOTION_VERT_STD_MS2) {
            if (vertAboveSinceMs == 0L) vertAboveSinceMs = tMs
            if (tMs - vertAboveSinceMs >= MOTION_SUSTAIN_MS) lastMotionMs = tMs
        } else {
            vertAboveSinceMs = 0L
        }

        if (candidates.isNotEmpty() && tMs - candidates.last().timeMs > candidateExpireMs) {
            candidatesDropped += candidates.size
            candidates.clear()
        }

        smoothVert = 0.6 * smoothVert + 0.4 * linVert
        if (smoothVert < STEP_TROUGH_MS2) seenTrough = true
        if (smoothVert < troughMin) troughMin = smoothVert
        if (!aboveHigh) {
            if (smoothVert > STEP_HIGH_MS2) {
                aboveHigh = true
                peakVert = smoothVert
                peakYawMax = yawRateDps
            }
            return emptyList()
        }
        if (smoothVert > peakVert) peakVert = smoothVert
        if (yawRateDps > peakYawMax) peakYawMax = yawRateDps
        if (smoothVert >= STEP_LOW_MS2) return emptyList()

        aboveHigh = false
        val strong = peakVert >= STEP_PEAK_MIN_MS2
        val trough = troughMin
        val validShape = if (strong) {
            seenTrough && verticalStd >= PEAK_MIN_VERT_STD_MS2
        } else {
            weakSteps && peakVert >= STEP_PEAK_WEAK_MS2 && trough <= WEAK_TROUGH_MS2 && verticalStd >= WEAK_MIN_VERT_STD_MS2
        }
        if (!validShape || tMs - lastPeakMs < MIN_STEP_INTERVAL_MS) return emptyList()
        seenTrough = false
        troughMin = 0.0

        val isWalkingChain = lastAcceptedStepMs > 0L && tMs - lastAcceptedStepMs < walkHoldMs
        val yawLimit = if (isWalkingChain) MAX_YAW_RATE_WALKING_DPS else entryMaxYawRateDps
        if (peakYawMax > yawLimit) {
            yawRejected++
            return emptyList()
        }
        lastPeakMs = tMs
        val step = Step(tMs, winMax, winMin, mapHeadingDeg, rawGyroDeg, strong)

        if (isWalkingChain) {
            accept(step)
            return listOf(step)
        }

        if (peakVert > entryMaxPeakMs2) {
            candidatesDropped += candidates.size + 1
            candidates.clear()
            return emptyList()
        }

        if (candidates.isNotEmpty() && tMs - candidates.last().timeMs > chainMaxMs) {
            candidatesDropped += candidates.size
            candidates.clear()
        }
        candidates.addLast(step)
        val n = candidates.size

        if (strongPairEntry && n >= 2) {
            val a = candidates[n - 2]
            val gap = tMs - a.timeMs
            if (a.strong && strong && gap in CHAIN_MIN_MS..chainMaxMs) {
                candidatesDropped += n - 2
                candidates.clear()
                accept(a)
                accept(step)
                return listOf(a, step)
            }
        }

        val k = entryRhythmSteps.coerceAtLeast(2)
        if (n >= k) {
            val seq = candidates.toList().takeLast(k)
            val gaps = seq.zipWithNext { x, y -> y.timeMs - x.timeMs }
            val longest = gaps.max().toDouble()
            val singleRhythmOk = gaps.max() - gaps.min() <= WEAK_CHAIN_RHYTHM_TOL * longest
            val strideRhythmOk = if (!singleRhythmOk && entryStrideRhythmTol > 0.0 && gaps.size >= 3) {
                val strides = (0 until gaps.size - 1).map { gaps[it] + gaps[it + 1] }
                strides.max() - strides.min() <= entryStrideRhythmTol * strides.max().toDouble()
            } else false
            if (gaps.all { it in entryMinIntervalMs..chainMaxMs } && (singleRhythmOk || strideRhythmOk)) {
                val accepted = if (entryAcceptBuffered) candidates.toList() else seq
                candidatesDropped += n - accepted.size
                candidates.clear()
                for (c in accepted) accept(c)
                return accepted
            }
        }
        val keep = if (entryAcceptBuffered) maxOf(k, 8) else k
        while (candidates.size > keep) {
            candidates.removeFirst()
            candidatesDropped++
        }
        return emptyList()
    }

    private fun accept(s: Step) {
        stepsAccepted++
        if (!s.strong) weakStepsAccepted++
        lastAcceptedStepMs = s.timeMs
    }
}
