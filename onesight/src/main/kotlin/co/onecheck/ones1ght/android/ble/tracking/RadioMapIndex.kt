package co.onecheck.ones1ght.android.ble.tracking

import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

// 측위에는 BLE 만 쓴다. Wi-Fi 는 넣지 않는다 — iOS 는 앱이 주변 Wi-Fi 를 스캔할 수 없고,
// Android 는 앱의 Wi-Fi 스캔 횟수를 OS 가 제한해서 좌표 계산에 쓸 만큼 자주 받을 수 없다.
//
// 지도는 폰을 손에 들고 칸마다 네 방향(도면 위 · 오른쪽 · 아래 · 왼쪽)으로 수집한 것만 받는다.
// 서버가 그렇게 수집한 값만 보관한다.

internal data class MapCell(
    val index: Int,
    val gridNo: Int,
    val gridX: Int,
    val gridY: Int,
    val x0: Double,
    val x1: Double,
    val y0: Double,
    val y1: Double,
    val cx: Double,
    val cy: Double
)

internal data class RadioScanRow(
    val gridNo: Int,
    val scanRound: Int,
    val imuAngle: Double,
    val mac: String,
    val name: String,
    val rssi: Int,
    val rssiMin: Int,
    val rssiMax: Int,
    val hitCount: Int,
    val isValidAnchor: Boolean,
    val macType: String = "",
    val filterTag: String = ""
)

internal data class RadioAnchor(
    val index: Int,
    val mac: String,
    val name: String,

    val coverageCells: Int,

    val meanRssi: Double,

    val weight: Double,
    val isTv: Boolean,

    val floorRssi: Double,

    val isSparse: Boolean = false
)

internal data class AnchorCorrelation(
    val nameA: String,
    val nameB: String,
    val r: Double,
    val downWeighted: Boolean
)

