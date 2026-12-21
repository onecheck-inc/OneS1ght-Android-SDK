@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package co.onecheck.ones1ght.android.ble

import co.onecheck.ones1ght.android.ble.tracking.BleScanWatchdog
import co.onecheck.ones1ght.android.model.BleAnchor
import co.onecheck.ones1ght.android.model.BleAnchorFloor
import co.onecheck.ones1ght.android.model.ResRadioMap
import co.onecheck.ones1ght.android.network.ApiError
import co.onecheck.ones1ght.android.runtime.SdkErrorCode
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.math.hypot

/**
 * 스캔 → 등록 기기 가림 → 층 고름 → `onFloorDetected` 까지, 그리고 전파지도가 있는 층에서는 `onPosition` 까지
 * 한 줄로 본다. 스캐너·움직임·서버는 가짜, 시계는 가상 시간. 값은 전부 지어낸 것이다.
 */
class BleFloorProviderTest {

    private val scheduler = TestCoroutineScheduler()
    private val scanner = FakeBleScanner { scheduler.currentTime }
    private val recorder = BleRecorder()
    private val logs = ArrayList<String>()

    private val twoFloors = listOf(
        BleAnchorFloor("b-1", "3", listOf(BleAnchor(1, "A", "02:00:00:00:03:01"), BleAnchor(2, "B", "02:00:00:00:03:02"))),
        BleAnchorFloor("b-1", "4", listOf(BleAnchor(3, "C", "02:00:00:00:04:01"))),
    )

    private fun provider(anchors: List<BleAnchorFloor> = twoFloors) =
        BleFloorProvider({ anchors }, scanner, StandardTestDispatcher(scheduler), nowMs = { scheduler.currentTime }).also {
            it.delegate = recorder
            it.logSink = { _, line -> logs.add(line) }
        }

    /** 0.5초씩 흘리며 그때마다 [address] 가 들리게 한다. */
    private fun hearFor(ms: Long, address: String?, rssi: Int = -40) {
        var left = ms
        while (left > 0) {
            if (address != null) scanner.hear(address, rssi)
            scheduler.advanceTimeBy(500)
            scheduler.runCurrent()
            left -= 500
        }
    }

    @Test fun reportsTheFloorWhoseDevicesAreHeard() {
        val p = provider()
        p.start()
        assertTrue(p.isRunning)
        assertEquals(1, scanner.starts)

        hearFor(1_000, "02:00:00:00:03:01")

        assertEquals(listOf<String?>("3"), recorder.floors)
        assertEquals("3", p.detectedFloor?.floorId)
        assertEquals("전파지도를 받을 길이 없으면 층까지만 찾는다", 0, recorder.positions)
        assertTrue(recorder.reports.isEmpty())
        assertEquals("시작 한 줄 + 층 한 줄", 2, logs.size)
    }

    @Test fun unregisteredDevicesNeverDecideAFloor_andE3007IsReportedOnce() {
        val p = provider()
        p.start()

        hearFor(19_500, "02:00:00:00:99:99")
        assertTrue(recorder.reports.isEmpty())
        hearFor(20_000, "02:00:00:00:99:99")

        assertTrue(recorder.floors.isEmpty())
        assertEquals(listOf(SdkErrorCode.FLOOR_NOT_DETECTED), recorder.reports.map { it.first })
        assertTrue(recorder.reports.single().second.contains("heard=0"))
        assertTrue("못 찾아도 스캔은 이어 간다", p.isRunning)
    }

    @Test fun movingToAnotherFloorReportsTheNewOne() {
        val p = provider()
        p.start()
        hearFor(1_000, "02:00:00:00:03:01")
        hearFor(5_000, "02:00:00:00:04:01")

        assertEquals(listOf<String?>("3", "4"), recorder.floors)
    }

    @Test fun silenceFor20sLosesTheFloor() {
        val p = provider()
        p.start()
        hearFor(1_000, "02:00:00:00:03:01")
        hearFor(21_000, null)

        assertEquals(listOf("3", null), recorder.floors)
        assertNull(p.detectedFloor)
    }

