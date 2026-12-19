package co.onecheck.ones1ght.android.ble.tracking

import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.BASE_GRID_SIZE_M
import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.ESTIMATE_RADIUS_M
import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.FAR_RADIUS_M
import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.NEAR_RADIUS_M
import co.onecheck.ones1ght.android.ble.tracking.GridHmmConstants.NEIGHBOR_RADIUS_M
import kotlin.math.ceil
import kotlin.math.floor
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
//  · 칸 쌍은 [farRadiusM] 안에서만 본다. 예전엔 층 전체 쌍(칸 수의 제곱)을 막힌 칸 전부와 맞대어 봐서
//    2,000칸 층에서 13초, 3,500칸 층에서 51초가 걸렸다(메인 스레드 — 앱 응답 없음).
//  · 가까운 칸·막힌 칸은 [BUCKET_M] 칸짜리 바구니로 찾는다 — 쌍마다 막힌 칸 전부를 훑지 않는다.
//

internal class CellGraph(index: RadioMapIndex) {
    val n: Int = index.cellCount

    /** 칸 중심 좌표(m). */
    val cx = DoubleArray(n) { index.cells[it].cx }
    val cy = DoubleArray(n) { index.cells[it].cy }

    val gridScale: Double = max(1.0, index.gridSizeM / BASE_GRID_SIZE_M)

    /** 서 있을 때 확률이 번지는 반경. */
    val neighborRadiusM: Double = NEIGHBOR_RADIUS_M * gridScale

    /** 걸음으로 옮길 때 먼저 보는 반경. 걸음이 이보다 크면 [farRadiusM] 안을 본다. */
    val nearRadiusM: Double = NEAR_RADIUS_M * gridScale

    /** 걸음이 [nearRadiusM] 를 넘을 때 보는 반경. 이 밖의 칸은 한 번의 걸음으로 닿지 않는다(무게 0). */
    val farRadiusM: Double = FAR_RADIUS_M * gridScale

    /** 위치를 고를 때 한 덩어리로 묶는 반경. */
    val estimateRadiusM: Double = ESTIMATE_RADIUS_M * gridScale

    /** 칸마다: 갈 수 있고 [neighborRadiusM] 안인 칸(자기 제외). */
    val neighbors: Array<IntArray>

    /** 칸마다: 갈 수 있고 [nearRadiusM] 안인 칸(자기 포함). */
    val near: Array<IntArray>

    /** 칸마다: 갈 수 있고 [farRadiusM] 안인 칸(자기 포함). */
    val farPassable: Array<IntArray>

    /** 칸마다: [estimateRadiusM] 안인 칸(벽과 무관, 자기 포함). */
    val withinEstimateRadius: Array<IntArray>

    init {
        val cells = Buckets(n, { cx[it] }, { cy[it] })
        val walls = WallIndex(index.blockedCells)
        val linkRadius = max(farRadiusM, max(nearRadiusM, neighborRadiusM))
        val queryRadius = max(linkRadius, estimateRadiusM)

        val nb = Array(n) { IntList() }
        val nr = Array(n) { IntList() }
        val far = Array(n) { IntList() }
        val est = Array(n) { IntList() }
        for (i in 0 until n) {
            nr[i].add(i)
            far[i].add(i)
            cells.forEachWithin(cx[i], cy[i], queryRadius) { j ->
                val d = hypot(cx[j] - cx[i], cy[j] - cy[i])
                if (d <= estimateRadiusM) est[i].add(j)
                // 쌍은 한 번만 본다(i < j) — 막힘 판정은 방향과 무관하다.
                if (j > i && d <= linkRadius && walls.segmentClear(cx[i], cy[i], cx[j], cy[j])) {
                    if (d <= farRadiusM) { far[i].add(j); far[j].add(i) }
                    if (d <= nearRadiusM) { nr[i].add(j); nr[j].add(i) }
                    if (d <= neighborRadiusM) { nb[i].add(j); nb[j].add(i) }
                }
            }
        }
        // 칸 번호 순으로 둔다 — 확률을 더하는 순서가 예전(0 until n 으로 거른 목록)과 같다.
        neighbors = Array(n) { nb[it].sortedArray() }
        near = Array(n) { nr[it].sortedArray() }
        farPassable = Array(n) { far[it].sortedArray() }
        withinEstimateRadius = Array(n) { est[it].sortedArray() }
    }

