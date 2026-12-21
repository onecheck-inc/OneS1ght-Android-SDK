@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package co.onecheck.ones1ght.android.ble

import co.onecheck.ones1ght.android.model.BleAnchor
import co.onecheck.ones1ght.android.model.BleAnchorFloor
import co.onecheck.ones1ght.android.model.ResRadioMap
import co.onecheck.ones1ght.android.runtime.SdkErrorCode
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/**
 * 콘솔에서 BLE 등록 기기·마스터·전파지도를 바꾸면 앱을 다시 켜지 않아도 반영된다 — [BleFloorProvider.reloadAnchors].
 * 스캔은 끊지 않고(스캐너 시작 횟수 그대로), 층 판정은 이어 가며, 좌표 계산은 필요할 때만 다시 차린다.
 * iOS `BleFloorProviderReloadTests` 와 같은 경우를 같은 숫자로 본다. 값은 전부 지어낸 것이다.
 */
class BleFloorProviderReloadTest {

    private val scheduler = TestCoroutineScheduler()
    private val scanner = FakeBleScanner { scheduler.currentTime }
    private val recorder = BleRecorder()
    private val logs = ArrayList<String>()

    private val floor3 = BleAnchorFloor(
        "b-1",
        "3",
        listOf(BleAnchor(1, "A", "02:00:00:00:03:01"), BleAnchor(2, "B", "02:00:00:00:03:02")),
    )
    private val floor4 = BleAnchorFloor("b-1", "4", listOf(BleAnchor(3, "C", "02:00:00:00:04:01")))

    /** provider 가 anchors() 로 읽는 목록 — 테스트가 콘솔 대신 바꾼다. */
    private var list: List<BleAnchorFloor> = listOf(floor3, floor4)

    private fun provider() =
        BleFloorProvider({ list }, scanner, StandardTestDispatcher(scheduler), nowMs = { scheduler.currentTime }).also {
            it.delegate = recorder
            it.logSink = { _, line -> logs.add(line) }
        }

    private fun hearFor(ms: Long, addresses: List<String>, rssi: Int = -40) {
        var left = ms
        while (left > 0) {
            for (a in addresses) scanner.hear(a, rssi)
            scheduler.advanceTimeBy(500)
            scheduler.runCurrent()
            left -= 500
        }
    }

    private val reloadLogs: Int
        get() = logs.count { it.contains("변경 반영") || it.contains("updated") || it.contains("変更を反映") }

    @Test fun reload_keepsTheScanRunning_andHearsANewDevice() {
        val p = provider()
        p.start()
        hearFor(1_000, listOf("02:00:00:00:03:01"))
        assertEquals(listOf<String?>("3"), recorder.floors)

        list = listOf(floor3, BleAnchorFloor("b-1", "4", floor4.anchors + BleAnchor(4, "D", "02:00:00:00:04:02")))
        p.reloadAnchors()

        assertEquals("스캔을 다시 걸지 않는다", 1, scanner.starts)
        assertEquals(0, scanner.stops)
        assertTrue(p.isRunning)
        assertEquals(1, reloadLogs)
        hearFor(5_000, listOf("02:00:00:00:04:02")) // 새로 등록한 기기만 들린다
        assertEquals(listOf<String?>("3", "4"), recorder.floors)
        assertTrue(recorder.reports.isEmpty())
    }

    @Test fun reload_withTheSameList_doesNothing() {
        val p = provider()
        p.start()
        hearFor(1_000, listOf("02:00:00:00:03:01"))
        list = listOf(floor3.copy(), floor4.copy()) // 내용이 같은 새 객체 — 같은 목록이다
        p.reloadAnchors()
        hearFor(3_000, listOf("02:00:00:00:03:01"))

        assertEquals(0, reloadLogs)
        assertEquals(listOf<String?>("3"), recorder.floors)
    }

    /** 다른 층이 생기거나(번호가 밀려도) 다른 층의 기기가 바뀌면 잡은 층은 그대로다 — 잃었다 다시 잡는 일이 없다. */
    @Test fun reload_otherFloorsChanged_keepsTheDetectedFloorWithoutABlip() {
        val p = provider()
        p.start()
        hearFor(1_000, listOf("02:00:00:00:03:01"))

        list = listOf(
            BleAnchorFloor("b-1", "2", listOf(BleAnchor(9, "Z", "02:00:00:00:02:01"))),
            floor3,
            BleAnchorFloor("b-1", "4", emptyList()),
        )
        p.reloadAnchors()
        assertEquals("3", p.detectedFloor?.floorId)
        hearFor(3_000, listOf("02:00:00:00:03:01"))

        assertEquals("층 알림이 다시 나가지 않는다", listOf<String?>("3"), recorder.floors)
        assertEquals(1, scanner.starts)
    }