    @Test fun stopReleasesTheScannerAndClearsTheFloor() {
        val p = provider()
        p.start()
        hearFor(1_000, "02:00:00:00:03:01")
        p.stop()

        assertFalse(p.isRunning)
        assertEquals(1, scanner.stops)
        assertEquals(listOf("3", null), recorder.floors)

        hearFor(3_000, "02:00:00:00:03:01") // 멈춘 뒤에는 아무것도 올리지 않는다
        assertEquals(2, recorder.floors.size)

        p.start() // 다시 켜면 처음부터 다시 찾는다
        hearFor(1_000, "02:00:00:00:04:01")
        assertEquals(listOf("3", null, "4"), recorder.floors)
    }

    @Test fun startFailuresMapToExistingCodes_withoutRetry() {
        for ((result, code) in listOf(
            BleScanner.Start.BLUETOOTH_OFF to SdkErrorCode.BLUETOOTH_OFF,
            BleScanner.Start.PERMISSION_DENIED to SdkErrorCode.PERMISSION_DENIED,
            BleScanner.Start.UNSUPPORTED to SdkErrorCode.DEVICE_NOT_SUPPORTED,
            BleScanner.Start.LOCATION_OFF to SdkErrorCode.LOCATION_OFF,
        )) {
            recorder.reports.clear()
            recorder.stops.clear()
            scanner.result = result
            val p = provider()
            p.start()

            assertFalse(p.isRunning)
            assertEquals(listOf(code), recorder.reports.map { it.first })
            assertEquals("사람이 풀어야 하는 실패 — 다시 켜 보지 않는다", listOf(false), recorder.stops)
        }
    }

    @Test fun noRegisteredDevices_stopsWithoutScanning() {
        val p = provider(listOf(BleAnchorFloor("b-1", "3", emptyList()), BleAnchorFloor("", "4", listOf(BleAnchor(1, "A", null)))))
        p.start()

        assertFalse(p.isRunning)
        assertEquals(0, scanner.starts)
        assertEquals(listOf(SdkErrorCode.FLOOR_NOT_DETECTED), recorder.reports.map { it.first })
        assertEquals(listOf(false), recorder.stops)
    }

    @Test fun scanFailureWhileRunning_isReportedAsRetryable() {
        val p = provider()
        p.start()
        hearFor(1_000, "02:00:00:00:03:01")
        scanner.onFailed?.invoke(2)

        assertFalse(p.isRunning)
        assertEquals(listOf("3", null), recorder.floors)
        assertEquals(listOf(true), recorder.stops)
    }

    @Test fun unknownSignalStrengthIsIgnored() {
        val p = provider()
        p.start()
        hearFor(3_000, "02:00:00:00:03:01", rssi = 127)

        assertTrue(recorder.floors.isEmpty())
    }

    /**
     * 디바이스 이름만 같고 등록 MAC 과 다른 주소로 들리면 맞추지 않는다 — 층을 정하지 않고, 기기마다 한 번 E3011
     * (reason=mac_mismatch)로 알린다. 기기 MAC 이 바뀌었거나(재부팅 등) 누가 흉내 내는 것이다.
     */
    @Test fun registeredNameFromAnotherMac_isNotMatched_andReportedOncePerDevice() {
        val p = provider()
        p.start()
        repeat(6) {
            scanner.hear("02:00:00:00:99:99", " a ") // 3층 A 의 디바이스 이름(띄어쓰기·대소문자 무시)
            scanner.hear("02:00:00:00:99:98", "B")
            scanner.hear(null, "C") // 주소를 모르는 광고
            scheduler.advanceTimeBy(500)
            scheduler.runCurrent()
        }

        assertTrue("이름만으로는 층을 정하지 않는다", recorder.floors.isEmpty())
        assertEquals(
            listOf(
                SdkErrorCode.BLE_DEVICE_UNVERIFIED to "name=A reason=mac_mismatch heard=02:00:00:00:99:99",
                SdkErrorCode.BLE_DEVICE_UNVERIFIED to "name=B reason=mac_mismatch heard=02:00:00:00:99:98",
                SdkErrorCode.BLE_DEVICE_UNVERIFIED to "name=C reason=mac_mismatch heard=?",
            ),
            recorder.reports,
        )
        assertEquals("기기마다 한 줄", 1, logs.count { it.contains("02:00:00:00:99:99") })

        hearFor(1_000, "02:00:00:00:03:01") // 진짜 MAC 으로 들리면 그대로 맞춘다
        assertEquals(listOf<String?>("3"), recorder.floors)
        assertEquals(3, recorder.reports.size)

        p.stop()
        p.start() // 다시 켜면 다시 한 번 알린다
        scanner.hear("02:00:00:00:99:99", "A")
        assertEquals(4, recorder.reports.size)
    }