internal class RadioMapIndex private constructor(
    val cells: List<MapCell>,
    val blockedCells: List<MapCell>,
    val anchors: List<RadioAnchor>,

    val byRoundRaw: Array<FloatArray>,

    val omniFilled: FloatArray,

    val roundFilled: Array<FloatArray>,

    val omniPathLossFilled: FloatArray,

    val roundPathLossFilled: Array<FloatArray>,

    val mapNorthMedianDeg: Double,

    val strongCells: Array<BooleanArray>,
    val correlations: List<AnchorCorrelation>,
    val rowsUsed: Int,

    /** 칸 한 변(m). 층마다 서버가 준 값이다. 기본값을 두지 않는다 — 빠뜨리면 다른 층의 값으로 계산하게 된다. */
    val gridSizeM: Double,

    val collectedCellCount: Int = cells.size,

    val isInterpolatedCell: BooleanArray = BooleanArray(cells.size),

    val isSparseMap: Boolean = false,

    val mapNorthOverrideDeg: Double? = null
) {
    val cellCount: Int get() = cells.size
    val interpolatedCellCount: Int get() = (cellCount - collectedCellCount).coerceAtLeast(0)
    val anchorCount: Int get() = anchors.size

    val anchorIndexByMac: Map<String, Int> = anchors.associate { it.mac to it.index }
    private val cellIndexByGridNo: Map<Int, Int> = cells.associate { it.gridNo to it.index }

    fun cellIndexOfGridNo(gridNo: Int): Int = cellIndexByGridNo[gridNo] ?: -1

    fun cellIndexAt(xM: Double, yM: Double): Int {
        for (c in cells) {
            if (xM >= c.x0 && xM <= c.x1 && yM >= c.y0 && yM <= c.y1) return c.index
        }
        return -1
    }

    fun blockedCellAt(xM: Double, yM: Double): MapCell? {
        return blockedCells.firstOrNull { xM >= it.x0 && xM <= it.x1 && yM >= it.y0 && yM <= it.y1 }
    }

    companion object {
        const val COVERAGE_RATIO = 0.8
        const val MIN_STRICT_ANCHORS = 3
        const val BLE_MIN_HITS = 5
        const val STRONG_RSSI_DBM = -48.0
        const val DISPLAY_NAME_MARKER = "[TV]"
        const val DUP_CORRELATION = 0.78
        const val DUP_WEIGHT = 0.5
        const val MISSING_FLOOR_MARGIN_DB = 3.0

        const val SPARSE_COVERAGE_RATIO = 0.6
        const val SPARSE_MIN_MEAN_DBM = -75.0
        const val SPARSE_SMOOTH_RADIUS_M = 1.2
        const val SPARSE_WEIGHT = 0.5

        const val DEFAULT_PATH_LOSS_BLEND = 0.30
        const val PATH_LOSS_HEIGHT_DIFF_M = 1.4
        const val PATH_LOSS_MIN_R2 = 0.45
        const val PATH_LOSS_MIN_N = 0.8
        const val PATH_LOSS_MAX_N = 3.5

        /** 기기 자리를 맞출 때 보는 후보 칸 수 — 그 기기가 가장 세게 들린 칸부터. */
        const val ANCHOR_FIT_CANDIDATES = 64

        /**
         * 기기 [ai] 의 자리를 맞출 후보 칸 — 칸 번호 오름차순.
         *
         * 칸이 [ANCHOR_FIT_CANDIDATES] 이하면 모든 칸이다(예전과 같다 — 들리지 않은 칸도 후보다). 더 많으면 그 기기의
         * 수집값([omniRaw])이 센 순서로 위 [ANCHOR_FIT_CANDIDATES] 칸이다 — 들리지 않은 칸(NaN)은 빼고, 같은 값이면 칸 번호가
         * 작은 것 먼저. Android·iOS 공통 규칙이다.
         *
         * @param omniRaw 칸 × 기기 수집값(`ci * anchorCount + ai`).
         */
        internal fun anchorFitCandidates(omniRaw: FloatArray, anchorCount: Int, ai: Int, n: Int): IntArray {
            if (n <= ANCHOR_FIT_CANDIDATES) return IntArray(n) { it }
            val heard = (0 until n).filter { !omniRaw[it * anchorCount + ai].isNaN() }
            return heard
                .sortedWith(compareByDescending<Int> { omniRaw[it * anchorCount + ai] }.thenBy { it })
                .take(ANCHOR_FIT_CANDIDATES)
                .sorted()
                .toIntArray()
        }

        /** (칸 번호, 회차) → 하나의 키. 칸 번호 위 32비트·회차 아래 32비트로 묶는다 — 어느 칸 번호에서도 넘치거나 겹치지 않는다(iOS 와 같은 방식). */
        internal fun cellRoundKey(gridNo: Int, round: Int): Long = (gridNo.toLong() shl 32) or (round.toLong() and 0xFFFF_FFFFL)

        fun cleanRssi(rssi: Int, hitCount: Int, rssiMax: Int, rssiMin: Int): Double {
            return if (hitCount >= 4) {
                (rssi.toDouble() * hitCount - rssiMax - rssiMin) / (hitCount - 2.0)
            } else {
                rssi.toDouble()
            }
        }

        fun norm360(deg: Double): Double = ((deg % 360.0) + 360.0) % 360.0

        fun norm180(deg: Double): Double {
            var d = norm360(deg)
            if (d > 180.0) d -= 360.0
            return d
        }

        fun circularMeanDeg(values: Collection<Double>): Double {
            var s = 0.0
            var c = 0.0
            for (v in values) {
                val r = Math.toRadians(v)
                s += sin(r)
                c += cos(r)
            }
            return norm360(Math.toDegrees(atan2(s, c)))
        }

        fun circularMedianDeg(values: List<Double>): Double {
            var best = Double.NaN
            var bestCost = Double.MAX_VALUE
            for (cand in values) {
                var cost = 0.0
                for (v in values) cost += abs(norm180(v - cand))
                if (cost < bestCost) {
                    bestCost = cost
                    best = cand
                }
            }
            return norm360(best)
        }

        private fun pearson(a: DoubleArray, b: DoubleArray): Double {
            val n = a.size
            if (n < 3) return 0.0
            val ma = a.average()
            val mb = b.average()
            var num = 0.0
            var da = 0.0
            var db = 0.0
            for (i in 0 until n) {
                num += (a[i] - ma) * (b[i] - mb)
                da += (a[i] - ma) * (a[i] - ma)
                db += (b[i] - mb) * (b[i] - mb)
            }
            val den = sqrt(da * db)
            return if (den <= 0.0) 0.0 else num / den
        }

        fun build(
            validCells: List<MapCell>,
            blockedCells: List<MapCell>,
            rows: List<RadioScanRow>,

            sparseBle: Boolean = false,
            sparseWeight: Double = SPARSE_WEIGHT,

            pathLossSmoothBlend: Double = DEFAULT_PATH_LOSS_BLEND,

            emptyWalkableCells: List<MapCell> = emptyList(),

            gridSizeM: Double,

            mapNorthOverrideDeg: Double? = null
        ): RadioMapIndex {
            require(validCells.isNotEmpty()) { "radio map has no collected cell" }
            val collectedSorted = validCells.sortedBy { it.gridNo }
            val collectedGridNos = collectedSorted.map { it.gridNo }.toSet()
            val extraEmpty = emptyWalkableCells.filter { it.gridNo !in collectedGridNos }
            val cells = (collectedSorted + extraEmpty)
                .distinctBy { it.gridNo }
                .sortedBy { it.gridNo }
                .mapIndexed { i, c -> c.copy(index = i) }
            val n = cells.size
            val nCollected = collectedSorted.size
            val isCollected = BooleanArray(n) { cells[it].gridNo in collectedGridNos }
            val isInterpolated = BooleanArray(n) { !isCollected[it] }
            val idxByGrid = HashMap<Int, Int>(n * 2)
            for (c in cells) idxByGrid[c.gridNo] = c.index
            val usable = rows.filter { it.gridNo in collectedGridNos && it.scanRound in 1..4 && it.rssi in -120..-1 }

            val coverageThreshold = floor(COVERAGE_RATIO * nCollected).toInt()
            val bleCoverage = HashMap<String, MutableSet<Int>>()
            val names = HashMap<String, String>()
            val bleAnyCoverage = HashMap<String, MutableSet<Int>>()
            val bleAnySum = HashMap<String, Double>()
            val bleAnyCnt = HashMap<String, Int>()
            for (r in usable) {
                val mac = r.mac.uppercase(Locale.ROOT)
                val nm = r.name.trim()
                if (nm.isNotEmpty() && nm != "N/A") names[mac] = nm
                if (!r.isValidAnchor) continue
                bleAnyCoverage.getOrPut(mac) { HashSet() }.add(r.gridNo)
                bleAnySum[mac] = (bleAnySum[mac] ?: 0.0) + r.rssi
                bleAnyCnt[mac] = (bleAnyCnt[mac] ?: 0) + 1
                if (r.hitCount >= BLE_MIN_HITS) {
                    bleCoverage.getOrPut(mac) { HashSet() }.add(r.gridNo)
                }
            }
            val strictBleMacs = bleCoverage.filter { it.value.size >= coverageThreshold }.keys.sorted()
            require(extraEmpty.isEmpty() && strictBleMacs.size >= MIN_STRICT_ANCHORS) {
                "radio map needs $MIN_STRICT_ANCHORS+ fixed devices heard across the floor (got ${strictBleMacs.size})"
            }
            val useSparsePipeline = false

            val bleMacs: List<String>
            val sparseMacs: List<String>
            val sparseBaseWeights: Map<String, Double>
            val sparseObservedCells: Map<String, Int>
            if (useSparsePipeline) {
                error("sparse radio map is not supported")
            } else {
                bleMacs = strictBleMacs

                sparseMacs = if (!sparseBle) emptyList() else bleAnyCoverage.filter { (mac, set) ->
                    mac !in bleMacs && set.size >= floor(SPARSE_COVERAGE_RATIO * nCollected).toInt() &&
                        (bleAnySum[mac] ?: -200.0) / (bleAnyCnt[mac] ?: 1) >= SPARSE_MIN_MEAN_DBM
                }.keys.sorted()
                sparseBaseWeights = emptyMap()
                sparseObservedCells = emptyMap()
            }
            val bleAll = bleMacs + sparseMacs
            val macs = bleAll
            val a = macs.size
            val anchorIdx = HashMap<String, Int>()
            macs.forEachIndexed { i, m -> anchorIdx[m] = i }

            val sums = Array(4) { DoubleArray(n * a) }
            val cnts = Array(4) { IntArray(n * a) }
            for (r in usable) {
                val mac = r.mac.uppercase(Locale.ROOT)
                val ai = anchorIdx[mac] ?: continue
                val isSparse = ai >= bleMacs.size
                if (!useSparsePipeline) {
                    if (!r.isValidAnchor) continue
                    if (!isSparse && r.hitCount < BLE_MIN_HITS) continue
                }
                val k = idxByGrid.getValue(r.gridNo) * a + ai
                sums[r.scanRound - 1][k] += cleanRssi(r.rssi, r.hitCount, r.rssiMax, r.rssiMin)
                cnts[r.scanRound - 1][k] += 1
            }
            val byRoundRaw = Array(4) { rd ->
                FloatArray(n * a) { k -> if (cnts[rd][k] > 0) (sums[rd][k] / cnts[rd][k]).toFloat() else Float.NaN }
            }
            val omniRaw = FloatArray(n * a) { k ->
                var s = 0.0
                var c = 0
                for (rd in 0 until 4) {
                    val v = byRoundRaw[rd][k]
                    if (!v.isNaN()) {
                        s += v
                        c++
                    }
                }
                if (c > 0) (s / c).toFloat() else Float.NaN
            }

            if (!useSparsePipeline) {
                for (ai in bleMacs.size until bleAll.size) {
                    val raw = DoubleArray(n) { ci ->
                        var sm = 0.0
                        var c = 0
                        for (rd in 0 until 4) {
                            val k = ci * a + ai
                            sm += sums[rd][k]
                            c += cnts[rd][k]
                        }
                        if (c > 0) sm / c else Double.NaN
                    }
                    val have = raw.filter { !it.isNaN() }
                    val mean = if (have.isEmpty()) -100.0 else have.average()
                    for (ci in 0 until n) {
                        var sm = 0.0
                        var c = 0
                        for (cj in 0 until n) {
                            if (raw[cj].isNaN()) continue
                            if (hypot(cells[cj].cx - cells[ci].cx, cells[cj].cy - cells[ci].cy) <= SPARSE_SMOOTH_RADIUS_M) {
                                sm += raw[cj]
                                c++
                            }
                        }
                        omniRaw[ci * a + ai] = (if (c > 0) sm / c else mean).toFloat()
                        for (rd in 0 until 4) byRoundRaw[rd][ci * a + ai] = Float.NaN
                    }
                }
            }

            val floors = DoubleArray(a)
            val means = DoubleArray(a)
            val coverages = IntArray(a)
            for (ai in 0 until a) {
                var mn = Double.MAX_VALUE
                var s = 0.0
                var c = 0
                for (ci in 0 until n) {
                    if (!isCollected[ci]) continue
                    val v = omniRaw[ci * a + ai]
                    if (!v.isNaN()) {
                        mn = minOf(mn, v.toDouble())
                        s += v
                        c++
                    }
                }
                floors[ai] = if (c > 0) mn - MISSING_FLOOR_MARGIN_DB else -100.0
                means[ai] = if (c > 0) s / c else -100.0
                coverages[ai] = c
            }
            val omniFilled = FloatArray(n * a) { k ->
                val v = omniRaw[k]
                if (v.isNaN()) floors[k % a].toFloat() else v
            }
            val roundFilled = Array(4) { rd ->
                FloatArray(n * a) { k ->
                    val v = byRoundRaw[rd][k]
                    if (v.isNaN()) omniFilled[k] else v
                }
            }

            val omniPathLossFilled = omniFilled.copyOf()
            val roundPathLossFilled = Array(4) { rd -> roundFilled[rd].copyOf() }
            val plBlend = pathLossSmoothBlend.coerceIn(0.0, 0.5)
            if (plBlend > 0.0 && n >= 10) {
                val dz2 = PATH_LOSS_HEIGHT_DIFF_M * PATH_LOSS_HEIGHT_DIFF_M
                val logD = DoubleArray(n)
                for (ai in bleMacs.indices) {
                    var obsCnt = 0
                    var ySum = 0.0
                    for (ci in 0 until n) {
                        val v = omniRaw[ci * a + ai]
                        if (!v.isNaN()) {
                            obsCnt++
                            ySum += v.toDouble()
                        }
                    }
                    if (obsCnt < 10) continue
                    val yMean = ySum / obsCnt
                    var ssTot = 0.0
                    for (ci in 0 until n) {
                        val v = omniRaw[ci * a + ai]
                        if (!v.isNaN()) {
                            val dy = v.toDouble() - yMean
                            ssTot += dy * dy
                        }
                    }
                    if (ssTot <= 1e-6) continue

                    var bestR2 = -1.0
                    var bestR0 = 0.0
                    var bestN = 0.0
                    var bestCand = -1
                    // 기기 자리 후보는 이 기기가 가장 세게 들린 칸들만 본다 — 모든 칸을 보면 기기 수 × 칸 수² 라
                    // 3,500칸 층에서 수 초가 걸렸다. 후보는 칸 번호 오름차순이라 같은 R² 면 예전처럼 번호가 작은 칸이 남는다.
                    for (cand in anchorFitCandidates(omniRaw, a, ai, n)) {
                        val ax = cells[cand].cx
                        val ay = cells[cand].cy
                        var xSum = 0.0
                        for (ci in 0 until n) {
                            val dx = cells[ci].cx - ax
                            val dy = cells[ci].cy - ay
                            val lx = log10(sqrt(dx * dx + dy * dy + dz2))
                            logD[ci] = lx
                            if (!omniRaw[ci * a + ai].isNaN()) xSum += lx
                        }
                        val xMean = xSum / obsCnt
                        var sxx = 0.0
                        var sxy = 0.0
                        for (ci in 0 until n) {
                            val v = omniRaw[ci * a + ai]
                            if (!v.isNaN()) {
                                val dx = logD[ci] - xMean
                                sxx += dx * dx
                                sxy += dx * (v.toDouble() - yMean)
                            }
                        }
                        if (sxx <= 1e-9) continue
                        val slope = sxy / sxx
                        val nFit = -slope / 10.0
                        if (nFit !in PATH_LOSS_MIN_N..PATH_LOSS_MAX_N) continue
                        val r0Fit = yMean - slope * xMean
                        var ssRes = 0.0
                        for (ci in 0 until n) {
                            val v = omniRaw[ci * a + ai]
                            if (!v.isNaN()) {
                                val err = v.toDouble() - (r0Fit + slope * logD[ci])
                                ssRes += err * err
                            }
                        }
                        val r2 = 1.0 - ssRes / ssTot
                        if (r2 > bestR2) {
                            bestR2 = r2
                            bestR0 = r0Fit
                            bestN = nFit
                            bestCand = cand
                        }
                    }
                    if (bestCand >= 0 && bestR2 >= PATH_LOSS_MIN_R2) {
                        val ax = cells[bestCand].cx
                        val ay = cells[bestCand].cy
                        for (ci in 0 until n) {
                            val k = ci * a + ai
                            val dx = cells[ci].cx - ax
                            val dy = cells[ci].cy - ay
                            val pred = bestR0 - 10.0 * bestN * log10(sqrt(dx * dx + dy * dy + dz2))
                            val oldOmni = omniFilled[k].toDouble()
                            val newOmni = (1.0 - plBlend) * oldOmni + plBlend * pred
                            val shift = newOmni - oldOmni
                            omniPathLossFilled[k] = newOmni.toFloat()
                            for (rd in 0 until 4) {
                                roundPathLossFilled[rd][k] = (roundFilled[rd][k].toDouble() + shift).toFloat()
                            }
                        }
                    }
                }
            }

            val isTv = BooleanArray(a) { i ->
                val nm = names[macs[i]].orEmpty()
                i < bleMacs.size && nm.contains(DISPLAY_NAME_MARKER, ignoreCase = true)
            }
            val weights = DoubleArray(a) { i ->
                if (useSparsePipeline) {
                    sparseBaseWeights[macs[i]] ?: sparseWeight
                } else if (i >= bleMacs.size) {
                    sparseWeight
                } else {
                    1.0
                }
            }
            val correlations = ArrayList<AnchorCorrelation>()
            val corrRange = if (useSparsePipeline) bleAll.indices else bleMacs.indices
            for (i in corrRange) {
                for (j in i + 1 until corrRange.last + 1) {
                    val xa = ArrayList<Double>()
                    val xb = ArrayList<Double>()
                    for (ci in 0 until n) {
                        if (!isCollected[ci]) continue
                        val va = omniRaw[ci * a + i]
                        val vb = omniRaw[ci * a + j]
                        if (!va.isNaN() && !vb.isNaN()) {
                            xa.add(va.toDouble())
                            xb.add(vb.toDouble())
                        }
                    }
                    val r = pearson(xa.toDoubleArray(), xb.toDoubleArray())
                    val dup = if (useSparsePipeline) {
                        val sameName = !names[macs[i]].isNullOrBlank() && names[macs[i]] == names[macs[j]]
                        val meanAbsDiff = if (xa.isEmpty()) 99.0 else xa.indices.map { abs(xa[it] - xb[it]) }.average()
                        xa.size >= 5 && r > 0.85 && (sameName || meanAbsDiff < 3.0) && !isTv[i] && !isTv[j]
                    } else {
                        r > DUP_CORRELATION && !isTv[i] && !isTv[j]
                    }
                    if (dup) {
                        weights[i] = minOf(weights[i], DUP_WEIGHT)
                        weights[j] = minOf(weights[j], DUP_WEIGHT)
                    }
                    if (r > 0.6) {
                        correlations.add(
                            AnchorCorrelation(
                                names[macs[i]] ?: macs[i], names[macs[j]] ?: macs[j], r, dup
                            )
                        )
                    }
                }
            }

            val anchors = macs.mapIndexed { i, mac ->
                RadioAnchor(
                    index = i,
                    mac = mac,
                    name = names[mac] ?: "N/A",
                    coverageCells = when {
                        useSparsePipeline -> sparseObservedCells[mac] ?: coverages[i]
                        i >= bleMacs.size -> bleAnyCoverage[mac]?.size ?: 0
                        else -> coverages[i]
                    },
                    meanRssi = means[i],
                    weight = weights[i],
                    isTv = isTv[i],
                    floorRssi = floors[i],
                    isSparse = i >= bleMacs.size
                )
            }

            val anglesByCellRound = HashMap<Long, MutableList<Double>>()
            for (r in usable) {
                val key = cellRoundKey(r.gridNo, r.scanRound)
                anglesByCellRound.getOrPut(key) { ArrayList() }.add(r.imuAngle)
            }
            val roundMedians = DoubleArray(4) { Double.NaN }
            for (rd in 1..4) {
                val perCell = cells.mapNotNull { c ->
                    anglesByCellRound[cellRoundKey(c.gridNo, rd)]?.let { circularMeanDeg(it) }
                }
                if (perCell.isNotEmpty()) roundMedians[rd - 1] = circularMedianDeg(perCell)
            }
            val mapNorth = if (!roundMedians[0].isNaN()) {
                roundMedians[0]
            } else {
                val est = (1..3).filter { !roundMedians[it].isNaN() }.map { roundMedians[it] - it * 90.0 }
                if (est.isEmpty()) 0.0 else circularMeanDeg(est)
            }

            val strong = Array(a) { ai ->
                if (!useSparsePipeline) {
                    BooleanArray(n) { ci ->
                        val v = omniRaw[ci * a + ai]
                        ai < bleMacs.size && isCollected[ci] && !v.isNaN() && v >= STRONG_RSSI_DBM
                    }
                } else if (ai < bleMacs.size) {
                    var peakV = -120.0
                    for (ci in 0 until n) {
                        if (!isCollected[ci]) continue
                        val v = omniRaw[ci * a + ai]
                        if (!v.isNaN() && v > peakV) peakV = v.toDouble()
                    }
                    val thr = maxOf(-80.0, peakV - 5.5)
                    BooleanArray(n) { ci -> peakV > -100.0 && omniFilled[ci * a + ai] >= thr }
                } else {
                    BooleanArray(n)
                }
            }

            return RadioMapIndex(
                cells = cells,
                blockedCells = blockedCells.sortedBy { it.gridNo }.map { it.copy(index = -1) },
                anchors = anchors,
                byRoundRaw = byRoundRaw,
                omniFilled = omniFilled,
                roundFilled = roundFilled,
                omniPathLossFilled = omniPathLossFilled,
                roundPathLossFilled = roundPathLossFilled,
                mapNorthMedianDeg = mapNorth,
                strongCells = strong,
                correlations = correlations.sortedByDescending { it.r },
                rowsUsed = usable.size,
                gridSizeM = gridSizeM,
                collectedCellCount = nCollected,
                isInterpolatedCell = isInterpolated,
                isSparseMap = useSparsePipeline,
                mapNorthOverrideDeg = mapNorthOverrideDeg
            )
        }
    }
}
