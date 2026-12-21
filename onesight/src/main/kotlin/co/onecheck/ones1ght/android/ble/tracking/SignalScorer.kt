package co.onecheck.ones1ght.android.ble.tracking

import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.DEFAULT_BLE_WALK_SCALE
import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.MAX_EFF_SIGMA_BLE_DB
import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.MAX_SIGNAL_WEIGHT_EXPONENT
import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.MIN_SIGNAL_WEIGHT_EXPONENT
import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.MISSING_STRONG_PENALTY
import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.ROBUST_DIRECTIONAL_BLEND
import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.SIGNAL_WEIGHT_MAX_MULT
import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.SIGNAL_WEIGHT_MIN_ANCHORS
import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.SIGNAL_WEIGHT_MIN_MULT
import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.SPREAD_SIGMA_GAIN
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow

//
//  SignalScorer.kt
//  좌표 계산 2단계: 지금 들린 세기를 칸마다 지도 값과 비교해 확률에 곱한다.
//
//  - 비교는 기기끼리의 세기 차이로 한다: 칸마다 (들린 값 − 지도 값)의 가운데 값을 빼고 남은 차이만 본다.
//    폰마다 수신 감도가 몇 dB 씩 달라도 결과가 같다.
//  - 지도 값은 폰이 향한 방향(도면 기준 위 · 오른쪽 · 아래 · 왼쪽 네 번 수집)을 섞어 쓴다.
//    처음 몇 번과 방향을 아직 모를 때는 네 방향 평균(omni)만 쓴다.
//  - 크게 틀린 기기 하나가 점수를 망치지 않게 차이에 상한을 둔다. 흔들리는 기기는 덜 믿는다.
//  - 서 있을 때는 몇 tick 에 한 번만, 약하게 반영한다 — 같은 순간의 잡음을 여러 번 믿지 않게.
//  - 들리던 기기가 안 들리면 그 기기가 세게 들리던 칸의 점수를 깎는다.
//