    /** 자기 MAC 으로 들리면 이름이 같아도 어긋남이 아니다. */
    @Test fun registeredNameFromItsOwnMac_isMatchedWithoutAReport() {
        val p = provider()
        p.start()
        repeat(2) {
            scanner.hear("02:00:00:00:03:01", "A")
            scheduler.advanceTimeBy(500)
            scheduler.runCurrent()
        }
        assertEquals(listOf<String?>("3"), recorder.floors)
        assertTrue(recorder.reports.isEmpty())
    }

    /** 같은 디바이스 이름이 다른 층에도 등록돼 있어도, 제 MAC 으로 들린 광고 때문에 다른 층 기기를 E3011 로 알리지 않는다(리뷰 ③). */
    @Test fun sameNameOnTwoFloors_heardFromItsOwnMac_isNotReported() {
        val p = provider(
            listOf(
                BleAnchorFloor("b-1", "3", listOf(BleAnchor(1, "Lobby", "02:00:00:00:03:01"))),
                BleAnchorFloor("b-1", "4", listOf(BleAnchor(3, "Lobby", "02:00:00:00:04:01"))),
            ),
        )
        p.start()
        repeat(4) {
            scanner.hear("02:00:00:00:03:01", "Lobby")
            scheduler.advanceTimeBy(500)
            scheduler.runCurrent()
        }
        assertEquals(listOf<String?>("3"), recorder.floors)
        assertTrue("mac_mismatch 오탐이 없어야 한다: ${recorder.reports}", recorder.reports.isEmpty())

        scanner.hear("02:00:00:00:99:99", "Lobby") // 어느 등록 MAC 과도 안 맞으면 그 이름의 기기 둘 다 알린다
        assertEquals(
            listOf("name=Lobby reason=mac_mismatch heard=02:00:00:00:99:99"),
            recorder.reports.map { it.second }.distinct(),
        )
        assertEquals(2, recorder.reports.size)
    }

    /** 마스터(2026-12-19) — 기기가 많은 층으로 쏠리지 않고 마스터가 센 층을 고른다(iOS 와 같은 숫자). */
    @Test fun masterDecidesTheFloorOverAFloorWithMoreDevices() {
        val mine = BleAnchorFloor("b-1", "3", listOf(BleAnchor(1, "M3", "02:00:00:00:03:01", isMaster = true), BleAnchor(2, "B", "02:00:00:00:03:02")))
        val upstairs = BleAnchorFloor("b-1", "4", (0 until 8).map { i -> BleAnchor(10L + i, "U$i", "02:00:00:00:04:%02X".format(i), isMaster = i == 0) })
        val p = provider(listOf(mine, upstairs))
        p.start()
        repeat(4) {
            scanner.hear("02:00:00:00:03:01", -62)
            scanner.hear("02:00:00:00:03:02", -62)
            for (i in 0 until 8) scanner.hear("02:00:00:00:04:%02X".format(i), -85)
            scheduler.advanceTimeBy(500)
            scheduler.runCurrent()
        }
        assertEquals(listOf<String?>("3"), recorder.floors)
        assertTrue(logs.any { it.contains("(master)") })
    }

    // MARK: - 좌표 (전파지도가 있는 층)

    private val fetches = ArrayList<Pair<String, String>>()
    private val motions = ArrayList<FakeMotion>()
    private var mapAnswer: () -> ResRadioMap? = { RadioMapFixture.response() }
    private var failMotionStart = false

