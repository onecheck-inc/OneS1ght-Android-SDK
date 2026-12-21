package co.onecheck.ones1ght.android.ble

import co.onecheck.ones1ght.android.model.BleAnchor
import co.onecheck.ones1ght.android.model.BleAnchorFloor
import co.onecheck.ones1ght.android.model.Coordinates
import co.onecheck.ones1ght.android.model.RadioMapCell
import co.onecheck.ones1ght.android.model.RadioMapDevice
import co.onecheck.ones1ght.android.model.ResRadioMap
import co.onecheck.ones1ght.android.model.ZoneEventStatus
import co.onecheck.ones1ght.android.positioning.PositioningProvider
import co.onecheck.ones1ght.android.positioning.PositioningProviderDelegate
import co.onecheck.ones1ght.android.runtime.SdkErrorCode
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SDK 는 남의 앱 안에서 돈다 — 바깥 값(서버 전파지도·등록 목록·스캔 결과)이나 앱 훅이 이상해도 BLE 기능만 멈추고 예외는
 * 앱으로 나가지 않는다. 여기서 예외가 새면 테스트가 그 예외로 깨진다. 값은 전부 지어낸 것이다.
 */
class BleCrashSafetyTest {

    private val scheduler = TestCoroutineScheduler()
    private val scanner = FakeBleScanner { scheduler.currentTime }
    private val recorder = BleRecorder()
    private val logs = ArrayList<String>()

