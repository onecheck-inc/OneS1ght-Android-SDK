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

    /**
     * 이 경로가 없는 옛 서버(404)는 등록 기기 없음과 같다 — 초기화는 통과하고 begin() 은 전과 같은 오류다. begin() 은 그래도
     * 늘 다시 묻는다 — 그 사이 서버가 올라가면 앱을 다시 켜지 않아도 BLE 로 간다(리뷰 ⑧: 예전엔 한 번 404 면 끝까지 안 물었다).
     */
    @Test fun oldServerWithoutThePath_failsAsBefore_butBeginAsksAgainEveryTime() {
        noUwb()
        h.routes.bleAnchorsStatus = 404
        initialize()
        assertEquals(1, h.routes.count("/positioning/ble-anchors"))

        assertTrue(beginError() is SdkError.OsVersionTooLow)
        assertTrue(beginError() is SdkError.OsVersionTooLow)
        assertEquals("begin() 마다 다시 묻는다", 3, h.routes.count("/positioning/ble-anchors"))
        assertEquals(0, h.bleCreated)

        h.routes.bleAnchorsStatus = 200 // 서버가 올라갔다
        h.routes.bleAnchorsBody = oneFloor
        assertEquals(null, beginError())
        assertTrue(h.bleMock.isRunning)
    }

    /**
     * 초기화가 네트워크로 실패한 뒤 begin() — UWB 갈래처럼 이때 마저 준비하고 목록을 받아 BLE 로 간다(리뷰 ①).
     * 예전엔 준비가 안 됐다고 목록을 받지 않아, 등록 기기가 있는데도 기기 오류(OsVersionTooLow)를 던졌다.
     */
    @Test fun beginAfterAFailedInitialize_preparesFirst_thenGoesBle() {
        noUwb()
        h.routes.verifyStatus = 500
        h.routes.bleAnchorsBody = oneFloor
        try {
            initialize()
            fail("초기화가 실패해야 한다")
        } catch (e: Exception) {
            assertFalse(OneS1ght.coordinatorRef!!.isPrepared)
        }

        h.routes.verifyStatus = 200 // 네트워크가 돌아왔다
        assertEquals(null, beginError())

        assertTrue(OneS1ght.coordinatorRef!!.isPrepared)
        assertTrue(h.bleMock.isRunning)
        assertEquals(listOf("3"), OneS1ght.coordinatorRef?.bleAnchorFloors?.map { it.floorId })
    }

    /** 준비가 또 실패하면 그 오류가 UWB 갈래와 같은 모양으로 나간다(기기 오류로 바꾸지 않는다). */
    @Test fun beginWhilePrepareStillFails_throwsThePrepareErrorLikeTheUwbBranch() {
        fun beginFailure(): Throwable? = try {
            h.await { OneS1ght.floorSession().begin() }
            null
        } catch (e: Throwable) {
            e
        }
        h.routes.verifyStatus = 500
        h.routes.bleAnchorsBody = oneFloor
        runCatching { initialize() }
        val uwb = beginFailure() // UWB 를 쓸 수 있는 기기

        noUwb()
        val ble = beginFailure()

        assertTrue("준비 오류여야 한다: $uwb", uwb is co.onecheck.ones1ght.android.network.ApiError)
        assertEquals(uwb?.javaClass, ble?.javaClass)
        assertEquals(uwb?.message, ble?.message)
        assertEquals(0, h.bleCreated)
    }

    /**
     * 등록 기기는 있는데 쓸 수 있는 것(MAC 을 읽을 수 있는 기기 · 건물/층 ID 있는 층)이 없다 — provider 와 같은 거르기로 보고
     * 전과 같은 기기 오류다(리뷰 ⑦). 예전엔 BLE 로 갔다가 곧바로 ENGINE_FAILED 로 닫혔다.
     */
    @Test fun onlyUnusableDevices_failsWithTheDeviceErrorAsBefore() {
        noUwb()
        h.routes.bleAnchorsBody =
            """{ "floors": [
                 { "building_id": "b-1", "floor_id": "3", "anchors": [ { "id": 1, "name": "A" }, { "id": 2, "name": "B", "mac": "bad" } ] },
                 { "building_id": "b-1", "floor_id": "", "anchors": [ { "id": 3, "name": "C", "mac": "02:00:00:00:00:C3" } ] } ] }"""
        initialize()
        assertEquals(2, OneS1ght.coordinatorRef?.bleAnchorFloors?.size)

        assertTrue(beginError() is SdkError.OsVersionTooLow)
        assertEquals(0, h.bleCreated)
        assertFalse(OneS1ght.floorSession().isRunning)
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