    /** 3층에는 전파지도가 있고([RadioMapFixture]) 4층에는 기기만 있다. */
    private fun positioningProvider() =
        BleFloorProvider(
            { listOf(RadioMapFixture.floor(), BleAnchorFloor("b-1", "4", listOf(BleAnchor(3, "C", "02:00:00:00:04:01")))) },
            scanner,
            StandardTestDispatcher(scheduler),
            nowMs = { scheduler.currentTime },
            radioMap = { buildingId, floorId ->
                fetches.add(buildingId to floorId)
                mapAnswer()
            },
            motion = { FakeMotion().also { motions.add(it); it.failOnStart = failMotionStart } },
            wallClockMs = { WALL_CLOCK_BASE + scheduler.currentTime },
        ).also {
            it.delegate = recorder
            it.logSink = { _, line -> logs.add(line) }
        }

    /** 0.1초씩 흘리며 0.2초마다 칸 좌표 ([x], [y]) 자리의 세기를 네 기기에서 들려 준다. */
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

    private fun silence(ms: Long) = hearFor(ms, null)

    @Test fun floorWithARadioMap_emitsFloorPlanCoordinates() {
        val p = positioningProvider()
        p.start()
        standAt(6.5, 1.5, 25_000)

        assertEquals(listOf<String?>("3"), recorder.floors)
        assertEquals("전파지도는 층을 잡은 뒤 한 번만 받는다", listOf("b-1" to "3"), fetches)
        assertTrue(p.isPositioning)
        assertEquals(1, motions.single().starts)
        assertEquals("도면 위쪽의 나침반 값을 넘긴다", 90.0, motions.single().compassOffsetDeg!!, 1e-9)

        val last = recorder.fixes.last()
        val error = hypot(last.x - (6.5 + RadioMapFixture.OFFSET_X), last.y - (1.5 + RadioMapFixture.OFFSET_Y))
        assertTrue("들려 준 자리에서 ${"%.2f".format(error)} m 떨어진 좌표가 나왔다", error < 1.0)
        assertEquals(0.0, last.z, 0.0)
        assertEquals("좌표에는 잡은 층이 붙는다", setOf<String?>("3"), recorder.fixFloors)
        assertTrue("좌표 시각은 벽시계다", recorder.fixTimes.all { it > WALL_CLOCK_BASE })
        assertEquals("들리는 동안에는 스캔을 다시 걸지 않는다", 1, scanner.starts)
        assertTrue(recorder.reports.isEmpty())
    }

    @Test fun floorWithoutARadioMap_reportsTheFloorOnly() {
        mapAnswer = { ResRadioMap(buildingId = "b-1", floorId = "3", hasMap = false) }
        val p = positioningProvider()
        p.start()
        standAt(6.5, 1.5, 30_000)

        assertEquals(listOf<String?>("3"), recorder.floors)
        assertEquals(0, recorder.positions)
        assertFalse(p.isPositioning)
        assertTrue(motions.isEmpty())
        assertEquals("없다고 답한 층은 다시 묻지 않는다", 1, fetches.size)
        assertEquals("사유를 한 줄 남긴다", 1, logs.count { it.contains("no map") })
        assertEquals("코드로도 한 번 남긴다", listOf(SdkErrorCode.RADIO_MAP_UNAVAILABLE to "floor=3 reason=no map"), recorder.reports)
        assertTrue("세션은 닫지 않는다 — 층은 계속 알린다", p.isRunning && recorder.stops.isEmpty())
    }

    @Test fun floorWithoutARadioMap_isReportedOnce_evenWhenTheFloorIsFoundAgain() {
        mapAnswer = { ResRadioMap(buildingId = "b-1", floorId = "3", hasMap = false) }
        val p = positioningProvider()
        p.start()
        standAt(6.5, 1.5, 5_000)
        silence(21_000) // 층을 잃는다
        standAt(6.5, 1.5, 5_000) // 다시 잡는다

        assertEquals(listOf("3", null, "3"), recorder.floors)
        assertEquals("같은 층을 다시 잡아도 또 남기지 않는다", listOf(SdkErrorCode.RADIO_MAP_UNAVAILABLE), recorder.reports.map { it.first })
        assertEquals(1, fetches.size)
        assertTrue(p.isRunning)
    }

