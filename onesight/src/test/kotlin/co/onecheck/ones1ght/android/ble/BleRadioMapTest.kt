package co.onecheck.ones1ght.android.ble

import co.onecheck.ones1ght.android.model.BleAnchor
import co.onecheck.ones1ght.android.model.RadioMapDevice
import co.onecheck.ones1ght.android.model.ResRadioMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 서버가 준 전파지도 → 좌표 계산이 쓰는 모양. 값은 전부 지어낸 것이다([RadioMapFixture]). */
class BleRadioMapTest {

    private fun ready(res: ResRadioMap, anchors: List<BleAnchor> = RadioMapFixture.anchors()): BleRadioMap {
        val outcome = BleRadioMap.from(res, anchors)
        assertTrue("쓸 수 있는 지도여야 한다: ${(outcome as? BleRadioMap.Outcome.Unusable)?.reason}", outcome is BleRadioMap.Outcome.Ready)
        return (outcome as BleRadioMap.Outcome.Ready).map
    }

    private fun unusable(res: ResRadioMap): String {
        val outcome = BleRadioMap.from(res, RadioMapFixture.anchors())
        assertTrue("못 쓰는 지도여야 한다", outcome is BleRadioMap.Outcome.Unusable)
        return (outcome as BleRadioMap.Outcome.Unusable).reason
    }

    @Test fun buildsCellsDevicesAndOffset() {
        val map = ready(RadioMapFixture.response())

        assertEquals("막힌 칸은 갈 수 있는 칸에서 빠진다", RadioMapFixture.COLS * RadioMapFixture.ROWS - 1, map.index.cellCount)
        assertEquals(listOf(RadioMapFixture.BLOCKED_GRID_NO), map.index.blockedCells.map { it.gridNo })
        assertEquals(1.0, map.index.gridSizeM, 1e-9)
        assertEquals(4, map.index.anchorCount)
        assertEquals(4, map.deviceCount)
        assertEquals(RadioMapFixture.OFFSET_X, map.offsetX, 1e-9)
        assertEquals(RadioMapFixture.OFFSET_Y, map.offsetY, 1e-9)
        assertEquals(90.0, map.compassDeg!!, 1e-9)

        val indexes = RadioMapFixture.devices.map { map.anchorIndex(it.id) }
        assertEquals("등록 기기마다 계산 안의 번호가 하나씩 있다", setOf(0, 1, 2, 3), indexes.toSet())
        assertEquals(-1, map.anchorIndex(999))
    }

    @Test fun compassValueMayBeMissing() {
        assertNull(ready(RadioMapFixture.response(compassDeg = null)).compassDeg)
    }

    @Test fun floorsThatCannotBeUsed_sayWhy() {
        assertEquals("no map", unusable(ResRadioMap(hasMap = false)))
        assertEquals("sparse map", unusable(RadioMapFixture.response().copy(sparse = true)))
        assertEquals("grid size", unusable(RadioMapFixture.response().copy(gridSizeM = null)))
        assertEquals("grid size", unusable(RadioMapFixture.response().copy(gridSizeM = 0.0)))
    }

    @Test fun walkableCellThatWasNotCollected_isNotSupportedYet() {
        val cells = RadioMapFixture.cells().map { if (it.gridNo == 5) it.copy(scanCount = 0) else it }

        assertEquals("uncollected cells=1", unusable(RadioMapFixture.response(cells = cells)))
    }

    @Test fun tooFewCells() {
        val cells = RadioMapFixture.cells().filter { it.gridNo <= 9 }

        assertEquals("cells=9", unusable(RadioMapFixture.response(cells = cells)))
    }

    @Test fun fewerThanThreeDevicesHeardAcrossTheFloor() {
        val two = RadioMapFixture.devices.take(2).map { RadioMapFixture.device(it) }

        assertTrue(unusable(RadioMapFixture.response(devices = two)).startsWith("devices=2"))
    }

    @Test fun deviceHeardInOnlyAFewCells_isLeftOutOfTheCalculation() {
        val few = RadioMapFixture.cells().filter { it.gridNo <= 8 }
        val extra = RadioMapFixture.device(RadioMapFixture.Device(15, "02:00:00:00:00:A5", 4.0, 0.0), few)
        val devices = RadioMapFixture.devices.map { RadioMapFixture.device(it) } + extra
        val anchors = RadioMapFixture.anchors() + BleAnchor(15, "Anchor 15", "02:00:00:00:00:A5")

        val map = ready(RadioMapFixture.response(devices = devices), anchors)

        assertEquals(4, map.deviceCount)
        assertEquals(-1, map.anchorIndex(15))
    }

    @Test fun twoCollectedAddressesForOneRegisteredDevice_keepsTheOneWithMoreRows() {
        val first = RadioMapFixture.devices[0]
        val few = RadioMapFixture.cells().filter { it.gridNo <= 8 }
        val shadow = RadioMapFixture.device(RadioMapFixture.Device(first.id, "02:00:00:00:00:B1", first.x, first.y), few)
        val devices = listOf(shadow) + RadioMapFixture.devices.map { RadioMapFixture.device(it) }

        val map = ready(RadioMapFixture.response(devices = devices))

        assertEquals(4, map.index.anchorCount)
        assertEquals("수집값이 많은 주소를 쓴다", first.mac, map.index.anchors[map.anchorIndex(first.id)].mac)
    }

    /** 최소·최대가 있으면 양끝 하나씩을 뺀 평균을, 없으면(null) 대표값을 그대로 쓴다. */
    @Test fun minAndMaxTrimTheValue_missingOnesLeaveItAsIs() {
        fun valueOfFirstCell(change: (RadioMapDevice) -> RadioMapDevice): Float {
            val devices = RadioMapFixture.devices.map { RadioMapFixture.device(it) }
            val map = ready(RadioMapFixture.response(devices = listOf(change(devices[0])) + devices.drop(1)))
            val a = map.index.anchorCount
            val cell = map.index.cellIndexOfGridNo(1)
            return map.index.byRoundRaw[0][cell * a + map.anchorIndex(RadioMapFixture.devices[0].id)]
        }
        val plain = RadioMapFixture.rssiAt(RadioMapFixture.devices[0], 0.5, 0.5).toFloat()

        assertEquals(plain, valueOfFirstCell { d -> d.copy(rssiMin = d.rssi.map { null }, rssiMax = d.rssi.map { null }) }, 1e-4f)
        // 10번 들린 값에서 (대표값-8)과 (대표값+2)를 빼면 평균이 0.75 올라간다.
        val trimmed = valueOfFirstCell { d -> d.copy(rssiMin = d.rssi.map { it - 8 }, rssiMax = d.rssi.map { it + 2 }) }
        assertEquals(plain + 0.75f, trimmed, 1e-4f)
        assertNotEquals(plain, trimmed)
    }
}
