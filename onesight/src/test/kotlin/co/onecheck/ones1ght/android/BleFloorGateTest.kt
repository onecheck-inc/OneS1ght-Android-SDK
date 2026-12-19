package co.onecheck.ones1ght.android

//
//  BleFloorGateTest.kt
//  UWB 를 못 쓰는 기기의 begin() — 콘솔에 등록된 고정 BLE 기기가 있을 때만 BLE 층 탐지로 간다.
//
//  · 등록 기기가 있으면: 오류 대신 BLE provider 가 켜지고, 그 provider 가 올린 층이 onFloorDetected 로 나간다.
//  · 없으면(빈 목록·옛 서버 404·못 받음): 전과 같은 기기 오류다.
//  · UWB 를 쓸 수 있는 기기는 등록 기기가 있어도 전과 같이 내장 측위로 간다.
//  값은 전부 지어낸 것이다.
//

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class BleFloorGateTest {

    private lateinit var h: JavaInteropHarness

    private val oneFloor =
        """{ "floors": [ { "building_id": "b-1", "floor_id": "3",
             "anchors": [ { "id": 1, "name": "Anchor A", "mac": "02:00:00:00:00:A1", "x": 0.5, "y": 0.4, "z": 2.4 } ] } ] }"""

    @Before fun setUp() {
        h = JavaInteropHarness.start()
    }

    @After fun tearDown() {
        h.close()
    }

    private fun noUwb(sdkInt: Int = 34) {
        h.capability.sdkInt = sdkInt
        h.capability.supported = false
    }

    private fun initialize() {
        OneS1ght.identify("user-1")
        h.await { OneS1ght.initialize(h.context(), "ock_ble_gate", h.baseUrl()) }
    }

    private fun beginError(): SdkError? = try {
        h.await { OneS1ght.floorSession().begin() }
        null
    } catch (e: SdkError) {
        e
    }

    @Test fun initializeFetchesTheListOnce_withTheSdkKey() {
        h.routes.bleAnchorsBody = oneFloor
        initialize()

        val calls = h.routes.requests.filter { it.path.endsWith("/positioning/ble-anchors") }
        assertEquals(1, calls.size)
        assertEquals("ock_ble_gate", calls.single().sdkKey)
        assertEquals(listOf("3"), OneS1ght.coordinatorRef?.bleAnchorFloors?.map { it.floorId })
    }

    @Test fun noUwbDevice_withRegisteredDevices_startsBleAndRelaysTheFloor() {
        for (sdkInt in listOf(34, 37)) { // OS 미달 · 칩 없음 둘 다
            noUwb(sdkInt)
            h.routes.bleAnchorsBody = oneFloor
            initialize()
            val floors = CopyOnWriteArrayList<String>()
            OneS1ght.floorSession().onFloorDetected = SessionFloorListener { floors.add(it ?: "null") }

            assertEquals(null, beginError())

            assertTrue(h.bleMock.isRunning)
            assertTrue(OneS1ght.floorSession().isRunning)
            assertEquals("내장(UWB) provider 는 만들지 않는다", 0, h.builtInCreated)

            h.bleMock.simulateFloorDetected("3")
            h.eventually("층이 앱에 전달되지 않음") { floors.toList() == listOf("3") }

            h.await { OneS1ght.reset() }
            FloorSession.shared.clearForTest()
        }
        assertEquals("기기마다 한 번씩 만든다", 2, h.bleCreated)
    }

    @Test fun noUwbDevice_withoutRegisteredDevices_failsAsBefore() {
        noUwb(34)
        initialize() // 응답 `{}` — 등록 기기 없음
        assertTrue(beginError() is SdkError.OsVersionTooLow)

        h.await { OneS1ght.reset() }
        noUwb(37)
        initialize()
        assertTrue(beginError() is SdkError.DeviceNotSupported)

        assertEquals(0, h.bleCreated)
        assertFalse(h.bleMock.isRunning)
    }

    /** 이 경로가 없는 옛 서버(404)는 등록 기기 없음과 같다 — 초기화는 통과하고, begin() 마다 다시 묻지도 않는다. */
    @Test fun oldServerWithoutThePath_initializesAndFailsAsBefore() {
        noUwb()
        h.routes.bleAnchorsStatus = 404
        initialize()

        assertTrue(beginError() is SdkError.OsVersionTooLow)
        assertTrue(beginError() is SdkError.OsVersionTooLow)
        assertEquals(1, h.routes.count("/positioning/ble-anchors"))
        assertEquals(0, h.bleCreated)
    }

    /** 초기화 때 목록을 못 받았으면(서버 오류) 초기화는 통과하고, begin() 이 한 번 더 받는다. */
    @Test fun listFailureDoesNotBlockInitialize_andBeginFetchesAgain() {
        noUwb()
        h.routes.bleAnchorsStatus = 500
        initialize()
        assertTrue(beginError() is SdkError.OsVersionTooLow)

        h.routes.bleAnchorsStatus = 200
        h.routes.bleAnchorsBody = oneFloor
        assertEquals(null, beginError())
        assertTrue(h.bleMock.isRunning)
    }

    /** begin() 마다 목록을 새로 받는다 — 앱을 켜 둔 채(측위는 안 하는 동안) 콘솔에서 바꾼 것도 반영한다. */
    @Test fun noUwbDevice_beginRefetchesTheListEveryTime() {
        noUwb()
        h.routes.bleAnchorsBody = oneFloor
        initialize()
        assertEquals(1, h.routes.count("/positioning/ble-anchors"))

        assertEquals(null, beginError())
        assertEquals(2, h.routes.count("/positioning/ble-anchors"))
        h.await { OneS1ght.floorSession().end() }

        h.routes.bleAnchorsBody = """{ "floors": [ { "building_id": "b-1", "floor_id": "5",
             "anchors": [ { "id": 9, "name": "Anchor Z", "mac": "02:00:00:00:05:01" } ] } ] }"""
        assertEquals(null, beginError())
        assertEquals(3, h.routes.count("/positioning/ble-anchors"))
        assertEquals(listOf("5"), OneS1ght.coordinatorRef?.bleAnchorFloors?.map { it.floorId })
        assertTrue(h.bleMock.isRunning)
    }

    /** begin() 때 못 받으면 받아 둔 목록으로 시작한다. */
    @Test fun noUwbDevice_beginFetchFailure_usesTheCachedList() {
        noUwb()
        h.routes.bleAnchorsBody = oneFloor
        initialize()

        h.routes.bleAnchorsStatus = 500
        assertEquals(null, beginError())

        assertTrue(h.bleMock.isRunning)
        assertEquals(listOf("3"), OneS1ght.coordinatorRef?.bleAnchorFloors?.map { it.floorId })
    }

    @Test fun notInitialized_failsWithTheDeviceErrorAsBefore() {
        noUwb()
        try {
            h.await { FloorSession.shared.begin() }
            fail("초기화 전인데 통과함")
        } catch (e: SdkError) {
            assertTrue("초기화 전에는 전과 같이 기기 오류가 먼저다", e is SdkError.OsVersionTooLow)
        }
        assertEquals(0, h.bleCreated)
    }

    @Test fun uwbDevice_isUntouchedEvenWithRegisteredDevices() {
        h.routes.bleAnchorsBody = oneFloor
        initialize()

        assertEquals(null, beginError())

        assertTrue(h.mock.isRunning)
        assertEquals(1, h.builtInCreated)
        assertEquals(0, h.bleCreated)
        assertFalse(h.bleMock.isRunning)
    }
}