    @Test fun unusableRadioMap_isReportedWithItsReason() {
        mapAnswer = { RadioMapFixture.response().copy(sparse = true) }
        val p = positioningProvider()
        p.start()
        standAt(6.5, 1.5, 5_000)

        assertEquals(listOf(SdkErrorCode.RADIO_MAP_UNAVAILABLE to "floor=3 reason=sparse map"), recorder.reports)
        assertEquals(0, recorder.positions)
        assertEquals(listOf<String?>("3"), recorder.floors)
    }

    // MARK: - 방어 (계산이 깨져도 앱으로 번지지 않는다)

    @Test fun calculationThatThrows_turnsOffCoordinatesOnly_andKeepsTheFloor() {
        val p = positioningProvider()
        p.start()
        standAt(6.5, 1.5, 10_000)
        val before = recorder.positions
        assertTrue(before > 0)

        motions.single().failOnDrain = true // 다음 계산부터 예외가 난다
        standAt(6.5, 1.5, 3_000)

        assertFalse("좌표 계산만 끈다", p.isPositioning)
        assertTrue("스캔과 층은 그대로다", p.isRunning)
        assertEquals(listOf<String?>("3"), recorder.floors)
        assertEquals(before, recorder.positions)
        assertEquals(listOf(SdkErrorCode.RADIO_MAP_UNAVAILABLE to "floor=3 reason=calc IllegalStateException"), recorder.reports)
        assertTrue("세션을 닫지 않는다", recorder.stops.isEmpty())
        assertEquals("움직임 입력은 끈다", 1, motions.single().stops)

        silence(21_000)
        standAt(6.5, 1.5, 5_000)
        assertEquals(listOf("3", null, "3"), recorder.floors)
        assertEquals("같은 층을 다시 잡아도 계산을 다시 걸지 않는다", 1, motions.size)
        assertEquals(1, recorder.reports.size)
    }

    @Test fun motionInputThatCannotStart_reportsTheFloorOnly() {
        failMotionStart = true
        val p = positioningProvider()
        p.start()
        standAt(6.5, 1.5, 5_000)

        assertFalse(p.isPositioning)
        assertTrue(p.isRunning)
        assertEquals(listOf<String?>("3"), recorder.floors)
        assertEquals(0, recorder.positions)
        assertEquals(listOf(SdkErrorCode.RADIO_MAP_UNAVAILABLE to "floor=3 reason=start IllegalStateException"), recorder.reports)
        assertEquals("켜다 만 움직임 입력을 끈다", 1, motions.single().stops)
    }

    @Test fun nonFiniteCoordinates_areNeverEmitted() {
        mapAnswer = { RadioMapFixture.response().copy(offsetX = Double.NaN) } // 계산 결과가 숫자가 아니게 만든다
        val p = positioningProvider()
        p.start()
        standAt(6.5, 1.5, 10_000)

        assertEquals("숫자가 아닌 좌표는 한 건도 나가지 않는다", 0, recorder.positions)
        assertFalse(p.isPositioning)
        assertTrue("층은 계속 알린다", p.isRunning)
        assertEquals(listOf<String?>("3"), recorder.floors)
        assertEquals(listOf(SdkErrorCode.RADIO_MAP_UNAVAILABLE to "floor=3 reason=calc non-finite"), recorder.reports)
    }

    @Test fun nonFiniteStepFromTheSensor_doesNotStopOrCorruptTheCoordinates() {
        val p = positioningProvider()
        p.start()
        standAt(6.5, 1.5, 10_000)
        val before = recorder.positions

        motions.single().step(scheduler.currentTime, Double.NaN, 270.0) // 센서가 숫자가 아닌 걸음을 줬다
        standAt(6.5, 1.5, 3_000)

        assertTrue("계산은 계속 돈다", p.isPositioning && recorder.positions > before)
        assertTrue(recorder.fixes.all { it.x.isFinite() && it.y.isFinite() })
        assertTrue(recorder.reports.isEmpty())
    }

