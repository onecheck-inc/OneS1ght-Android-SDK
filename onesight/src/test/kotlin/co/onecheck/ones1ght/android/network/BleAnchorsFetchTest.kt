package co.onecheck.ones1ght.android.network

import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** 콘솔에 등록된 고정 BLE 기기 목록 — 경로·헤더·응답 모양. 값은 전부 지어낸 것이다. */
class BleAnchorsFetchTest {

    @get:Rule val server = MockWebServer()

    private lateinit var client: ApiClient

    @Before
    fun setUp() {
        client = ApiClient.create("ock_sdk_x", server.url("/api/sdk/v1").toString().trimEnd('/'))
    }

    @Test fun pathMethodHeaderAndDecode() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """
                { "floors": [
                    { "building_id": "b-1", "floor_id": "3", "something_new": 1,
                      "anchors": [
                        { "id": 11, "name": "Anchor A", "mac": "02:00:00:00:00:A1", "x": 0.5, "y": 0.4, "z": 2.4, "is_master": true },
                        { "id": 12, "name": "Display One", "mac": null, "x": null, "y": null, "z": null }
                      ] },
                    { "building_id": "b-1", "floor_id": "4", "anchors": [] }
                ] }
                """.trimIndent(),
            ),
        )

        val res = client.bleAnchors()

        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("/api/sdk/v1/positioning/ble-anchors", req.path)
        assertEquals("ock_sdk_x", req.getHeader("X-SDK-Key"))

        assertEquals(listOf("3", "4"), res.floors.map { it.floorId })
        assertEquals("b-1", res.floors[0].buildingId)
        val (a, b) = res.floors[0].anchors
        assertEquals(11L, a.id)
        assertEquals("Anchor A", a.name)
        assertEquals("02:00:00:00:00:A1", a.mac)
        assertEquals(2.4, a.z!!, 1e-9)
        assertTrue("마스터 표시", a.isMaster)
        assertFalse("is_master 가 없으면(옛 서버) 마스터 아님", b.isMaster)
        assertNull("MAC 없이 등록된 기기도 받는다", b.mac)
        assertNull(b.x)
        assertTrue(res.floors[1].anchors.isEmpty())
    }

    @Test fun emptyBodyMeansNoDevices() = runTest {
        server.enqueue(MockResponse().setBody("{}"))

        assertTrue(client.bleAnchors().floors.isEmpty())
    }

    /** 이 경로가 없는 옛 서버 — 호출한 쪽이 「등록 기기 없음」으로 접을 수 있게 NotFound 로 구분돼야 한다. */
    @Test fun oldServerAnswers404AsNotFound() = runTest {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{ "detail": "Not Found" }"""))

        try {
            client.bleAnchors()
            fail("404 인데 통과함")
        } catch (e: ApiError.NotFound) {
            // 통과
        }
    }
}
