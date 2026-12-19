package co.onecheck.ones1ght.android.ble.tracking

import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.BASE_GRID_SIZE_M
import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.ESTIMATE_RADIUS_M
import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.NEAR_RADIUS_M
import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.NEIGHBOR_RADIUS_M
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

//
//  CellGraph.kt
//  칸끼리 어디로 갈 수 있는지. 지도를 받을 때 한 번만 만든다.
//
//  두 칸 사이를 막힌 칸(벽 · 기둥)이 가로막으면 「못 감」이다. 확률은 갈 수 있는 칸으로만 옮긴다.
//  칸이 기준(0.91m)보다 크면 반경을 칸 크기에 맞춰 늘린다.
//

internal class CellGraph(index: RadioMapIndex) {
    val n: Int = index.cellCount

    /** 칸 중심 좌표(m). */
    val cx = DoubleArray(n) { index.cells[it].cx }
    val cy = DoubleArray(n) { index.cells[it].cy }

    val gridScale: Double = max(1.0, index.gridSizeM / BASE_GRID_SIZE_M)

    /** 서 있을 때 확률이 번지는 반경. */
    val neighborRadiusM: Double = NEIGHBOR_RADIUS_M * gridScale

    /** 걸음으로 옮길 때 먼저 보는 반경. 걸음이 이보다 크면 갈 수 있는 칸 전체를 본다. */
    val nearRadiusM: Double = NEAR_RADIUS_M * gridScale

    /** 위치를 고를 때 한 덩어리로 묶는 반경. */
    val estimateRadiusM: Double = ESTIMATE_RADIUS_M * gridScale

    /** 칸마다: 갈 수 있고 [neighborRadiusM] 안인 칸(자기 제외). */
    val neighbors: Array<IntArray>

    /** 칸마다: 갈 수 있고 [nearRadiusM] 안인 칸(자기 포함). */
    val near: Array<IntArray>

    /** 칸마다: 갈 수 있는 모든 칸(자기 포함). */
    val allPassable: Array<IntArray>

    /** 칸마다: [estimateRadiusM] 안인 칸(벽과 무관, 자기 포함). */
    val withinEstimateRadius: Array<IntArray>

    init {
        val blocked = index.blockedCells
        val passable = Array(n) { BooleanArray(n) }
        for (i in 0 until n) {
            passable[i][i] = true
            for (j in i + 1 until n) {
                val ok = segmentClear(blocked, cx[i], cy[i], cx[j], cy[j])
                passable[i][j] = ok
                passable[j][i] = ok
            }
        }
        neighbors = Array(n) { i ->
            (0 until n).filter { j ->
                j != i && passable[i][j] && hypot(cx[j] - cx[i], cy[j] - cy[i]) <= neighborRadiusM
            }.toIntArray()
        }
        near = Array(n) { i ->
            (0 until n).filter { j -> passable[i][j] && hypot(cx[j] - cx[i], cy[j] - cy[i]) <= nearRadiusM }
                .toIntArray()
        }
        allPassable = Array(n) { i -> (0 until n).filter { j -> passable[i][j] }.toIntArray() }
        withinEstimateRadius = Array(n) { i ->
            (0 until n).filter { j -> hypot(cx[j] - cx[i], cy[j] - cy[i]) <= estimateRadiusM }.toIntArray()
        }
    }

    private companion object {
        /** 선분을 이 간격(m)으로 찍어 보며 막힌 칸 안에 들어가는지 본다. */
        const val SEGMENT_STEP_M = 0.05

        /** 막힌 칸 가장자리를 이만큼(m) 줄여 본다 — 벽에 스치는 선은 통과로 친다. */
        const val BLOCK_SHRINK_M = 0.02
    }

    private fun segmentClear(blocked: List<MapCell>, x0: Double, y0: Double, x1: Double, y1: Double): Boolean {
        if (blocked.isEmpty()) return true
        val minX = min(x0, x1)
        val maxX = max(x0, x1)
        val minY = min(y0, y1)
        val maxY = max(y0, y1)
        val candidates = blocked.filter { b ->
            b.x1 - BLOCK_SHRINK_M >= minX && b.x0 + BLOCK_SHRINK_M <= maxX &&
                b.y1 - BLOCK_SHRINK_M >= minY && b.y0 + BLOCK_SHRINK_M <= maxY
        }
        if (candidates.isEmpty()) return true
        val len = hypot(x1 - x0, y1 - y0)
        val steps = max(1, ceil(len / SEGMENT_STEP_M).toInt())
        for (s in 0..steps) {
            val t = s.toDouble() / steps
            val x = x0 + (x1 - x0) * t
            val y = y0 + (y1 - y0) * t
            for (b in candidates) {
                if (x > b.x0 + BLOCK_SHRINK_M && x < b.x1 - BLOCK_SHRINK_M &&
                    y > b.y0 + BLOCK_SHRINK_M && y < b.y1 - BLOCK_SHRINK_M
                ) return false
            }
        }
        return true
    }
}