    /** 잡은 층이 목록에서 지워지면 곧바로 층을 잃었다고 알리고, 다른 층을 다시 찾는다. */
    @Test fun reload_detectedFloorRemoved_reportsTheFloorLost() {
        val p = provider()
        p.start()
        hearFor(1_000, listOf("02:00:00:00:03:01"))

        list = listOf(floor4)
        p.reloadAnchors()

        assertEquals(listOf("3", null), recorder.floors)
        assertNull(p.detectedFloor)
        assertTrue(p.isRunning)
        hearFor(3_000, listOf("02:00:00:00:03:01")) // 지운 층의 기기는 더 맞추지 않는다
        assertEquals(listOf("3", null), recorder.floors)
        hearFor(1_000, listOf("02:00:00:00:04:01"))
        assertEquals(listOf("3", null, "4"), recorder.floors)
        assertEquals(1, scanner.starts)
    }

    /** 잡은 층의 기기가 바뀌었어도 층은 남아 있으면 잃었다고 알리지 않는다. */
    @Test fun reload_devicesOfTheDetectedFloorChanged_doesNotReportTheFloorLost() {
        val p = provider()
        p.start()
        hearFor(1_000, listOf("02:00:00:00:03:01"))

        list = listOf(
            BleAnchorFloor("b-1", "3", listOf(BleAnchor(1, "A", "02:00:00:00:03:01"), BleAnchor(5, "E", "02:00:00:00:03:05"))),
            floor4,
        )
        p.reloadAnchors()
        hearFor(3_000, listOf("02:00:00:00:03:05")) // 새 기기로도 그 층이다

        assertEquals(listOf<String?>("3"), recorder.floors)
        assertEquals(2, p.detectedFloor?.anchors?.size)
        assertEquals(5L, p.detectedFloor?.anchors?.last()?.id)
    }

    /**
     * 마스터를 바꾸면 다음 판정부터 새 마스터로 고른다 — 기기가 많은 층(4)으로 쏠려 있던 판정이 마스터가 센 층(3)으로
     * 옮겨 간다. 그 사이 층을 잃은 것으로 보이지 않는다.
     */
    @Test fun reload_masterChanged_detectionUsesTheNewMaster() {
        val mine = BleAnchorFloor("b-1", "3", listOf(BleAnchor(1, "M3", "02:00:00:00:03:01"), BleAnchor(2, "B", "02:00:00:00:03:02")))
        val upstairs = BleAnchorFloor("b-1", "4", (0 until 8).map { i -> BleAnchor(10L + i, "U$i", "02:00:00:00:04:%02X".format(i)) })
        list = listOf(mine, upstairs)
        val p = provider()
        p.start()
        val heardEverywhere = listOf("02:00:00:00:03:01", "02:00:00:00:03:02")
        val upstairsMacs = (0 until 8).map { "02:00:00:00:04:%02X".format(it) }
        fun listen(ms: Long) {
            var left = ms
            while (left > 0) {
                for (a in heardEverywhere) scanner.hear(a, -62)
                for (a in upstairsMacs) scanner.hear(a, -85)
                scheduler.advanceTimeBy(500)
                scheduler.runCurrent()
                left -= 500
            }
        }
        listen(2_000)
        assertEquals("마스터가 없으면 기기 합 — 기기가 많은 층으로 쏠린다", listOf<String?>("4"), recorder.floors)

        list = listOf(
            BleAnchorFloor("b-1", "3", listOf(mine.anchors[0].copy(isMaster = true), mine.anchors[1])),
            BleAnchorFloor("b-1", "4", upstairs.anchors.mapIndexed { i, a -> a.copy(isMaster = i == 0) }),
        )
        p.reloadAnchors()
        listen(2_000)

        assertEquals("잃었다(null) 다시 잡지 않고 바로 옮겨 간다", listOf<String?>("4", "3"), recorder.floors)
        assertTrue(logs.any { it.contains("(master)") })
        assertEquals(1, scanner.starts)
    }

    /** 등록 기기가 다 지워졌다 — 처음 켤 때 기기가 없는 것과 같이 멈춘다. */
    @Test fun reload_emptyList_stopsLikeAStartWithoutDevices() {
        val p = provider()
        p.start()
        hearFor(1_000, listOf("02:00:00:00:03:01"))

        list = emptyList()
        p.reloadAnchors()

        assertFalse(p.isRunning)
        assertEquals(1, scanner.stops)
        assertEquals(listOf("3", null), recorder.floors)
        assertEquals(listOf(SdkErrorCode.FLOOR_NOT_DETECTED to "ble anchors=0"), recorder.reports)
        assertEquals(listOf(false), recorder.stops)
    }

