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

/** 한 층의 BLE 전파지도 — 경로·헤더·응답 모양. 값은 전부 지어낸 것이다. */
class RadioMapFetchTest {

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
                { "building_id": "b-1", "floor_id": "3", "has_map": true, "version": 2, "sparse": false,
                  "grid_size_m": 0.91, "map_north_compass_deg": 232.0, "offset_x": 0.5, "offset_y": 0.4,
                  "something_new": 1,
                  "cells": [
                    { "grid_no": 1, "grid_x": 0, "grid_y": 0, "x0": 0.0, "x1": 0.91, "y0": 0.0, "y1": 0.91,
                      "cx": 0.455, "cy": 0.455, "status": "DONE", "scan_count": 4 },
                    { "grid_no": 2, "grid_x": 1, "grid_y": 0, "x0": 0.91, "x1": 1.82, "y0": 0.0, "y1": 0.91,
                      "cx": 1.365, "cy": 0.455, "status": "BLOCKED", "scan_count": 0 }
                  ],
                  "devices": [
                    { "anchor_id": 11, "mac": "02:00:00:00:00:A1",
                      "grid_no": [1, 1], "round": [1, 2], "rssi": [-51, -55],
                      "rssi_min": [-60, null], "rssi_max": [-47, null], "hit_count": [12, 9] }
                  ] }
                """.trimIndent(),
            ),
        )

        val res = client.radioMap("b-1", "3")

        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("/api/sdk/v1/positioning/buildings/b-1/floor/3/radio-map", req.path)
        assertEquals("ock_sdk_x", req.getHeader("X-SDK-Key"))

        assertTrue(res.hasMap)
        assertEquals(2, res.version)
        assertFalse(res.sparse)
        assertEquals(0.91, res.gridSizeM!!, 1e-9)
        assertEquals(232.0, res.mapNorthCompassDeg!!, 1e-9)
        assertEquals(0.5, res.offsetX, 1e-9)
        assertEquals(0.4, res.offsetY, 1e-9)
        assertEquals(listOf("DONE", "BLOCKED"), res.cells.map { it.status })
        assertEquals(1.365, res.cells[1].cx, 1e-9)
        assertEquals(4, res.cells[0].scanCount)
        val d = res.devices.single()
        assertEquals(11L, d.anchorId)
        assertEquals("02:00:00:00:00:A1", d.mac)
        assertEquals(listOf(1, 2), d.round)
        assertEquals(listOf(-51, -55), d.rssi)
        assertEquals("최소·최대는 없는 줄이 있다", listOf(-60, null), d.rssiMin)
        assertEquals(listOf(-47, null), d.rssiMax)
        assertEquals(listOf(12, 9), d.hitCount)
    }

    /** 전파지도가 없는 층 — 200 에 값들이 비어(null) 온다. */
    @Test fun floorWithoutMap() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """
                { "building_id": "b-1", "floor_id": "4", "has_map": false, "version": null, "sparse": null,
                  "grid_size_m": null, "map_north_compass_deg": null, "offset_x": null, "offset_y": null,
                  "cells": [], "devices": [] }
                """.trimIndent(),
            ),
        )

        val res = client.radioMap("b-1", "4")

        assertFalse(res.hasMap)
        assertNull(res.gridSizeM)
        assertEquals(0.0, res.offsetX, 0.0)
        assertTrue(res.cells.isEmpty())
        assertTrue(res.devices.isEmpty())
    }

    /** ID 는 경로 한 조각으로만 들어간다 — `/` 가 섞여도 다른 경로를 치지 않는다. */
    @Test fun idsAreEncodedAsOnePathSegmentEach() = runTest {
        server.enqueue(MockResponse().setBody("""{ "has_map": false }"""))

        client.radioMap("b/1", "3?x")

        assertEquals("/api/sdk/v1/positioning/buildings/b%2F1/floor/3%3Fx/radio-map", server.takeRequest().path)
    }

    /** 이 경로가 없는 옛 서버·이 키가 볼 수 없는 층 — 호출한 쪽이 「층만 알림」으로 접을 수 있게 NotFound 로 구분돼야 한다. */
    @Test fun notFoundIsTyped() = runTest {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{ "detail": "Not Found" }"""))

        try {
            client.radioMap("b-1", "3")
            fail("404 인데 통과함")
        } catch (e: ApiError.NotFound) {
            // 통과
        }
    }
}