    @Test fun noSession_reportsTheFloorOnly() {
        mapAnswer = { null }
        val p = positioningProvider()
        p.start()
        standAt(6.5, 1.5, 5_000)

        assertEquals(listOf<String?>("3"), recorder.floors)
        assertEquals(0, recorder.positions)
        assertFalse(p.isPositioning)
    }

    @Test fun losingTheFloor_stopsPositioning_andFindingItAgainReusesTheMap() {
        val p = positioningProvider()
        p.start()
        standAt(6.5, 1.5, 10_000)
        assertTrue(recorder.positions > 0)

        silence(21_000)
        assertEquals(listOf("3", null), recorder.floors)
        assertFalse(p.isPositioning)
        assertEquals(1, motions.single().stops)
        assertEquals("한동안 안 들리면 스캔을 한 번 다시 건다", 2, scanner.starts)
        val before = recorder.positions
        silence(3_000)
        assertEquals("층을 잃은 뒤에는 좌표를 내지 않는다", before, recorder.positions)

        standAt(6.5, 1.5, 10_000)
        assertEquals(listOf("3", null, "3"), recorder.floors)
        assertTrue(recorder.positions > before)
        assertEquals("받아 둔 전파지도를 다시 쓴다", 1, fetches.size)
        assertEquals("계산은 새로 시작한다", 2, motions.size)
    }

    @Test fun floorWithoutMapAfterOneWithMap_stopsPositioning() {
        val p = positioningProvider()
        mapAnswer = { RadioMapFixture.response() }
        p.start()
        standAt(6.5, 1.5, 5_000)
        assertTrue(p.isPositioning)

        mapAnswer = { ResRadioMap(hasMap = false) }
        hearFor(5_000, "02:00:00:00:04:01")

        assertEquals(listOf<String?>("3", "4"), recorder.floors)
        assertFalse("전파지도가 없는 층으로 옮기면 좌표를 멈춘다", p.isPositioning)
        assertEquals(listOf("b-1" to "3", "b-1" to "4"), fetches)
        assertEquals(setOf<String?>("3"), recorder.fixFloors)
    }

    @Test fun mapFetchFailure_isRetriedWhileTheFloorIsHeld() {
        var calls = 0
        mapAnswer = {
            calls += 1
            if (calls == 1) throw ApiError.Network(IOException("down")) else RadioMapFixture.response()
        }
        val p = positioningProvider()
        p.start()
        standAt(6.5, 1.5, 5_000)
        assertEquals(1, fetches.size)
        assertEquals(0, recorder.positions)

        standAt(6.5, 1.5, 15_000)
        assertEquals("잠시 뒤 한 번 더 받는다", 2, fetches.size)
        assertTrue(p.isPositioning)
        assertTrue(recorder.positions > 0)
    }

    @Test fun mapNotFound_isNotRetried() {
        mapAnswer = { throw ApiError.NotFound("Not Found") }
        val p = positioningProvider()
        p.start()
        standAt(6.5, 1.5, 30_000)

        assertEquals("이 경로가 없는 옛 서버 — 다시 물어도 같다", 1, fetches.size)
        assertEquals(0, recorder.positions)
        assertEquals(listOf<String?>("3"), recorder.floors)
        assertEquals(1, logs.count { it.contains("NotFound") })
    }

    @Test fun pause_keepsComputingButEmitsNothing() {
        val p = positioningProvider()
        p.start()
        standAt(6.5, 1.5, 10_000)
        val before = recorder.positions
        assertTrue(before > 0)

        p.pause()
        standAt(6.5, 1.5, 3_000)
        assertEquals(before, recorder.positions)
        assertTrue("계산은 계속 돈다", p.isPositioning)

        p.resume()
        standAt(6.5, 1.5, 1_000)
        assertTrue(recorder.positions > before)
    }