    private fun provider(map: () -> ResRadioMap?) =
        BleFloorProvider(
            { listOf(RadioMapFixture.floor()) },
            scanner,
            StandardTestDispatcher(scheduler),
            nowMs = { scheduler.currentTime },
            radioMap = { _, _ -> map() },
            motion = { FakeMotion() },
        ).also {
            it.delegate = recorder
            it.logSink = { _, line -> logs.add(line) }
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

    private fun devices() = RadioMapFixture.devices.map { RadioMapFixture.device(it) }

    private fun RadioMapDevice.mapRssi(f: (Int) -> Int) = copy(rssi = rssi.map(f))

    /** 이상한 지도들 — 이름 → 서버 응답. */
    private val strangeMaps: List<Pair<String, ResRadioMap>> by lazy {
        val base = RadioMapFixture.response()
        val cells = RadioMapFixture.cells()
        listOf(
            "cells 0" to base.copy(cells = emptyList()),
            "devices 0" to base.copy(devices = emptyList()),
            "grid_no odd" to base.copy(
                devices = devices().map { d -> d.copy(gridNo = d.gridNo.mapIndexed { i, g -> if (i % 7 == 0) listOf(-1, 0, Int.MAX_VALUE, Int.MIN_VALUE)[i % 4] else g }) },
            ),
            "cells duplicated grid_no" to base.copy(cells = cells + cells.take(5)),
            "rssi extremes" to base.copy(
                devices = devices().map { d -> d.mapRssi { listOf(Int.MIN_VALUE, Int.MAX_VALUE, 0, -1, -120, -121, 127, -1000)[(it and 7)] } },
            ),
            "rssi min/max/hit extremes" to base.copy(
                devices = devices().map { d ->
                    d.copy(
                        rssiMin = d.rssi.map { Int.MIN_VALUE },
                        rssiMax = d.rssi.map { Int.MAX_VALUE },
                        hitCount = d.rssi.mapIndexed { i, _ -> listOf(0, -5, Int.MAX_VALUE, 4)[i % 4] },
                    )
                },
            ),
            "round out of range" to base.copy(devices = devices().map { d -> d.copy(round = d.round.map { listOf(0, 5, -1, 4)[it % 4] }) }),
            "lists of different lengths" to base.copy(
                devices = devices().mapIndexed { i, d ->
                    when (i) {
                        0 -> d.copy(gridNo = d.gridNo + listOf(1, 2, 3))
                        1 -> d.copy(round = d.round.take(5))
                        2 -> d.copy(rssiMin = emptyList(), rssiMax = listOf(null, null))
                        else -> d.copy(hitCount = d.hitCount.take(1), rssi = emptyList())
                    }
                },
            ),
            "same anchor twice, blank mac" to base.copy(devices = devices() + devices().first().copy(mac = "") + devices().first()),
            "compass NaN" to base.copy(mapNorthCompassDeg = Double.NaN),
            "compass infinite" to base.copy(mapNorthCompassDeg = Double.POSITIVE_INFINITY),
            "grid size NaN" to base.copy(gridSizeM = Double.NaN),
            "grid size huge" to base.copy(gridSizeM = 1e9),
            "offset infinite" to base.copy(offsetX = Double.NEGATIVE_INFINITY),
            "cell NaN" to base.copy(cells = cells.mapIndexed { i, c -> if (i == 3) c.copy(cx = Double.NaN) else c }),
            "cell far away" to base.copy(cells = cells.mapIndexed { i, c -> if (i == 3) c.copy(x0 = -1e12, x1 = 1e12) else c }),
            "blocked cell spanning a city" to base.copy(
                cells = cells.map { c -> if (c.status == "BLOCKED") c.copy(x0 = 0.0, x1 = 50_000.0, y0 = 0.0, y1 = 50_000.0) else c },
            ),
            "cell just past 10 km" to base.copy(cells = cells.mapIndexed { i, c -> if (i == 3) c.copy(cy = -10_000.5) else c }),
            "cell inverted" to base.copy(cells = cells.mapIndexed { i, c -> if (i == 3) c.copy(x0 = c.x1, x1 = c.x0) else c }),
            "grid size just over 10 m" to base.copy(gridSizeM = 10.5),
            "huge grid_no" to base.copy(
                cells = cells.map { it.copy(gridNo = Int.MAX_VALUE - 1_000 + it.gridNo) },
                devices = devices().map { d -> d.copy(gridNo = d.gridNo.map { Int.MAX_VALUE - 1_000 + it }) },
            ),
            "many cells" to base.copy(
                cells = (1..20_001).map { g ->
                    RadioMapCell(gridNo = g, x0 = 0.0, x1 = 1.0, y0 = 0.0, y1 = 1.0, cx = 0.5, cy = 0.5, status = "DONE", scanCount = 4)
                },
            ),
        )
    }

    /** 지도 하나하나를 받아 층을 잡고 15초 서 있는다 — 예외가 새지 않고, 층은 계속 알리며, 나온 좌표는 숫자다. */
    @Test fun strangeRadioMaps_neverThrow_andKeepTheFloor() {
        for ((name, map) in strangeMaps) {
            recorder.floors.clear()
            recorder.fixes.clear()
            recorder.reports.clear()
            val p = provider { map }
            p.start()
            standAt(6.5, 1.5, 15_000)

            assertTrue("$name: 스캔은 계속 돈다", p.isRunning)
            assertEquals("$name: 층은 알린다", listOf<String?>("3"), recorder.floors)
            assertTrue("$name: 숫자가 아닌 좌표", recorder.fixes.all { it.x.isFinite() && it.y.isFinite() })
            assertTrue(
                "$name: 좌표를 내거나, 못 쓰는 지도라고 알린다 — ${recorder.reports}",
                recorder.fixes.isNotEmpty() || recorder.reports.any { it.first == SdkErrorCode.RADIO_MAP_UNAVAILABLE },
            )
            p.stop()
        }
    }

    @Test fun absurdGeometry_isUnusable_withAReason() {
        fun reason(name: String) = (BleRadioMap.from(strangeMaps.first { it.first == name }.second, RadioMapFixture.anchors()) as BleRadioMap.Outcome.Unusable).reason
        assertEquals("grid size", reason("grid size NaN"))
        assertEquals("grid size", reason("grid size huge"))
        assertEquals("grid size", reason("grid size just over 10 m"))
        assertEquals("cell bounds", reason("cell NaN"))
        assertEquals("cell bounds", reason("cell far away"))
        assertEquals("cell bounds", reason("cell just past 10 km"))
        assertEquals("cell bounds", reason("blocked cell spanning a city"))
    }

    /** 큰 칸 번호에서도 (칸, 회차) 키가 넘치거나 겹치지 않는다 — 큰 번호 지도도 예사 지도와 같이 좌표를 낸다. */
    @Test fun cellRoundKey_isDistinctForAnyGridNo() {
        val gridNos = listOf(Int.MIN_VALUE, -1, 0, 1, 10, 214_748_364, Int.MAX_VALUE - 1, Int.MAX_VALUE)
        val keys = gridNos.flatMap { g -> (1..4).map { r -> co.onecheck.ones1ght.android.ble.tracking.RadioMapIndex.cellRoundKey(g, r) } }
        assertEquals(keys.size, keys.toSet().size)
        assertTrue(BleRadioMap.from(strangeMaps.first { it.first == "huge grid_no" }.second, RadioMapFixture.anchors()) is BleRadioMap.Outcome.Ready)
    }

    /** 앱 훅(delegate·로그)이 던져도 앱으로 다시 나가지 않는다 — 층 판정·좌표 계산은 그대로 돈다. */
    @Test fun appHooksThatThrow_doNotEscape_andDetectionKeepsRunning() {
        val throwing = object : PositioningProviderDelegate {
            var floorCalls = 0
            var positionCalls = 0
            override fun onPosition(provider: PositioningProvider, coordinates: Coordinates, floorId: String?, atMs: Long) {
                positionCalls += 1
                throw IllegalStateException("app onPosition")
            }
            override fun onZone(provider: PositioningProvider, zoneId: String, status: ZoneEventStatus, floorId: String?, atMs: Long) =
                throw IllegalStateException("app onZone")
            override fun onFloorDetected(provider: PositioningProvider, floorId: String?) {
                floorCalls += 1
                throw IllegalStateException("app onFloorDetected")
            }
            override fun onReport(provider: PositioningProvider, code: SdkErrorCode, context: String) =
                throw IllegalStateException("app onReport")
            override fun onStoppedUnexpectedly(provider: PositioningProvider, retryable: Boolean, context: String) =
                throw IllegalStateException("app onStoppedUnexpectedly")
        }
        val p = provider { RadioMapFixture.response() }
        p.delegate = throwing
        p.logSink = { _, line ->
            logs.add(line)
            throw IllegalStateException("app onDebugLog")
        }
        p.start()
        scanner.hear("02:00:00:00:99:99", "Anchor 11") // E3011 → onReport 가 던진다
        standAt(6.5, 1.5, 15_000)

        assertTrue(p.isRunning)
        assertEquals("3", p.detectedFloor?.floorId)
        assertTrue("층을 잡은 뒤에도 좌표 계산은 돈다", p.isPositioning && throwing.positionCalls > 10)
        assertEquals(1, throwing.floorCalls)
        assertEquals("자리마다 한 번만 남긴다", 1, logs.count { it.contains("unexpected IllegalStateException at delegate") })
        p.stop()
        scanner.result = BleScanner.Start.BLUETOOTH_OFF
        p.start() // 실패 알림(onReport·onStoppedUnexpectedly)이 던져도
    }

    /** 스캐너가 시작에서 예상 못 한 예외를 던져도 start() 는 던지지 않는다 — 멈춘 것으로 알린다(다시 켜 보지 않는다). */
    @Test fun scannerThatThrowsOnStart_doesNotEscape() {
        val p = BleFloorProvider(
            { listOf(RadioMapFixture.floor()) },
            object : BleScanner {
                override fun start(onAdvert: (BleAdvert) -> Unit, onFailed: (errorCode: Int) -> Unit): BleScanner.Start =
                    throw IllegalStateException("BT Adapter is not turned ON")
                override fun stop() = throw SecurityException("no permission")
            },
            StandardTestDispatcher(scheduler),
            nowMs = { scheduler.currentTime },
        ).also {
            it.delegate = recorder
            it.logSink = { _, line -> logs.add(line) }
        }
        p.start()

        assertTrue(!p.isRunning)
        assertEquals(listOf(SdkErrorCode.FLOOR_NOT_DETECTED to "ble start error=IllegalStateException"), recorder.reports)
        assertEquals(listOf(false), recorder.stops)
        p.stop()
    }

    /** 전파지도를 받는 쪽이 Error 를 던져도(코루틴 밖으로 샌다) 처리기가 받는다 — 층은 계속 알린다. */
    @Test fun errorWhilePreparingTheMap_isCaughtByTheScopeHandler() {
        val p = provider { throw StackOverflowError("deep map") }
        p.start()
        standAt(6.5, 1.5, 5_000)

        assertTrue(p.isRunning)
        assertEquals(listOf<String?>("3"), recorder.floors)
        assertEquals(1, logs.count { it.contains("unexpected StackOverflowError at job") })
        p.stop()
    }

    /** 이상한 광고(주소·이름·데이터·세기)는 맞추지 않을 뿐 예외가 없다. */
    @Test fun strangeAdverts_neverThrow() {
        val p = provider { null }
        p.start()
        val odd = listOf(
            BleAdvert("", "", emptyList(), Int.MIN_VALUE, Long.MIN_VALUE),
            BleAdvert("zz:zz", "Anchor 11", listOf(ByteArray(0), ByteArray(1)), Int.MAX_VALUE, Long.MAX_VALUE),
            BleAdvert("02:00:00:00:00:A1:FF:FF", null, listOf(ByteArray(100_000) { 0x02 }), 0, 0),
            BleAdvert("02:00:00:00:00:A1", "\u0000￿", emptyList(), Int.MIN_VALUE, -1),
            BleAdvert("02:00:00:00:00:A1", null, emptyList(), Int.MAX_VALUE, -1),
        )
        repeat(4) {
            for (a in odd) scanner.onAdvert?.invoke(a)
            scheduler.advanceTimeBy(500)
            scheduler.runCurrent()
        }
        assertTrue(p.isRunning)
        p.stop()
    }

    /** 등록 목록이 이상해도(같은 층 둘 · 같은 MAC 두 층 · 빈 ID · 마스터 여럿) 켜고 판정하고 다시 읽을 때 예외가 없다. */
    @Test fun strangeAnchorLists_neverThrow() {
        var list = listOf(
            BleAnchorFloor("b-1", "3", listOf(BleAnchor(1, "A", "02:00:00:00:03:01", isMaster = true), BleAnchor(1, "A", "02:00:00:00:03:01", isMaster = true))),
            BleAnchorFloor("b-1", "3", listOf(BleAnchor(2, "B", "02:00:00:00:03:01"))),
            BleAnchorFloor("b-1", "", listOf(BleAnchor(3, "C", "02:00:00:00:04:01"))),
            BleAnchorFloor("", "", emptyList()),
        )
        val p = BleFloorProvider({ list }, scanner, StandardTestDispatcher(scheduler), nowMs = { scheduler.currentTime }).also {
            it.delegate = recorder
        }
        p.start()
        repeat(4) {
            scanner.hear("02:00:00:00:03:01", -50)
            scheduler.advanceTimeBy(500)
            scheduler.runCurrent()
        }
        list = list.reversed()
        p.reloadAnchors(BleRadioMapReload.REFETCH)
        list = emptyList()
        p.reloadAnchors(BleRadioMapReload.FORGET)
        assertTrue(!p.isRunning)
    }
}