internal class SignalScorer(
    private val index: RadioMapIndex,
    private val settings: GridHmmSettings,
    private val tuning: GridHmmTuning,
) {
    private val n = index.cellCount
    private val a = index.anchorCount
    private val logL = DoubleArray(n)

    // 이번 tick 에 쓰는 기기들(앞에서 m 개만 쓴다).
    private val selAnchor = IntArray(a)
    private val selObs = DoubleArray(a)
    private val selW = DoubleArray(a)
    private val selBaseW = DoubleArray(a)
    private val selRef = DoubleArray(a)
    private val selErr = DoubleArray(a)
    private val selRel = DoubleArray(a)
    private val sortIdx = IntArray(a)

    /** 기기 2개 이상으로 신호를 반영한 횟수. 0 이면 아직 위치를 모른다. */
    var obsUpdates = 0
        private set

    private var bleTicksSinceUpdate = Int.MAX_VALUE / 2

    fun reset() {
        obsUpdates = 0
        bleTicksSinceUpdate = Int.MAX_VALUE / 2
    }

    /** [belief] 에 신호 점수를 곱하고 다시 합 1 로 맞춘다. 반영한 기기 수를 돌려준다(0 = 이번엔 안 함). */
    fun update(
        belief: DoubleArray,
        obs: Observation,
        isStationary: Boolean,
        headingDeg: Double,
        headingConfirmed: Boolean,
    ): Int {
        logL.fill(0.0)

        val warmingUp = obsUpdates < tuning.warmupTicks
        val directionalAllowed = headingConfirmed && obsUpdates >= tuning.omniWarmupTicks
        val motionAware = settings.tech2MotionState
        val bleEvery = (if (isStationary) tuning.stationaryBleEveryTicks else tuning.walkingBleEveryTicks).coerceAtLeast(1)

        val bleWalkScale = settings.bleWalkScale
        val walkingTemper =
            if (bleWalkScale == DEFAULT_BLE_WALK_SCALE) tuning.temperBleWalking else tuning.temperBleWalking * bleWalkScale
        val rawBleTemper = if (motionAware && isStationary && !warmingUp) tuning.temperBleStationary else walkingTemper

        // 매 tick 반영할 때(처음 몇 번 · 정지/걸음 구분 끔)는 주기만큼 나눠 약하게 한다.
        val bleTemper = if ((warmingUp || !motionAware) && bleEvery > 1) rawBleTemper / bleEvery else rawBleTemper
        bleTicksSinceUpdate++
        val applyBle = !motionAware || warmingUp || bleTicksSinceUpdate >= bleEvery
        var bleUsed = 0

        if (applyBle) {
            bleUsed = addLikelihood(obs.ble, headingDeg, tuning.sigmaBleDb, bleTemper, obs.bleSpread, directionalAllowed)
            if (bleUsed > 0) bleTicksSinceUpdate = 0
        }
        if (bleUsed >= MIN_BLE_FOR_INIT) obsUpdates++

        if (applyBle) {
            for (ai in obs.missingStrongBle) {
                if (ai !in 0 until a) continue
                val anchor = index.anchors[ai]
                if (anchor.isTv && !settings.includeTv) continue
                val strong = index.strongCells[ai]
                val pen = bleTemper * MISSING_STRONG_PENALTY
                for (c in 0 until n) if (strong[c]) logL[c] += pen
            }
        }

        var maxL = Double.NEGATIVE_INFINITY
        for (c in 0 until n) maxL = max(maxL, logL[c])
        var s = 0.0
        for (c in 0 until n) {
            belief[c] *= exp(logL[c] - maxL)
            s += belief[c]
        }
        if (s <= 0.0 || s.isNaN()) {
            belief.fill(1.0 / n)
        } else {
            for (c in 0 until n) belief[c] /= s
        }
        return bleUsed
    }

    /** 칸마다 신호 점수(로그)를 [logL] 에 더한다. 쓴 기기 수를 돌려준다. */
    private fun addLikelihood(
        obs: Map<Int, Double>,
        headingDeg: Double,
        sigma: Double,
        temper: Double,
        spread: Map<Int, Double>?,
        directionalAllowed: Boolean,
    ): Int {
        var m = 0
        for ((ai, v) in obs) {
            if (ai !in 0 until a || v.isNaN()) continue
            val anchor = index.anchors[ai]
            if (anchor.isTv && !settings.includeTv) continue
            selAnchor[m] = ai
            selObs[m] = v
            selW[m] = anchor.weight
            selBaseW[m] = anchor.weight

            // 흔들리는 기기일수록 비중을 줄인다(폭을 키운 만큼).
            val sp = if (settings.tech5OutlierCap) (spread?.get(ai) ?: 0.0) else 0.0
            selRel[m] = if (sp > 0.0 && !sp.isNaN()) {
                val eff = hypot(sigma, SPREAD_SIGMA_GAIN * sp).coerceIn(sigma, max(sigma, MAX_EFF_SIGMA_BLE_DB))
                (sigma * sigma) / (eff * eff)
            } else 1.0
            m++
        }
        val diff = settings.diffRssi && settings.tech4DiffRssi
        // 차이로 비교하려면 기기가 2개는 있어야 한다.
        if (m == 0 || (diff && m < 2)) return 0

        var wSum = 0.0
        for (k in 0 until m) wSum += selBaseW[k]
        val swExp = settings.signalWeightExponent.coerceIn(MIN_SIGNAL_WEIGHT_EXPONENT, MAX_SIGNAL_WEIGHT_EXPONENT)
        if (swExp > 0.0 && m >= SIGNAL_WEIGHT_MIN_ANCHORS && wSum > 0.0) {
            var obsSum = 0.0
            for (k in 0 until m) obsSum += selBaseW[k] * selObs[k]
            val obsMean = obsSum / wSum
            var newWSum = 0.0
            for (k in 0 until m) {
                val mult = 10.0.pow(swExp * (selObs[k] - obsMean) / 20.0)
                    .coerceIn(SIGNAL_WEIGHT_MIN_MULT, SIGNAL_WEIGHT_MAX_MULT)
                val w = selBaseW[k] * mult
                selW[k] = w
                newWSum += w
            }
            if (newWSum > 0.0) {
                val norm = wSum / newWSum
                for (k in 0 until m) selW[k] *= norm
            }
        }

        val centerW = if (tuning.signalWeightAffectsCenter) selW else selBaseW

        // 방향: 0~360 을 네 번 수집(0 위 · 1 오른쪽 · 2 아래 · 3 왼쪽) 사이에서 섞는다.
        val pocket = settings.pocketMode
        val pos = RadioMapIndex.norm360(headingDeg) / 90.0
        val r0 = floor(pos).toInt() % 4
        val r1 = (r0 + 1) % 4
        val f = pos - floor(pos)

        val usePl = settings.pathLossSmoothing
        val roundSrc = if (usePl) index.roundPathLossFilled else index.roundFilled
        val t0 = roundSrc[r0]
        val t1 = roundSrc[r1]
        val tNearest = roundSrc[floor(pos + 0.5).toInt() % 4]
        val useNearest = tuning.nearestDirection
        val omni = if (usePl) index.omniPathLossFilled else index.omniFilled
        val inv2s2 = 1.0 / (2.0 * sigma * sigma)
        val robust = settings.robustLikelihood
        val cap = when {
            !settings.tech5OutlierCap -> Double.POSITIVE_INFINITY
            robust -> settings.effectiveResidualCapDb()
            else -> tuning.huberCapDb
        }
        val blend = when {
            !settings.tech1DirectionalDb || !directionalAllowed -> 0.0
            robust -> ROBUST_DIRECTIONAL_BLEND
            else -> tuning.directionalBlend
        }
        val medianCenter = robust || tuning.robustCenter
        val dropWorst = tuning.dropWorstAnchor && m >= 4

        for (c in 0 until n) {
            val base = c * a

            for (k in 0 until m) {
                val idx = base + selAnchor[k]
                val ref = if (pocket || blend <= 0.0) {
                    omni[idx].toDouble()
                } else {
                    val dir = if (useNearest) tNearest[idx].toDouble() else (1.0 - f) * t0[idx] + f * t1[idx]
                    if (blend >= 1.0) dir else blend * dir + (1.0 - blend) * omni[idx]
                }
                selRef[k] = ref
                selErr[k] = selObs[k] - ref
            }
            val center = when {
                !diff -> 0.0
                medianCenter -> weightedMedian(m, wSum, centerW)
                else -> {
                    var s = 0.0
                    for (k in 0 until m) s += centerW[k] * selErr[k]
                    s / wSum
                }
            }
            var cost = 0.0
            var worst = 0.0
            for (k in 0 until m) {
                var d = selErr[k] - center

                if (d > cap) d = cap else if (d < -cap) d = -cap
                val ck = selW[k] * d * d * selRel[k]
                cost += ck
                if (ck > worst) worst = ck
            }
            if (dropWorst) cost -= worst
            logL[c] += -temper * cost * inv2s2
        }
        return m
    }

    /** [selErr] 앞 m 개의 가중 가운데 값. */
    private fun weightedMedian(m: Int, wSum: Double, weights: DoubleArray): Double {
        for (k in 0 until m) sortIdx[k] = k
        for (i in 1 until m) {
            val v = sortIdx[i]
            var j = i - 1
            while (j >= 0 && selErr[sortIdx[j]] > selErr[v]) {
                sortIdx[j + 1] = sortIdx[j]
                j--
            }
            sortIdx[j + 1] = v
        }
        val half = wSum / 2.0
        var acc = 0.0
        for (i in 0 until m) {
            val k = sortIdx[i]
            acc += weights[k]
            if (acc > half + 1e-9) return selErr[k]
            if (acc >= half - 1e-9) return (selErr[k] + selErr[sortIdx[minOf(i + 1, m - 1)]]) / 2.0
        }
        return selErr[sortIdx[m - 1]]
    }

    private companion object {
        /** 이만큼의 기기로 반영해야 「위치를 한 번 잡았다」로 센다. */
        const val MIN_BLE_FOR_INIT = 2
    }
}