    /**
     * 멈췄다 다시 켜도(앱이 배경에 다녀옴) 받아 둔 전파지도를 쓴다 — 다시 받지도 다시 정리하지도 않고 계산기만 새로 차린다(리뷰 ⑥).
     * 멈출 때 층을 잃었다고 알리는 것은 내장 UWB provider 와 같다.
     */
    @Test fun stop_endsPositioning_andStartingAgainReusesTheMap() {
        val p = positioningProvider()
        p.start()
        standAt(6.5, 1.5, 10_000)
        p.stop()

        assertFalse(p.isPositioning)
        assertEquals(1, motions.single().stops)
        assertEquals(listOf("3", null), recorder.floors)
        val before = recorder.positions
        standAt(6.5, 1.5, 3_000)
        assertEquals(before, recorder.positions)

        p.start()
        standAt(6.5, 1.5, 10_000)
        assertEquals("전파지도를 다시 받지 않는다", 1, fetches.size)
        assertEquals("계산기는 새로 차린다", 2, motions.size)
        assertTrue(p.isPositioning)
        assertTrue(recorder.positions > before)
        assertEquals(listOf("3", null, "3"), recorder.floors)
    }

    /**
     * 앱이 begin() 으로 직접 켤 때는 받아 둔 전파지도를 버리고 새로 받는다 — 측위를 끈 동안 콘솔에서 바뀐 맞춤 위치·정북을
     * 놓치지 않게(그 사이 ble.changed 는 버려진다). 돌고 있을 때 부르면 아무것도 버리지 않는다.
     */
    @Test fun forgetRadioMaps_onExplicitBegin_fetchesAgain() {
        val p = positioningProvider()
        p.start()
        standAt(6.5, 1.5, 10_000)
        p.forgetRadioMaps() // 도는 중 — 버리지 않는다
        p.stop()
        p.forgetRadioMaps() // begin() 이 부르는 자리
        p.start()
        standAt(6.5, 1.5, 10_000)
        assertEquals("직접 켜면 전파지도를 다시 받는다", 2, fetches.size)
        assertTrue(p.isPositioning)
    }

    /** 쓸 수 없다고 적어 둔 층도 멈췄다 켜면 그대로다 — 다시 묻지도, E3010 을 또 남기지도 않는다. */
    @Test fun stop_thenStart_keepsAFloorWithoutAMapAsIs() {
        mapAnswer = { ResRadioMap(buildingId = "b-1", floorId = "3", hasMap = false) }
        val p = positioningProvider()
        p.start()
        standAt(6.5, 1.5, 5_000)
        p.stop()
        p.start()
        standAt(6.5, 1.5, 5_000)

        assertEquals(1, fetches.size)
        assertEquals(listOf(SdkErrorCode.RADIO_MAP_UNAVAILABLE), recorder.reports.map { it.first })
        assertEquals(listOf("3", null, "3"), recorder.floors)
    }

    /** 멈춘 사이 그 층의 등록 기기가 바뀌었으면 다시 켤 때 그 층의 지도는 버리고 다시 받는다(옛 기기로 차린 지도라서). */
    @Test fun stop_thenStart_withChangedDevicesOnThatFloor_fetchesAgain() {
        var floor3 = RadioMapFixture.floor()
        val p = BleFloorProvider(
            { listOf(floor3) },
            scanner,
            StandardTestDispatcher(scheduler),
            nowMs = { scheduler.currentTime },
            radioMap = { buildingId, floorId ->
                fetches.add(buildingId to floorId)
                mapAnswer()
            },
            motion = { FakeMotion().also { motions.add(it) } },
        ).also { it.delegate = recorder }
        p.start()
        standAt(6.5, 1.5, 10_000)
        p.stop()

        floor3 = floor3.copy(anchors = floor3.anchors.mapIndexed { i, a -> if (i == 0) a.copy(isMaster = true) else a })
        p.start()
        standAt(6.5, 1.5, 10_000)

        assertEquals(2, fetches.size)
        assertTrue(p.isPositioning)
    }

    // MARK: - 스캔 감시 (층 판정 고리에서 — 좌표 계산이 없어도)

    /** 전파지도가 없는 층(층만 알림)에서도 스캔이 조용히 멈추면 다시 건다(리뷰 ②). 예전엔 좌표 계산이 돌 때만 봤다. */
    @Test fun floorOnly_stalledScan_isRestarted() {
        val p = provider()
        p.start()
        hearFor(2_000, "02:00:00:00:03:01")
        assertEquals(listOf<String?>("3"), recorder.floors)
        assertFalse(p.isPositioning)

        hearFor(10_000, null) // 스캔이 멈췄다 — 등록 기기가 하나도 안 들린다
        assertEquals("스캔을 한 번 다시 건다", 2, scanner.starts)
        assertEquals(1, scanner.stops)
        assertTrue(p.isRunning)
    }

