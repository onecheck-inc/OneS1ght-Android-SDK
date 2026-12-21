package co.onecheck.ones1ght.android.ble.tracking

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

internal class HeadingAutoLock(private val engine: GridHmmEngine) {
    data class LockResult(
        val offsetDeg: Double,
        val concentration: Double,
        val walkedM: Double,
        val spatialBelief: DoubleArray
    )

    companion object {
        const val K = 8
        const val STEP_DEG = 360.0 / K
        const val MIN_WALK_M = 2.5
        const val LOCK_CONCENTRATION = 0.72

        const val LOCK_STREAK = 8

        private const val OUT_OF_ROOM_PENALTY = 0.35

        private const val HEADING_FLOOR = 0.00025
    }

    private val index = engine.index
    private val n = index.cellCount
    private val a = index.anchorCount
    private val cx = DoubleArray(n) { index.cells[it].cx }
    private val cy = DoubleArray(n) { index.cells[it].cy }
    private val roomMinX = index.cells.minOf { it.x0 }
    private val roomMaxX = index.cells.maxOf { it.x1 }
    private val roomMinY = index.cells.minOf { it.y0 }
    private val roomMaxY = index.cells.maxOf { it.y1 }

    private val sinH = DoubleArray(K) { sin(Math.toRadians(it * STEP_DEG)) }
    private val cosH = DoubleArray(K) { cos(Math.toRadians(it * STEP_DEG)) }

    private val bel = Array(K) { DoubleArray(n) }
    private val nxt = Array(K) { DoubleArray(n) }
    private val logL = Array(K) { DoubleArray(n) }
    private val wScratch = DoubleArray(n)

    private val selAnchor = IntArray(a)
    private val selObs = DoubleArray(a)
    private val selW = DoubleArray(a)
    private val selBaseW = DoubleArray(a)
    private val selErr = DoubleArray(a)
    private val sortIdx = IntArray(a)

    @Volatile
    var isLocked: Boolean = false
        private set

    @Volatile
    var concentration: Double = 0.0
        private set

    @Volatile
    var estimatedOffsetDeg: Double = 0.0
        private set

    @Volatile
    var walkedM: Double = 0.0
        private set

    private var streak = 0

    init {
        reset()
    }

    fun reset() {
        val initP = 1.0 / (K * n)
        for (h in 0 until K) bel[h].fill(initP)
        isLocked = false
        concentration = 0.0
        estimatedOffsetDeg = 0.0
        walkedM = 0.0
        streak = 0
    }

    fun markManuallyConfirmed() {
        isLocked = true
        concentration = 1.0
        streak = 0
    }