    @Test fun reload_whileStopped_doesNothing() {
        val p = provider()
        list = emptyList()
        p.reloadAnchors()
        assertTrue(recorder.reports.isEmpty())
        assertEquals(0, scanner.starts)
    }

    /** MAC 을 읽을 수 없는 등록 기기는 맞추지 않고, 그 수를 한 번 남긴다. MAC 있는 기기가 없는 층은 고르지 않는다. */
    @Test fun anchorsWithoutMac_areIgnored_andCountedOnce() {
        list = listOf(
            BleAnchorFloor("b-1", "3", listOf(BleAnchor(1, "A", "02:00:00:00:03:01"), BleAnchor(2, "B", null))),
            BleAnchorFloor("b-1", "4", listOf(BleAnchor(3, "C", "bad"))),
        )
        val p = provider()
        p.start()
        p.reloadAnchors() // 같은 목록 — 또 남기지 않는다
        repeat(6) {
            scanner.hear("02:00:00:00:99:01", "C")
            scanner.hear("02:00:00:00:99:02", "B")
            scheduler.advanceTimeBy(500)
            scheduler.runCurrent()
        }

        assertTrue(p.isRunning)
        assertTrue("MAC 없는 기기는 이름이 맞아도 층을 정하지 않는다", recorder.floors.isEmpty())
        assertTrue("MAC 없는 기기는 이름을 보지도 않는다(E3011 없음)", recorder.reports.isEmpty())
        assertEquals(1, logs.count { it.contains("2") && it.contains("MAC") })
        hearFor(1_000, listOf("02:00:00:00:03:01"))
        assertEquals(listOf<String?>("3"), recorder.floors)
    }

    @Test fun allAnchorsWithoutMac_stopsLikeAStartWithoutDevices() {
        list = listOf(BleAnchorFloor("b-1", "3", listOf(BleAnchor(1, "A", null))))
        val p = provider()
        p.start()

        assertFalse(p.isRunning)
        assertEquals(0, scanner.starts)
        assertEquals(listOf("ble anchors=0"), recorder.reports.map { it.second })
    }

    // MARK: - 좌표 (전파지도가 있는 층)

    private val fetches = ArrayList<String>()
    private val motions = ArrayList<FakeMotion>()
    private var mapAnswer: () -> ResRadioMap? = { RadioMapFixture.response() }

    /** 3층에는 전파지도가 있고([RadioMapFixture]) 4층에는 기기만 있다. */
    private fun positioningProvider(): BleFloorProvider {
        list = listOf(RadioMapFixture.floor(), floor4)
        return BleFloorProvider(
            { list },
            scanner,
            StandardTestDispatcher(scheduler),
            nowMs = { scheduler.currentTime },
            radioMap = { buildingId, floorId ->
                fetches.add("$buildingId/$floorId")
                mapAnswer()
            },
            motion = { FakeMotion().also { motions.add(it) } },
        ).also { it.delegate = recorder }
    }

    private fun standAt(x: Double, y: Double, ms: Long) {
        var left = ms
        var n = 0
        while (left > 0) {
            if (n % 2 == 0) for (d in RadioMapFixture.devices) scanner.hear(d.mac, RadioMapFixture.rssiAt(d, x, y))
            scheduler.advanceTimeBy(100)
            scheduler.runCurrent()
            left -= 100
            n += 1
        }
    }

    private fun silence(ms: Long) = hearFor(ms, emptyList())

    private fun distanceOfLastFix(x: Double, y: Double): Double {
        val last = recorder.fixes.lastOrNull() ?: return Double.POSITIVE_INFINITY
        return hypot(last.x - (x + RadioMapFixture.OFFSET_X), last.y - (y + RadioMapFixture.OFFSET_Y))
    }