    /** 잘 들려도 오래(3분) 돌았으면 한 번 새로 건다 — 층만 알리는 층에서도. */
    @Test fun floorOnly_longRunningScan_isRefreshed() {
        val p = provider()
        p.start()
        hearFor(BleScanWatchdog.REFRESH_FORCE_AFTER_MS - 500, "02:00:00:00:03:01")
        assertEquals(1, scanner.starts)
        hearFor(1_000, "02:00:00:00:03:01")
        assertEquals(2, scanner.starts)
        assertEquals(listOf<String?>("3"), recorder.floors)
    }

    /** 전파지도를 받는 동안(아직 계산 전)에도 스캔이 멈추면 다시 건다. */
    @Test fun whileTheMapIsLoading_stalledScan_isRestarted() {
        val p = BleFloorProvider(
            { listOf(RadioMapFixture.floor()) },
            scanner,
            StandardTestDispatcher(scheduler),
            nowMs = { scheduler.currentTime },
            radioMap = { buildingId, floorId ->
                fetches.add(buildingId to floorId)
                awaitCancellation() // 응답이 오지 않는다
            },
            motion = { FakeMotion().also { motions.add(it) } },
        ).also { it.delegate = recorder }
        p.start()
        standAt(6.5, 1.5, 2_000)
        assertEquals(1, fetches.size)
        assertFalse(p.isPositioning)

        silence(10_000)
        assertEquals(2, scanner.starts)
        p.stop()
    }

    /** 들리는 동안에는 좌표 계산이 없어도 다시 걸지 않는다 — 등록 기기로 맞춘 광고를 받은 시각으로 잰다. */
    @Test fun floorOnly_whileHeard_scanIsLeftAlone() {
        val p = provider()
        p.start()
        hearFor(60_000, "02:00:00:00:03:01")
        assertEquals(1, scanner.starts)
    }

    /** 등록 기기의 이름으로 들렸지만 MAC 이 달라 버린 광고(E3011)도 스캔이 살아 있다는 증거다 — 다시 걸지 않는다. */
    @Test fun nameOnlyAdverts_keepTheScanAlive() {
        val p = provider()
        p.start()
        repeat(60) {
            scanner.hear("02:00:00:00:99:99", "A")
            scheduler.advanceTimeBy(500)
            scheduler.runCurrent()
        }
        assertEquals(1, scanner.starts)
        assertTrue(recorder.floors.isEmpty())
        assertEquals("E3011 한 번, 20초 뒤 층 미탐지(E3007)", listOf(SdkErrorCode.BLE_DEVICE_UNVERIFIED, SdkErrorCode.FLOOR_NOT_DETECTED), recorder.reports.map { it.first })
    }

    /** 세기를 모르는 광고도 등록 기기로 맞았으면 스캔은 살아 있는 것이다. */
    @Test fun unknownStrengthFromARegisteredDevice_keepsTheScanAlive() {
        val p = provider()
        p.start()
        hearFor(30_000, "02:00:00:00:03:01", rssi = 127)
        assertEquals(1, scanner.starts)
        assertTrue(recorder.floors.isEmpty())
    }

    @Test fun scanThatCannotBeRestarted_stopsLikeAFailedStart() {
        val p = positioningProvider()
        p.start()
        standAt(6.5, 1.5, 10_000)

        scanner.result = BleScanner.Start.BLUETOOTH_OFF // 그 사이 Bluetooth 가 꺼졌다
        silence(6_000)

        assertFalse(p.isRunning)
        assertFalse(p.isPositioning)
        assertEquals(listOf(SdkErrorCode.BLUETOOTH_OFF), recorder.reports.map { it.first })
        assertEquals(listOf(false), recorder.stops)
        assertEquals(listOf("3", null), recorder.floors)
    }

    private companion object {
        const val WALL_CLOCK_BASE = 1_700_000_000_000L
    }
}
