@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package co.onecheck.ones1ght.android.runtime

//
//  PositionSignalTest.kt
//  /positioning/logs 의 점마다 측위 신호(signal "uwb"·"ble")를 싣는다 — 낸 provider 로 점마다 정한다(2026-12-20).
//  서버는 필드가 없으면 "uwb" 로 보지만 SDK 는 두 경우 다 싣는다. 값은 전부 지어낸 것이다.
//

import co.onecheck.ones1ght.android.ble.BleFloorProvider
import co.onecheck.ones1ght.android.ble.FakeBleScanner
import co.onecheck.ones1ght.android.ble.FakeMotion
import co.onecheck.ones1ght.android.ble.RadioMapFixture
import co.onecheck.ones1ght.android.internal.SdkJson
import co.onecheck.ones1ght.android.model.Coordinates
import co.onecheck.ones1ght.android.positioning.FakeHubEngine
import co.onecheck.ones1ght.android.positioning.MockPositioningProvider
import co.onecheck.ones1ght.android.positioning.UwbPositioningProvider
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class PositionSignalTest {

    @get:Rule val server = MockWebServer()

    private val fx = CoordinatorFixture(server)

    /** 보낸 봉투(실패한 것 포함) 하나하나의 점 신호 — 보낸 순서대로. */
    private fun sentSignals(): List<List<String?>> =
        fx.routes.requests.filter { it.path.endsWith("/positioning/logs") }.map { rec ->
            SdkJson.parseToJsonElement(rec.body).jsonObject["points"]!!.jsonArray
                .map { it.jsonObject["signal"]?.jsonPrimitive?.content }
        }

    private fun TestScope.step(ms: Long) {
        testScheduler.advanceTimeBy(ms)
        testScheduler.runCurrent()
    }

    /** (a) 내장 UWB provider — 엔진이 낸 좌표는 "uwb". */
    @Test fun uwbEnginePoints_carryUwb() = runTest {
        val engine = FakeHubEngine()
        val uwb = UwbPositioningProvider.create(
            engine,
            StandardTestDispatcher(testScheduler),
            clock = { BASE_MS + testScheduler.currentTime },
        )
        uwb.license = "lic-0123456789"
        val c = with(fx) { started(uwb, flushThreshold = 1_000) }
        val hub = engine.current!!
        hub.onStarted()
        hub.onTrackingStarted(14)
        step(0)
        hub.onPosition(14, 1.0, 2.0, 0.5)
        step(1_000) // 다운샘플(4Hz)을 넘기게 1초 띄운다
        hub.onPosition(14, 3.0, 4.0, 0.5)
        step(0)

        c.flush()

        assertEquals(listOf(listOf<String?>("uwb", "uwb")), sentSignals())
        c.stop()
    }

    /** (b) BLE provider — 전파지도로 계산한 좌표는 "ble". 스캔부터 코디네이터 전송까지 진짜 길로 본다. */
    @Test fun blePositioningPoints_carryBle() = runTest {
        val scanner = FakeBleScanner { testScheduler.currentTime }
        val ble = BleFloorProvider(
            { listOf(RadioMapFixture.floor()) },
            scanner,
            StandardTestDispatcher(testScheduler),
            nowMs = { testScheduler.currentTime },
            radioMap = { _, _ -> RadioMapFixture.response() },
            motion = { FakeMotion() },
            wallClockMs = { BASE_MS + testScheduler.currentTime },
        )
        val c = with(fx) { started(ble, flushThreshold = 1_000) }
        // provider 의 판정·계산 고리가 가상 시계에 걸려 있다 — 확인이 실패해도 끄지 않으면 runTest 가 끝없이 시간을 돌린다.
        try {
            // 0.1초씩 흘리며 0.2초마다 칸 (6.5, 1.5) 자리의 세기를 네 기기에서 들려 준다(BleFloorProviderTest 와 같다).
            for (n in 0 until 250) {
                if (n % 2 == 0) for (d in RadioMapFixture.devices) scanner.hear(d.mac, RadioMapFixture.rssiAt(d, 6.5, 1.5))
                step(100)
            }
            assertTrue("BLE 좌표가 나와야 한다", ble.isPositioning && c.pendingCount > 0)

            c.flush()

            val signals = sentSignals().flatten()
            assertTrue(signals.isNotEmpty())
            assertEquals(setOf<String?>("ble"), signals.toSet())
        } finally {
            c.stop()
            c.teardown()
        }
    }

    /**
     * 신호는 봉투가 아니라 점에 붙는다 — 보내지 못한(503) UWB 점이 버퍼에 남은 채 BLE 점이 쌓여 한 봉투로 가도
     * 점마다 제 신호다. 앱이 begin(provider) 로 넣은 provider(여기선 Mock)는 UWB 로 본다.
     */
    @Test fun signalStaysWithEachPoint_acrossARetriedEnvelope() = runTest {
        var down = true
        fx.routes.handler = { path ->
            if (down && path.endsWith("/positioning/logs")) json("{}", 503) else fx.defaultResponse(path)
        }
        val injected = MockPositioningProvider()
        val c = with(fx) { started(injected, flushThreshold = 1_000) }
        injected.simulatePosition(Coordinates(1.0, 1.0, 0.0), "F", BASE_MS)
        c.flush()
        assertEquals("보내지 못한 점은 남는다", 1, c.pendingCount)

        // BLE provider 가 낸 점 — provider 가 부르는 것과 같은 delegate 호출이다.
        val ble = BleFloorProvider({ emptyList() }, FakeBleScanner { testScheduler.currentTime }, StandardTestDispatcher(testScheduler))
        c.onPosition(ble, Coordinates(2.0, 2.0, 0.0), "F", BASE_MS + 1_000)
        injected.simulatePosition(Coordinates(3.0, 3.0, 0.0), "F", BASE_MS + 2_000)
        down = false
        c.flush()

        assertEquals(
            "첫 봉투는 503, 다시 보낸 봉투에 옛 점과 새 점이 제 신호로 섞여 간다",
            listOf(listOf<String?>("uwb"), listOf<String?>("uwb", "ble", "uwb")),
            sentSignals(),
        )
        c.stop()
    }
}