    /** `ble.changed` — 잡은 층의 전파지도를 다시 받아 좌표 계산을 새로 시작한다. 층 알림은 다시 나가지 않는다. */
    @Test fun refetch_fetchesTheTrackedFloorAgain_andRestartsPositioning() {
        val p = positioningProvider()
        p.start()
        standAt(6.5, 1.5, 10_000)
        assertEquals(listOf("b-1/3"), fetches)
        val before = recorder.positions

        p.reloadAnchors(BleRadioMapReload.REFETCH)
        standAt(6.5, 1.5, 10_000)

        assertEquals(listOf("b-1/3", "b-1/3"), fetches)
        assertEquals("계산을 새로 차렸다", 2, motions.size)
        assertEquals("앞 계산의 움직임 입력은 껐다", 1, motions.first().stops)
        assertTrue(p.isPositioning)
        assertTrue(recorder.positions > before)
        assertTrue(distanceOfLastFix(6.5, 1.5) < 1.0)
        assertEquals(listOf<String?>("3"), recorder.floors)
        assertEquals(1, scanner.starts)
    }

    /** 전파지도가 없던 층에 새로 올렸다 — 쓸 수 없다고 적어 둔 것도 버리고 다시 받아 좌표를 내기 시작한다. */
    @Test fun refetch_aFloorThatHadNoMap_startsPositioningOnceAMapIsUploaded() {
        mapAnswer = { ResRadioMap(buildingId = "b-1", floorId = "3", hasMap = false) }
        val p = positioningProvider()
        p.start()
        standAt(6.5, 1.5, 5_000)
        assertFalse(p.isPositioning)

        mapAnswer = { RadioMapFixture.response() }
        p.reloadAnchors(BleRadioMapReload.REFETCH)
        standAt(6.5, 1.5, 10_000)

        assertEquals(2, fetches.size)
        assertTrue(p.isPositioning)
        assertTrue(recorder.positions > 0)
    }

    /** 재동기화 — 받아 둔 지도는 잊지만 도는 계산은 그대로다. 그 층을 다시 잡을 때 새로 받는다. */
    @Test fun forget_keepsTheRunningCalculation_andFetchesAgainNextTime() {
        val p = positioningProvider()
        p.start()
        standAt(6.5, 1.5, 10_000)
        val before = recorder.positions

        p.reloadAnchors(BleRadioMapReload.FORGET)
        standAt(6.5, 1.5, 3_000)
        assertEquals(1, fetches.size)
        assertEquals("계산을 다시 차리지 않는다", 1, motions.size)
        assertTrue(recorder.positions > before)

        silence(21_000)
        standAt(6.5, 1.5, 10_000)
        assertEquals(listOf("3", null, "3"), recorder.floors)
        assertEquals("잊은 지도는 다시 받는다", 2, fetches.size)
    }

    /** 등록 목록만 바뀌어도(재동기화) 잡은 층의 기기가 바뀌었으면 그 층의 계산을 새로 차린다(옛 기기로 만든 지도라서). */
    @Test fun keep_devicesOfTheTrackedFloorChanged_restartsPositioningWithoutAFloorEvent() {
        val p = positioningProvider()
        p.start()
        standAt(6.5, 1.5, 10_000)

        val anchors = RadioMapFixture.anchors().toMutableList()
        anchors[0] = anchors[0].copy(isMaster = true)
        list = listOf(BleAnchorFloor("b-1", "3", anchors), floor4)
        p.reloadAnchors()
        standAt(6.5, 1.5, 10_000)

        assertEquals(2, fetches.size)
        assertEquals(2, motions.size)
        assertTrue(p.isPositioning)
        assertEquals(listOf<String?>("3"), recorder.floors)
    }

    /** 앞에 층이 끼어 번호가 밀려도 도는 계산은 그대로 이어 간다 — 들린 신호가 계산으로 계속 간다. */
    @Test fun keep_floorNumbersShift_positioningKeepsReceivingPackets() {
        val p = positioningProvider()
        p.start()
        standAt(6.5, 1.5, 10_000)
        val before = recorder.positions

        list = listOf(BleAnchorFloor("b-1", "2", listOf(BleAnchor(9, "Z", "02:00:00:00:02:01"))), RadioMapFixture.floor(), floor4)
        p.reloadAnchors()
        standAt(6.5, 1.5, 15_000)

        // 스캔 감시는 계산기가 아니라 provider 가 맞춘 광고로 재므로(리뷰 ②) 계산기에 신호가 가는지는 따로 본다.
        val lastPacket = p.trackerLastPacketMs
        assertTrue("계산이 신호를 계속 받는다: $lastPacket", lastPacket != null && scheduler.currentTime - lastPacket <= 500)
        assertEquals(1, scanner.starts)
        assertEquals(1, fetches.size)
        assertEquals(1, motions.size)
        assertTrue(recorder.positions > before)
        assertTrue(distanceOfLastFix(6.5, 1.5) < 1.0)
        assertEquals(listOf<String?>("3"), recorder.floors)
    }
}