    fun tick(
        rawDx: Double,
        rawDy: Double,
        stepLenThisTick: Double,
        rawGyroDeg: Double,
        isStationary: Boolean,
        obs: Observation,
        settings: GridHmmSettings
    ): LockResult? {
        if (isLocked || rawGyroDeg.isNaN()) return null
        walkedM += stepLenThisTick

        val dist = hypot(rawDx, rawDy)
        val stay = if (isStationary) engine.tuning.stayStationary else 0.97
        val walkSigma = engine.tuning.walkSigmaM
        val inv2s2 = 1.0 / (2.0 * walkSigma * walkSigma)
        val useNear = dist + 3.0 * walkSigma <= engine.graph.nearRadiusM

        var totalMass = 0.0
        for (h in 0 until K) {
            val b = bel[h]
            val nx = nxt[h]
            nx.fill(0.0)
            if (dist < GridHmmConstants.MIN_DISPLACEMENT_M) {
                for (i in 0 until n) {
                    val bi = b[i]
                    if (bi < 1e-15) continue
                    val nb = engine.graph.neighbors[i]
                    if (nb.isEmpty()) {
                        nx[i] += bi
                        continue
                    }
                    nx[i] += bi * stay
                    val share = bi * (1.0 - stay) / nb.size
                    for (j in nb) nx[j] += share
                }
            } else {
                val dxH = rawDx * cosH[h] + rawDy * sinH[h]
                val dyH = -rawDx * sinH[h] + rawDy * cosH[h]
                for (i in 0 until n) {
                    val bi = b[i]
                    if (bi < 1e-12) continue
                    val tx = cx[i] + dxH
                    val ty = cy[i] + dyH
                    val outPen = if (tx < roomMinX || tx > roomMaxX || ty < roomMinY || ty > roomMaxY) {
                        OUT_OF_ROOM_PENALTY
                    } else {
                        1.0
                    }
                    val targets = if (useNear) engine.graph.near[i] else engine.graph.farPassable[i]
                    var wsum = 0.0
                    for (k in targets.indices) {
                        val j = targets[k]
                        val ex = cx[j] - tx
                        val ey = cy[j] - ty
                        val w = exp(-(ex * ex + ey * ey) * inv2s2)
                        wScratch[k] = w
                        wsum += w
                    }
                    if (wsum < 1e-12) {
                        nx[i] += bi * OUT_OF_ROOM_PENALTY
                    } else {
                        val sc = (bi * outPen) / wsum
                        for (k in targets.indices) nx[targets[k]] += wScratch[k] * sc
                    }
                }
            }
            for (c in 0 until n) totalMass += nx[c]
        }

        val uf = if (isStationary) engine.tuning.uniformFloorStationary else engine.tuning.uniformFloor
        if (totalMass > 0.0) {
            for (h in 0 until K) {
                val nx = nxt[h]
                var hSum = 0.0
                for (c in 0 until n) hSum += nx[c]
                val hMass = (1.0 - HEADING_FLOOR) * (hSum / totalMass) + HEADING_FLOOR / K
                val dst = bel[h]
                if (hSum > 1e-15) {
                    val scale = hMass * (1.0 - uf) / hSum
                    val floorCell = hMass * uf / n
                    for (c in 0 until n) dst[c] = nx[c] * scale + floorCell
                } else {
                    dst.fill(hMass / n)
                }
            }
        }

        val bleTemper = if (isStationary) {
            engine.tuning.temperBleStationary
        } else {
            engine.tuning.temperBleWalking / engine.tuning.walkingBleEveryTicks.coerceAtLeast(1)
        }
        val bleBlend = if (settings.robustLikelihood) GridHmmConstants.ROBUST_DIRECTIONAL_BLEND else engine.tuning.directionalBlend
        var globalMaxL = Double.NEGATIVE_INFINITY
        for (h in 0 until K) {
            val ll = logL[h]
            ll.fill(0.0)
            val hdgH = RadioMapIndex.norm360(rawGyroDeg + h * STEP_DEG)
            addLikelihood(ll, obs.ble, hdgH, bleBlend, engine.tuning.sigmaBleDb, bleTemper, settings)
            for (ai in obs.missingStrongBle) {
                if (ai !in 0 until a) continue
                val anchor = index.anchors[ai]
                if (anchor.isTv && !settings.includeTv) continue
                val strong = index.strongCells[ai]
                val pen = if (index.isSparseMap) {
                    bleTemper * GridHmmConstants.SPARSE_MISSING_PENALTY * anchor.weight
                } else {
                    bleTemper * GridHmmConstants.MISSING_STRONG_PENALTY
                }
                for (c in 0 until n) if (strong[c]) ll[c] += pen
            }
            if (index.isSparseMap && obs.missingUnseenTier1Ble.isNotEmpty()) {
                for (ai in obs.missingUnseenTier1Ble) {
                    if (ai !in 0 until a) continue
                    val anchor = index.anchors[ai]
                    if (anchor.isSparse || (anchor.isTv && !settings.includeTv)) continue
                    val strong = index.strongCells[ai]
                    val pen = bleTemper * GridHmmConstants.SPARSE_UNSEEN_TIER1_PENALTY * anchor.weight
                    for (c in 0 until n) if (strong[c]) ll[c] += pen
                }
            }
            for (c in 0 until n) if (ll[c] > globalMaxL) globalMaxL = ll[c]
        }

        var gSum = 0.0
        for (h in 0 until K) {
            val b = bel[h]
            val ll = logL[h]
            for (c in 0 until n) {
                val v = b[c] * exp(ll[c] - globalMaxL)
                b[c] = v
                gSum += v
            }
        }
        if (gSum <= 0.0 || gSum.isNaN()) {
            reset()
            return null
        }
        for (h in 0 until K) {
            val b = bel[h]
            for (c in 0 until n) b[c] /= gSum
        }

        var sSin = 0.0
        var sCos = 0.0
        for (h in 0 until K) {
            var ph = 0.0
            val b = bel[h]
            for (c in 0 until n) ph += b[c]
            sSin += ph * sinH[h]
            sCos += ph * cosH[h]
        }
        val r = hypot(sSin, sCos)
        val estOff = RadioMapIndex.norm360(Math.toDegrees(atan2(sSin, sCos)))
        concentration = r
        estimatedOffsetDeg = estOff

        if (walkedM >= MIN_WALK_M && r >= LOCK_CONCENTRATION) {
            streak++
            if (streak >= LOCK_STREAK) {
                isLocked = true
                return LockResult(
                    offsetDeg = RadioMapIndex.norm180(estOff),
                    concentration = r,
                    walkedM = walkedM,
                    spatialBelief = winningSpatialBelief(estOff)
                )
            }
        } else {
            streak = 0
        }
        return null
    }

    private fun winningSpatialBelief(lockedOffDeg: Double): DoubleArray {
        val out = DoubleArray(n)
        var sum = 0.0
        for (h in 0 until K) {
            if (abs(RadioMapIndex.norm180(h * STEP_DEG - lockedOffDeg)) <= STEP_DEG + 1.0) {
                val b = bel[h]
                for (c in 0 until n) {
                    out[c] += b[c]
                    sum += b[c]
                }
            }
        }
        if (sum > 0.0) {
            for (c in 0 until n) out[c] /= sum
        } else {
            out.fill(1.0 / n)
        }
        return out
    }

