package co.onecheck.ones1ght.android.ble

//
//  BleRadioMap.kt
//  서버가 준 한 층의 전파지도(칸 + 등록 기기의 수집값)를 좌표 계산이 쓰는 모양으로 바꾼다.
//
//  · 서버는 등록 기기 것만 걸러서 준다. 가중치 같은 계산값은 오지 않는다 — 여기서 만든다([RadioMapIndex.build]).
//  · 칸 좌표는 수집한 그대로다(방 모서리가 0,0). 도면 좌표로 옮기는 값([offsetX]·[offsetY])은 따로 들고 있다가
//    좌표를 내보낼 때 더한다.
//  · 일부 칸만 수집한 지도(sparse)는 아직 다루지 않는다 — 그런 층은 좌표 없이 층만 알린다.
//  · Android 클래스를 쓰지 않는다(JVM 테스트로 그대로 돈다).
//

import co.onecheck.ones1ght.android.ble.tracking.MapCell
import co.onecheck.ones1ght.android.ble.tracking.RadioMapIndex
import co.onecheck.ones1ght.android.ble.tracking.RadioScanRow
import co.onecheck.ones1ght.android.model.BleAnchor
import co.onecheck.ones1ght.android.model.RadioMapDevice
import co.onecheck.ones1ght.android.model.ResRadioMap
import java.util.Locale

internal class BleRadioMap private constructor(
    val index: RadioMapIndex,
    /** 도면 좌표 = 칸 좌표 + 이 값. */
    val offsetX: Double,
    val offsetY: Double,
    /** 도면 위쪽을 볼 때의 나침반 값(도). 모르면 null. */
    val compassDeg: Double?,
    private val indexByAnchorId: Map<Long, Int>,
) {

    /** 계산에 들어간 등록 기기 수. */
    val deviceCount: Int get() = indexByAnchorId.size

    /** 등록 기기 번호([BleAnchor.id]) → 계산 안의 기기 번호. 계산에서 빠진 기기는 -1. */
    fun anchorIndex(anchorId: Long): Int = indexByAnchorId[anchorId] ?: -1

    /** 만든 결과 — 쓸 수 있는 지도이거나, 못 쓰는 사유. */
    sealed class Outcome {
        class Ready(val map: BleRadioMap) : Outcome()

        /** @param reason 로그에 실을 짧은 사유. */
        class Unusable(val reason: String) : Outcome()
    }

    internal companion object {
        /** 수집한 칸이 이보다 적은 지도로는 계산하지 않는다. */
        const val MIN_CELLS = 10

        private const val STATUS_BLOCKED = "BLOCKED"
        private const val MIN_GRID_SIZE_M = 0.1

        /**
         * @param anchors 이 층에 등록된 기기 — 이름을 여기서 가져온다(수집값에는 기기 번호와 주소만 온다).
         */
        fun from(res: ResRadioMap, anchors: List<BleAnchor>): Outcome {
            if (!res.hasMap) return Outcome.Unusable("no map")
            if (res.sparse) return Outcome.Unusable("sparse map")
            val gridSizeM = res.gridSizeM?.takeIf { it > MIN_GRID_SIZE_M } ?: return Outcome.Unusable("grid size")

            val collected = ArrayList<MapCell>()
            val blocked = ArrayList<MapCell>()
            var uncollected = 0
            for (c in res.cells) {
                val cell = MapCell(0, c.gridNo, c.gridX, c.gridY, c.x0, c.x1, c.y0, c.y1, c.cx, c.cy)
                when {
                    c.status == STATUS_BLOCKED -> blocked.add(cell.copy(index = -1))
                    c.scanCount > 0 -> collected.add(cell)
                    else -> uncollected += 1
                }
            }
            // 갈 수 있는데 수집하지 않은 칸이 있으면 빈 칸을 메우는 계산이 따로 필요하다 — 아직 없다.
            if (uncollected > 0) return Outcome.Unusable("uncollected cells=$uncollected")
            if (collected.size < MIN_CELLS) return Outcome.Unusable("cells=${collected.size}")

            // 등록 기기 하나는 신호원 하나다 — 이름으로 맞춘 기기에 수집 주소가 여럿이면 수집값이 많은 쪽만 쓴다.
            val byAnchor = LinkedHashMap<Long, RadioMapDevice>()
            for (d in res.devices) {
                if (d.mac.isBlank()) continue
                val kept = byAnchor[d.anchorId]
                if (kept == null || d.rssi.size > kept.rssi.size) byAnchor[d.anchorId] = d
            }
            val names = anchors.associate { it.id to it.name }
            val rows = ArrayList<RadioScanRow>(byAnchor.values.sumOf { it.rssi.size })
            for ((anchorId, d) in byAnchor) {
                val name = names[anchorId].orEmpty()
                val count = minOf(d.gridNo.size, d.round.size, d.rssi.size, d.hitCount.size)
                for (i in 0 until count) {
                    val rssi = d.rssi[i]
                    rows.add(
                        RadioScanRow(
                            gridNo = d.gridNo[i],
                            scanRound = d.round[i],
                            imuAngle = 0.0,
                            mac = d.mac,
                            name = name,
                            rssi = rssi,
                            // 최소·최대가 없는 줄은 이미 다듬은 대표값이다 — 한 번 더 깎이지 않게 대표값을 그대로 넣는다.
                            rssiMin = d.rssiMin.getOrNull(i) ?: rssi,
                            rssiMax = d.rssiMax.getOrNull(i) ?: rssi,
                            hitCount = d.hitCount[i],
                            isValidAnchor = true,
                        ),
                    )
                }
            }

            val index = try {
                RadioMapIndex.build(
                    validCells = collected,
                    blockedCells = blocked,
                    rows = rows,
                    gridSizeM = gridSizeM,
                    mapNorthOverrideDeg = res.mapNorthCompassDeg,
                )
            } catch (e: IllegalArgumentException) {
                // 층 전체에서 고르게 들린 기기가 모자라다.
                return Outcome.Unusable("devices=${byAnchor.size} (${e.message})")
            }

            val indexByAnchorId = HashMap<Long, Int>()
            for ((anchorId, d) in byAnchor) {
                index.anchorIndexByMac[d.mac.uppercase(Locale.ROOT)]?.let { indexByAnchorId[anchorId] = it }
            }
            return Outcome.Ready(BleRadioMap(index, res.offsetX, res.offsetY, res.mapNorthCompassDeg, indexByAnchorId))
        }
    }
}
