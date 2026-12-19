package co.onecheck.ones1ght.android.ble.tracking

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

internal class PositionStabilizer(
    val index: RadioMapIndex,

    val useWallLogic: Boolean = DEFAULT_USE_WALL_LOGIC
) {
    companion object {
        const val DEFAULT_USE_WALL_LOGIC = false

        const val LOS_CLUSTER_RADIUS_M = 1.8

        const val LOS_TOP_K = 5

        const val ZUPT_CONFIRM_STILL_TICKS = 10

        const val ZUPT_WARMUP_OBS_UPDATES = 15

        const val SPREAD_NORM_M = 3.2

        const val LPF_WALK_BASE_ALPHA = 0.22
        const val LPF_WALK_GAIN_ALPHA = 0.34

        const val STILL_DEADBAND_M = 0.12
        const val LPF_STILL_BASE_ALPHA = 0.10
        const val LPF_STILL_GAIN_ALPHA = 0.20

        const val MAX_STEP_WALK_M = 0.12
        const val MAX_STEP_MOVE_M = 0.09
        const val MAX_STEP_STILL_M = 0.05

        const val SPARSE_LPF_WALK_BASE_ALPHA = 0.42
        const val SPARSE_LPF_WALK_GAIN_ALPHA = 0.36
        const val SPARSE_LPF_MOVE_BASE_ALPHA = 0.32
        const val SPARSE_LPF_MOVE_GAIN_ALPHA = 0.30
        const val SPARSE_MAX_STEP_WALK_M = 0.28
        const val SPARSE_MAX_STEP_MOVE_M = 0.18
        const val SPARSE_MAX_STEP_ZUPT_UNLOCK_M = 0.18
        const val SPARSE_ZUPT_UNLOCK_GAP_M = 4.0
        const val SPARSE_ZUPT_UNLOCK_MIN_CONF = 0.12
        const val SPARSE_ZUPT_UNLOCK_STREAK = 15

        const val ROOM_MARGIN_M = 0.15
        const val BLOCKED_MARGIN_M = 0.04
    }

    private val losClusterRadiusM: Double =
        LOS_CLUSTER_RADIUS_M * maxOf(1.0, index.gridSizeM / GridHmmConstants.BASE_GRID_SIZE_M)

    private val losWithin18: Array<IntArray> = Array(index.cellCount) { i ->
        val ci = index.cells[i]
        (0 until index.cellCount).filter { j ->
            val cj = index.cells[j]
            hypot(cj.cx - ci.cx, cj.cy - ci.cy) <= losClusterRadiusM && segmentClear(ci.cx, ci.cy, cj.cx, cj.cy)
        }.toIntArray()
    }

    private val within18: Array<IntArray> = Array(index.cellCount) { i ->
        val ci = index.cells[i]
        (0 until index.cellCount).filter { j ->
            val cj = index.cells[j]
            hypot(cj.cx - ci.cx, cj.cy - ci.cy) <= losClusterRadiusM
        }.toIntArray()
    }

    // 방의 범위 — 칸과 막힌 칸 전체를 감싸는 네모. 지도에서 읽는다(칸 좌표가 0,0 에서 시작한다고 가정하지 않는다).
    private val roomCells: List<MapCell> = index.cells + index.blockedCells
    private val roomMinX: Double = roomCells.minOfOrNull { it.x0 } ?: 0.0
    private val roomMaxX: Double = roomCells.maxOfOrNull { it.x1 } ?: 0.0
    private val roomMinY: Double = roomCells.minOfOrNull { it.y0 } ?: 0.0
    private val roomMaxY: Double = roomCells.maxOfOrNull { it.y1 } ?: 0.0

    private val spreadNormM: Double =
        if (index.isSparseMap) maxOf(SPREAD_NORM_M, (roomMaxX - roomMinX) * 0.25) else SPREAD_NORM_M

    private fun corridorIfEnabled(xM: Double, yM: Double): Triple<Double, Double, Boolean> =
        if (useWallLogic) projectToCorridor(xM, yM) else Triple(
            xM.coerceIn(roomMinX + ROOM_MARGIN_M, roomMaxX - ROOM_MARGIN_M),
            yM.coerceIn(roomMinY + ROOM_MARGIN_M, roomMaxY - ROOM_MARGIN_M),
            false
        )

    private var hasSmooth = false
    private var filterX = 0.0
    private var filterY = 0.0
    private var obsUpdates = 0
    private var stillStreakTicks = 0

    private var sparseUnlockStreak = 0

    var lastZuptFrozen: Boolean = false
        private set
    var lastCorridorClamped: Boolean = false
        private set
    var lastAlpha: Double = 0.0
        private set
    var lastSpatialSpreadM: Double = 0.0
        private set

    @Volatile
    var lastEstimate: Estimate? = null
        private set

    fun reset() {
        hasSmooth = false
        filterX = 0.0
        filterY = 0.0
        obsUpdates = 0
        stillStreakTicks = 0
        sparseUnlockStreak = 0
        lastZuptFrozen = false
        lastCorridorClamped = false
        lastAlpha = 0.0
        lastSpatialSpreadM = 0.0
        lastEstimate = null
    }

    fun setStartPosition(cellIndex: Int, xM: Double, yM: Double): Estimate {
        val (px, py, clamped) = corridorIfEnabled(xM, yM)
        hasSmooth = true
        filterX = px
        filterY = py
        obsUpdates = ZUPT_WARMUP_OBS_UPDATES + 1
        stillStreakTicks = 0
        sparseUnlockStreak = 0
        lastZuptFrozen = false
        lastCorridorClamped = clamped
        lastAlpha = 1.0
        lastSpatialSpreadM = 0.0
        val cell = index.cells[cellIndex]
        return Estimate(
            x = px, y = py, rawX = px, rawY = py,
            peakIndex = cellIndex, gridNo = cell.gridNo, gridX = cell.gridX, gridY = cell.gridY,
            confidence = 1.0, bleUsed = 0, initialized = true
        ).also { lastEstimate = it }
    }

    fun apply(
        engineEst: Estimate,
        belief: DoubleArray,
        motion: MotionState
    ): Estimate {
        val minBleObs = if (index.isSparseMap) 1 else 2
        if (engineEst.bleUsed >= minBleObs) obsUpdates++
        val isStationary = motion == MotionState.STATIONARY
        stillStreakTicks = if (isStationary) stillStreakTicks + 1 else 0
        if (!isStationary) sparseUnlockStreak = 0

        val (losRawX, losRawY) = computeLosTopKCentroid(engineEst.peakIndex, belief)

        val spreadM = computePosteriorSpreadM(belief)
        lastSpatialSpreadM = spreadM

        if (!engineEst.initialized) {
            filterX = losRawX
            filterY = losRawY
            lastZuptFrozen = false
            lastCorridorClamped = false
            lastAlpha = 0.0
            val out = engineEst.copy(x = filterX, y = filterY, rawX = losRawX, rawY = losRawY)
            lastEstimate = out
            return out
        }

        if (!hasSmooth || obsUpdates <= GridHmmConstants.INIT_SNAP_TICKS) {
            val (px, py, clamped) = corridorIfEnabled(losRawX, losRawY)
            filterX = px
            filterY = py
            hasSmooth = true
            lastZuptFrozen = false
            lastCorridorClamped = clamped
            lastAlpha = 1.0
        } else {
            val zuptUnlockBySparseBle = if (index.isSparseMap && isStationary) {
                val gapM = hypot(losRawX - filterX, losRawY - filterY)
                if (gapM >= SPARSE_ZUPT_UNLOCK_GAP_M && engineEst.confidence >= SPARSE_ZUPT_UNLOCK_MIN_CONF) {
                    sparseUnlockStreak++
                } else {
                    sparseUnlockStreak = 0
                }

                sparseUnlockStreak >= SPARSE_ZUPT_UNLOCK_STREAK
            } else {
                false
            }
            val zuptFrozen = isStationary &&
                stillStreakTicks >= ZUPT_CONFIRM_STILL_TICKS &&
                obsUpdates > ZUPT_WARMUP_OBS_UPDATES &&
                !zuptUnlockBySparseBle
            lastZuptFrozen = zuptFrozen

            if (zuptFrozen) {
                lastAlpha = 0.0
                lastCorridorClamped = false
            } else {
                val sharpness = (0.5 * engineEst.confidence + 0.5 * (1.0 - (spreadM / spreadNormM).coerceIn(0.0, 1.0)))
                    .coerceIn(0.0, 1.0)

                val alpha: Double
                val maxStepM: Double
                when {
                    isStationary -> {
                        val gap = hypot(losRawX - filterX, losRawY - filterY)
                        alpha = if (gap < STILL_DEADBAND_M) 0.0 else (LPF_STILL_BASE_ALPHA + LPF_STILL_GAIN_ALPHA * sharpness)
                        maxStepM = if (index.isSparseMap && zuptUnlockBySparseBle && gap >= 2.0) SPARSE_MAX_STEP_ZUPT_UNLOCK_M else MAX_STEP_STILL_M
                    }
                    else -> {
                        if (index.isSparseMap) {
                            if (motion == MotionState.WALKING) {
                                alpha = SPARSE_LPF_WALK_BASE_ALPHA + SPARSE_LPF_WALK_GAIN_ALPHA * sharpness
                                maxStepM = SPARSE_MAX_STEP_WALK_M
                            } else {
                                alpha = SPARSE_LPF_MOVE_BASE_ALPHA + SPARSE_LPF_MOVE_GAIN_ALPHA * sharpness
                                maxStepM = SPARSE_MAX_STEP_MOVE_M
                            }
                        } else {
                            alpha = LPF_WALK_BASE_ALPHA + LPF_WALK_GAIN_ALPHA * sharpness
                            maxStepM = if (motion == MotionState.WALKING) MAX_STEP_WALK_M else MAX_STEP_MOVE_M
                        }
                    }
                }
                lastAlpha = alpha

                var dx = alpha * (losRawX - filterX)
                var dy = alpha * (losRawY - filterY)
                val step = hypot(dx, dy)
                if (step > maxStepM && step > 1e-9) {
                    val scale = maxStepM / step
                    dx *= scale
                    dy *= scale
                }
                val candX = filterX + dx
                val candY = filterY + dy

                val (px, py, clamped) = corridorIfEnabled(candX, candY)
                filterX = px
                filterY = py
                lastCorridorClamped = clamped
            }
        }

        val cellIdx = index.cellIndexAt(filterX, filterY).takeIf { it >= 0 } ?: engineEst.peakIndex
        val cell = index.cells[cellIdx]
        val out = engineEst.copy(
            x = filterX,
            y = filterY,
            rawX = losRawX,
            rawY = losRawY,
            gridNo = cell.gridNo,
            gridX = cell.gridX,
            gridY = cell.gridY
        )
        lastEstimate = out
        return out
    }

    private fun computeLosTopKCentroid(peakIndex: Int, belief: DoubleArray): Pair<Double, Double> {
        val cands = (if (useWallLogic) losWithin18 else within18).getOrNull(peakIndex) ?: return Pair(index.cells[peakIndex].cx, index.cells[peakIndex].cy)
        val top = cands.sortedByDescending { belief[it] }.take(LOS_TOP_K)
        var wSum = 0.0
        var sx = 0.0
        var sy = 0.0
        for (ci in top) {
            val w = belief[ci]
            wSum += w
            sx += w * index.cells[ci].cx
            sy += w * index.cells[ci].cy
        }
        return if (wSum > 0.0) Pair(sx / wSum, sy / wSum) else Pair(index.cells[peakIndex].cx, index.cells[peakIndex].cy)
    }

    private fun computePosteriorSpreadM(belief: DoubleArray): Double {
        var mx = 0.0
        var my = 0.0
        for (i in 0 until index.cellCount) {
            val p = belief[i]
            mx += p * index.cells[i].cx
            my += p * index.cells[i].cy
        }
        var variance = 0.0
        for (i in 0 until index.cellCount) {
            val dx = index.cells[i].cx - mx
            val dy = index.cells[i].cy - my
            variance += belief[i] * (dx * dx + dy * dy)
        }
        return sqrt(variance.coerceAtLeast(0.0))
    }

    fun projectToCorridor(xM: Double, yM: Double): Triple<Double, Double, Boolean> {
        val minX = roomMinX + ROOM_MARGIN_M
        val maxX = roomMaxX - ROOM_MARGIN_M
        val minY = roomMinY + ROOM_MARGIN_M
        val maxY = roomMaxY - ROOM_MARGIN_M
        var x = xM.coerceIn(minX, maxX)
        var y = yM.coerceIn(minY, maxY)
        var clamped = false

        repeat(2) {
            val hit = index.blockedCells.firstOrNull { b ->
                x >= b.x0 && x <= b.x1 && y >= b.y0 && y <= b.y1
            } ?: return Triple(x, y, clamped)

            clamped = true
            val candidates = ArrayList<Triple<Double, Double, Double>>(4)
            if (hit.x0 - BLOCKED_MARGIN_M >= minX) {
                val nx = hit.x0 - BLOCKED_MARGIN_M
                candidates.add(Triple(abs(x - nx), nx, y))
            }
            if (hit.x1 + BLOCKED_MARGIN_M <= maxX) {
                val nx = hit.x1 + BLOCKED_MARGIN_M
                candidates.add(Triple(abs(nx - x), nx, y))
            }
            if (hit.y0 - BLOCKED_MARGIN_M >= minY) {
                val ny = hit.y0 - BLOCKED_MARGIN_M
                candidates.add(Triple(abs(y - ny), x, ny))
            }
            if (hit.y1 + BLOCKED_MARGIN_M <= maxY) {
                val ny = hit.y1 + BLOCKED_MARGIN_M
                candidates.add(Triple(abs(ny - y), x, ny))
            }
            candidates.sortBy { it.first }
            val safe = candidates.firstOrNull { (_, nx, ny) ->
                index.blockedCells.none { ob -> nx >= ob.x0 && nx <= ob.x1 && ny >= ob.y0 && ny <= ob.y1 }
            } ?: candidates.firstOrNull()
            if (safe != null) {
                x = safe.second
                y = safe.third
            }
        }
        return Triple(x, y, clamped)
    }

    private fun segmentClear(x0: Double, y0: Double, x1: Double, y1: Double): Boolean {
        if (index.blockedCells.isEmpty()) return true
        val shrink = 0.02
        val lx = minOf(x0, x1)
        val hx = maxOf(x0, x1)
        val ly = minOf(y0, y1)
        val hy = maxOf(y0, y1)
        val cands = index.blockedCells.filter { b ->
            b.x1 - shrink >= lx && b.x0 + shrink <= hx && b.y1 - shrink >= ly && b.y0 + shrink <= hy
        }
        if (cands.isEmpty()) return true
        val dist = hypot(x1 - x0, y1 - y0)
        val steps = maxOf(1, kotlin.math.ceil(dist / 0.05).toInt())
        for (s in 0..steps) {
            val t = s.toDouble() / steps
            val px = x0 + (x1 - x0) * t
            val py = y0 + (y1 - y0) * t
            for (b in cands) {
                if (px > b.x0 + shrink && px < b.x1 - shrink && py > b.y0 + shrink && py < b.y1 - shrink) {
                    return false
                }
            }
        }
        return true
    }
}