    /** 늘어나는 int 목록 — 칸마다 몇십~몇백 개라 박싱 없이 담는다. */
    private class IntList {
        private var a = IntArray(8)
        private var size = 0

        fun add(v: Int) {
            if (size == a.size) a = a.copyOf(size * 2)
            a[size++] = v
        }

        val count: Int get() = size

        operator fun get(i: Int): Int = a[i]

        fun sortedArray(): IntArray = a.copyOf(size).also { it.sort() }
    }

    /** 점(칸 중심)을 [BUCKET_M] 바구니에 나눠 둔다 — 반경 안의 점만 빠르게 훑는다. */
    private class Buckets(count: Int, x: (Int) -> Double, y: (Int) -> Double) {
        private val map = HashMap<Long, IntList>()

        init {
            for (i in 0 until count) map.getOrPut(key(cell(x(i)), cell(y(i)))) { IntList() }.add(i)
        }

        fun forEachWithin(px: Double, py: Double, r: Double, action: (Int) -> Unit) {
            for (bx in cell(px - r)..cell(px + r)) {
                for (by in cell(py - r)..cell(py + r)) {
                    val list = map[key(bx, by)] ?: continue
                    for (q in 0 until list.count) action(list[q])
                }
            }
        }
    }

    /** 막힌 칸을 겹치는 바구니마다 넣어 둔다 — 선분이 지나는 바구니의 막힌 칸만 본다. */
    private class WallIndex(private val blocked: List<MapCell>) {
        private val map = HashMap<Long, IntList>()
        private val seen = IntArray(blocked.size)
        private var stamp = 0

        init {
            blocked.forEachIndexed { k, b ->
                for (bx in cell(b.x0)..cell(b.x1)) {
                    for (by in cell(b.y0)..cell(b.y1)) map.getOrPut(key(bx, by)) { IntList() }.add(k)
                }
            }
        }

        /** 예전 판정과 같다 — 선분을 [SEGMENT_STEP_M] 간격으로 찍어 막힌 칸(가장자리 [BLOCK_SHRINK_M] 줄임) 안에 들어가는지. */
        fun segmentClear(x0: Double, y0: Double, x1: Double, y1: Double): Boolean {
            if (blocked.isEmpty()) return true
            val minX = min(x0, x1)
            val maxX = max(x0, x1)
            val minY = min(y0, y1)
            val maxY = max(y0, y1)
            stamp += 1
            if (stamp == Int.MAX_VALUE) { seen.fill(0); stamp = 1 }
            val candidates = ArrayList<MapCell>(4)
            for (bx in cell(minX)..cell(maxX)) {
                for (by in cell(minY)..cell(maxY)) {
                    val list = map[key(bx, by)] ?: continue
                    for (q in 0 until list.count) {
                        val k = list[q]
                        if (seen[k] == stamp) continue
                        seen[k] = stamp
                        val b = blocked[k]
                        if (b.x1 - BLOCK_SHRINK_M >= minX && b.x0 + BLOCK_SHRINK_M <= maxX &&
                            b.y1 - BLOCK_SHRINK_M >= minY && b.y0 + BLOCK_SHRINK_M <= maxY
                        ) candidates.add(b)
                    }
                }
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

    private companion object {
        /** 선분을 이 간격(m)으로 찍어 보며 막힌 칸 안에 들어가는지 본다. */
        const val SEGMENT_STEP_M = 0.05

        /** 막힌 칸 가장자리를 이만큼(m) 줄여 본다 — 벽에 스치는 선은 통과로 친다. */
        const val BLOCK_SHRINK_M = 0.02

        /** 바구니 한 변(m). 칸(약 1 m) 몇 개가 들어가는 크기. */
        const val BUCKET_M = 2.0

        fun cell(v: Double): Int = floor(v / BUCKET_M).toInt()

        fun key(bx: Int, by: Int): Long = (bx.toLong() shl 32) or (by.toLong() and 0xFFFF_FFFFL)
    }
}