    private fun addLikelihood(
        targetLogL: DoubleArray,
        obs: Map<Int, Double>,
        headingDeg: Double,
        blend: Double,
        sigma: Double,
        temper: Double,
        settings: GridHmmSettings
    ) {
        var m = 0
        for ((ai, v) in obs) {
            if (ai !in 0 until a || v.isNaN()) continue
            val anchor = index.anchors[ai]
            if (anchor.isTv && !settings.includeTv) continue
            selAnchor[m] = ai
            selObs[m] = v
            selW[m] = anchor.weight
            selBaseW[m] = anchor.weight
            m++
        }
        val rawDiff = settings.diffRssi
        val useSparseSoftDiff = index.isSparseMap && rawDiff
        val singleAnchorFallback = index.isSparseMap && !useSparseSoftDiff && rawDiff && m == 1
        if (m == 0 || (rawDiff && m < 2 && !useSparseSoftDiff && !singleAnchorFallback)) return
        val diff = rawDiff && !singleAnchorFallback
        val effSigma = if (singleAnchorFallback) sigma * 1.4 else sigma
        val effTemper = if (singleAnchorFallback) temper * 0.5 else temper

        var wSum = 0.0
        for (k in 0 until m) wSum += selBaseW[k]

        val swExp = settings.signalWeightExponent.coerceIn(
            GridHmmConstants.MIN_SIGNAL_WEIGHT_EXPONENT,
            GridHmmConstants.MAX_SIGNAL_WEIGHT_EXPONENT
        )
        if (swExp > 0.0 && m >= GridHmmConstants.SIGNAL_WEIGHT_MIN_ANCHORS && wSum > 0.0) {
            var obsSum = 0.0
            for (k in 0 until m) obsSum += selBaseW[k] * selObs[k]
            val obsMean = obsSum / wSum
            var newWSum = 0.0
            for (k in 0 until m) {
                val mult = 10.0.pow(swExp * (selObs[k] - obsMean) / 20.0)
                    .coerceIn(GridHmmConstants.SIGNAL_WEIGHT_MIN_MULT, GridHmmConstants.SIGNAL_WEIGHT_MAX_MULT)
                val w = selBaseW[k] * mult
                selW[k] = w
                newWSum += w
            }
            if (newWSum > 0.0) {
                val norm = wSum / newWSum
                for (k in 0 until m) selW[k] *= norm
            }
        }
        val centerW = if (engine.tuning.signalWeightAffectsCenter) selW else selBaseW

        val pos = RadioMapIndex.norm360(headingDeg) / 90.0
        val r0 = floor(pos).toInt() % 4
        val r1 = (r0 + 1) % 4
        val f = pos - floor(pos)
        val usePl = settings.pathLossSmoothing
        val roundSrc = if (usePl) index.roundPathLossFilled else index.roundFilled
        val t0 = roundSrc[r0]
        val t1 = roundSrc[r1]
        val tNearest = roundSrc[floor(pos + 0.5).toInt() % 4]
        val useNearest = engine.tuning.nearestDirection
        val omni = if (usePl) index.omniPathLossFilled else index.omniFilled
        val inv2s2 = 1.0 / (2.0 * effSigma * effSigma)
        val robust = settings.robustLikelihood

        val cap = if (robust) GridHmmConstants.LEGACY_ROBUST_CAP_DB else engine.tuning.huberCapDb
        val medianCenter = robust || engine.tuning.robustCenter

        for (c in 0 until n) {
            val base = c * a
            for (k in 0 until m) {
                val idx = base + selAnchor[k]
                val ref = if (blend <= 0.0) {
                    omni[idx].toDouble()
                } else {
                    val dir = if (useNearest) tNearest[idx].toDouble() else (1.0 - f) * t0[idx] + f * t1[idx]
                    if (blend >= 1.0) dir else blend * dir + (1.0 - blend) * omni[idx]
                }
                selErr[k] = selObs[k] - ref
            }
            val center = when {
                !diff -> 0.0
                useSparseSoftDiff -> {
                    val rawCenter = if (m >= 3 && medianCenter) {
                        weightedMedian(m, wSum, centerW)
                    } else {
                        var s = 0.0
                        for (k in 0 until m) s += centerW[k] * selErr[k]
                        s / wSum
                    }
                    rawCenter * (wSum / (wSum + GridHmmConstants.SPARSE_OFFSET_PRIOR_LAMBDA))
                }
                medianCenter -> weightedMedian(m, wSum, centerW)
                else -> {
                    var s = 0.0
                    for (k in 0 until m) s += centerW[k] * selErr[k]
                    s / wSum
                }
            }
            var cost = if (useSparseSoftDiff) {
                val bCap = center.coerceIn(-cap, cap)
                GridHmmConstants.SPARSE_OFFSET_PRIOR_LAMBDA * bCap * bCap
            } else 0.0
            for (k in 0 until m) {
                var d = selErr[k] - center
                if (d > cap) d = cap else if (d < -cap) d = -cap
                cost += selW[k] * d * d
            }
            targetLogL[c] += -effTemper * cost * inv2s2
        }
    }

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
}
