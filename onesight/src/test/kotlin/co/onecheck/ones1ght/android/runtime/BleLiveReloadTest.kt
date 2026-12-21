@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package co.onecheck.ones1ght.android.runtime

//
//  BleLiveReloadTest.kt
//  콘솔에서 BLE 등록 기기·전파지도를 바꾸면(`ble.changed`) 앱을 다시 켜지 않아도 반영된다 — 신호 읽기, 코디네이터가 목록을
//  다시 받아 BLE provider 에 잇는 길, 겹친 신호 접기. iOS `BleLiveReloadTests` 와 같은 것을 본다. 값은 전부 지어낸 것이다.
//

import co.onecheck.ones1ght.android.ble.BleAnchorsReloadable
import co.onecheck.ones1ght.android.ble.BleFloorProvider
import co.onecheck.ones1ght.android.ble.BleRadioMapReload
import co.onecheck.ones1ght.android.ble.BleRecorder
import co.onecheck.ones1ght.android.ble.FakeBleScanner
import co.onecheck.ones1ght.android.model.BleChange
import co.onecheck.ones1ght.android.model.ConfigChange
import co.onecheck.ones1ght.android.model.parse
import co.onecheck.ones1ght.android.positioning.MockPositioningProvider
import co.onecheck.ones1ght.android.positioning.PositioningProvider
import co.onecheck.ones1ght.android.positioning.PositioningProviderDelegate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 신호 읽기 — `ble.changed` 는 SDK 안에서만 쓴다(고객사 onConfigChanged 로는 가지 않는다). */
class BleChangedSignalTest {

    @Test fun bleChanged_isInternal_keepsTheSeq_andCarriesNoPublicChange() {
        val data = """{"seq":7,"tenant_id":7,"kind":"radio_map"}"""
        val (seq, change) = ConfigChange.parse("ble.changed", data)!!
        assertEquals(7, seq)
        assertNull("고객사 onConfigChanged 로는 가지 않는다", change)
        assertEquals(BleChange(null, null, BleChange.Kind.RADIO_MAP), BleChange.parse("ble.changed", data))
    }

    @Test fun bleChanged_withIds_keepsThemAsAHint() {
        assertEquals(
            BleChange("b-1", "3", BleChange.Kind.ANCHORS),
            BleChange.parse("ble.changed", """{"seq":8,"building_id":"b-1","floor_id":"3","kind":"anchors"}"""),
        )
    }

    @Test fun bleChanged_missingOrUnknownKind_isAnchors() {
        assertEquals(BleChange.Kind.ANCHORS, BleChange.parse("ble.changed", """{"seq":9}""")?.kind)
        assertEquals(BleChange.Kind.ANCHORS, BleChange.parse("ble.changed", """{"seq":10,"kind":"something_new"}""")?.kind)
    }

    @Test fun otherEvents_andBrokenJson_carryNoBleChange() {
        assertNull(BleChange.parse("zones.changed", """{"seq":1}"""))
        assertNull(BleChange.parse("hello", """{"seq":1}"""))
        assertNull(BleChange.parse("ble.changed", "not json"))
    }

    /** 일련번호는 BLE 신호도 센다 — 이어지면 재동기화가 없고, BLE 신호는 BLE 쪽으로만 간다. */
    @Test fun stream_routesBleChangedSeparately_andKeepsSeqTracking() {
        val changes = mutableListOf<ConfigChange>()
        val bles = mutableListOf<BleChange>()
        val stream = deadStream({ changes.add(it) })
        stream.onBleChange = { bles.add(it) }

        stream.ingest(SseFrame("hello", """{"seq":10}"""))
        stream.ingest(SseFrame("ble.changed", """{"seq":11,"kind":"anchors"}"""))
        stream.ingest(SseFrame("zones.changed", """{"seq":12,"floor_id":"f"}"""))
        assertEquals(listOf<ConfigChange>(ConfigChange.ZonesChanged("f")), changes)
        assertEquals(1, bles.size)

        stream.ingest(SseFrame("ble.changed", """{"seq":14,"kind":"radio_map"}""")) // 13 을 놓쳤다
        assertEquals(ConfigChange.ResyncNeeded, changes.last())
        assertEquals(BleChange.Kind.RADIO_MAP, bles.last().kind)
    }

    /** 스트림을 만드는 쪽(LiveStreamController)이 만드는 스트림마다 BLE 신호 자리를 단다 — 만드는 자리(factory) 모양은 그대로다. */
    @Test fun controller_wiresTheBleCallbackOnEveryStreamItCreates() {
        val bles = mutableListOf<BleChange>()
        val created = mutableListOf<LiveConfigStream>()
        val controller = LiveStreamController(
            factory = { onChange, onLog -> deadStream(onChange, onLog).also { created.add(it) } },
            onChange = {},
            onLog = { _, _ -> },
            onBleChange = { bles.add(it) },
        )
        controller.ensure(wanted = true, floor = null)
        created.single().ingest(SseFrame("ble.changed", """{"seq":1,"kind":"anchors"}"""))
        assertEquals(1, bles.size)
        controller.detach()
    }
}

/** 붙지 않는 스트림 — 수신 루프를 띄울 스코프가 이미 취소돼 있다(ingest 만 직접 부른다). */
private fun deadStream(onChange: (ConfigChange) -> Unit, log: (LogLevel, String) -> Unit = { _, _ -> }) =
    LiveConfigStream(
        http = OkHttpClient(),
        baseUrl = "https://example.test/api/sdk/v1",
        apiKey = "ock_test",
        scope = CoroutineScope(Job().also { it.cancel() }),
        onChange = onChange,
        log = log,
    )

class BleLiveReloadTest {

    @get:Rule val server = MockWebServer()

    private val routes = Routes()

    /** 코디네이터가 부르는 reloadAnchors 를 적어 두는 provider. */
    private class SpyBleProvider : PositioningProvider, BleAnchorsReloadable {
        override var delegate: PositioningProviderDelegate? = null
        val reloads = CopyOnWriteArrayList<BleRadioMapReload>()
        override fun start() {}
        override fun stop() {}
        override fun reloadAnchors(radioMaps: BleRadioMapReload) {
            reloads.add(radioMaps)
        }
    }

    /** 응답할 등록 목록 — 테스트가 콘솔 대신 바꾼다. */
    @Volatile private var anchorsAnswer: Pair<Int, String> = 200 to ONE_FLOOR

    /** 서면 다음 등록 목록 요청을 붙잡아 둔다(받는 중에 신호가 겹치게). */
    @Volatile private var hold: CountDownLatch? = null

    @Before fun setUp() {
        server.dispatcher = routes
        routes.handler = { path ->
            when {
                path.endsWith("/auth/verify") -> json(VERIFY_OK)
                path.endsWith("/positioning/ble-anchors") -> {
                    hold?.let { h ->
                        hold = null
                        h.await(5, TimeUnit.SECONDS)
                    }
                    json(anchorsAnswer.second, anchorsAnswer.first)
                }
                else -> json("{}")
            }
        }
    }

    @After fun tearDown() {
        hold?.countDown()
    }

    private val anchorFetches: Int get() = routes.count("/positioning/ble-anchors")

    private suspend fun kotlinx.coroutines.test.TestScope.started(provider: PositioningProvider): SessionCoordinator {
        val c = makeCoordinator(server)
        c.prepare()
        c.identify("pf_1")
        c.start(provider)
        return c
    }

    // MARK: 진짜 BLE provider 로 끝까지 — 스트림이 받은 신호가 코디네이터를 거쳐 provider 에 닿는다

    @Test fun bleChanged_refetchesTheList_andTheRunningProviderUsesIt_withoutRestartingTheScan() = runTest {
        val scanner = FakeBleScanner { testScheduler.currentTime }
        val recorder = BleRecorder()
        var stream: LiveConfigStream? = null
        val c = makeCoordinator(server, liveFactory = { onChange, onLog -> deadStream(onChange, onLog).also { stream = it } })
        c.prepare()
        c.identify("pf_1")
        // 운영(SdkWiring)과 같이 켤 때·다시 읽을 때마다 코디네이터가 받아 둔 목록을 읽는다.
        val p = BleFloorProvider({ c.bleAnchorFloors.orEmpty() }, scanner, StandardTestDispatcher(testScheduler), nowMs = { testScheduler.currentTime })
        c.start(p)
        assertTrue(p.isRunning)
        p.delegate = recorder // 코디네이터 대신 층을 받아 적는다(층 콜백만 본다)
        repeat(2) {
            scanner.hear("02:00:00:00:03:01")
            testScheduler.advanceTimeBy(500)
            testScheduler.runCurrent()
        }
        assertEquals(listOf<String?>("3"), recorder.floors)
        assertEquals("초기화 때 한 번", 1, anchorFetches)

        anchorsAnswer = 200 to TWO_FLOORS
        stream!!.ingest(SseFrame("ble.changed", """{"seq":1,"tenant_id":7,"kind":"anchors"}"""))
        eventually { !c.isReloadingBleAnchors && anchorFetches == 2 }

        assertEquals(listOf("3", "4"), c.bleAnchorFloors?.map { it.floorId })
        assertEquals("스캔을 다시 걸지 않는다", 1, scanner.starts)
        repeat(10) {
            scanner.hear("02:00:00:00:04:01")
            testScheduler.advanceTimeBy(500)
            testScheduler.runCurrent()
        }
        assertEquals("새로 등록한 층을 앱을 다시 켜지 않고 찾는다", listOf<String?>("3", "4"), recorder.floors)
        // provider 의 판정 루프가 가상 시계에 걸려 있다 — 끄지 않으면 runTest 가 끝없이 시간을 돌린다.
        c.stop()
        c.teardown()
    }

    // MARK: 무엇을 넘기는가

    @Test fun bleChanged_refetchesTheRadioMapsToo_whateverTheKind() = runTest {
        val spy = SpyBleProvider()
        val c = started(spy)

        c.handleBleChange(BleChange(null, null, BleChange.Kind.ANCHORS))
        eventually { spy.reloads.size == 1 }
        c.handleBleChange(BleChange("b-1", "3", BleChange.Kind.RADIO_MAP))
        eventually { spy.reloads.size == 2 }

        assertEquals(listOf(BleRadioMapReload.REFETCH, BleRadioMapReload.REFETCH), spy.reloads.toList())
        assertEquals(3, anchorFetches)
        c.teardown()
    }

    /** 재동기화(재연결·놓친 이벤트)도 목록을 다시 받는다. 전파지도는 잊기만 하고(도는 계산은 그대로), 고객사에게는 그대로 넘긴다. */
    @Test fun resync_refetchesTheList_andForgetsTheRadioMaps() = runTest {
        val spy = SpyBleProvider()
        val c = started(spy)
        val forwarded = mutableListOf<ConfigChange>()
        c.onConfigChange = { forwarded.add(it) }

        c.deliverConfigChange(ConfigChange.ResyncNeeded)
        eventually { spy.reloads.size == 1 }

        assertEquals(listOf(BleRadioMapReload.FORGET), spy.reloads.toList())
        assertEquals(2, anchorFetches)
        assertEquals(listOf<ConfigChange>(ConfigChange.ResyncNeeded), forwarded)
        c.teardown()
    }

    /** 받는 중에 신호가 또 오면 접어 두었다가 끝난 뒤 한 번만 더 받는다 — 동시에 둘을 받지 않는다. */
    @Test fun signalsWhileFetching_coalesceIntoOneMoreFetch() = runTest {
        val spy = SpyBleProvider()
        val c = started(spy)
        val held = CountDownLatch(1)
        hold = held

        c.deliverConfigChange(ConfigChange.ResyncNeeded)
        eventually { anchorFetches == 2 } // 첫 요청이 서버에 닿아 붙잡혀 있다
        c.handleBleChange(BleChange(null, null, BleChange.Kind.ANCHORS))
        c.handleBleChange(BleChange(null, null, BleChange.Kind.RADIO_MAP))
        c.deliverConfigChange(ConfigChange.ResyncNeeded)
        never(100) { anchorFetches > 2 }

        held.countDown()
        eventually { !c.isReloadingBleAnchors && spy.reloads.size == 2 }
        never(100) { anchorFetches > 3 }

        assertEquals("끝난 뒤 한 번만 더", 3, anchorFetches)
        assertEquals(
            "겹친 것 중 ble.changed 가 있으면 전파지도까지 다시 받는다",
            listOf(BleRadioMapReload.FORGET, BleRadioMapReload.REFETCH),
            spy.reloads.toList(),
        )
        c.teardown()
    }

    /** 못 받으면 받아 둔 목록 그대로다 — 그래도 provider 에는 알려 전파지도는 다시 받게 한다. */
    @Test fun fetchFailure_keepsTheOldList() = runTest {
        val spy = SpyBleProvider()
        val c = started(spy)
        anchorsAnswer = 500 to "{}"

        c.handleBleChange(BleChange(null, null, BleChange.Kind.ANCHORS))
        eventually { spy.reloads.size == 1 }

        assertEquals(listOf("3"), c.bleAnchorFloors?.map { it.floorId })
        assertEquals(listOf(BleRadioMapReload.REFETCH), spy.reloads.toList())
        c.teardown()
    }

    /** BLE provider 로 측위 중이 아니면 받지 않는다 — 다음 begin() 이 새로 받는다(UWB 폰·측위 안 하는 동안 서버를 두드리지 않는다). */
    @Test fun notPositioningOverBle_doesNotFetch() = runTest {
        val c = makeCoordinator(server)
        c.prepare()
        c.handleBleChange(BleChange(null, null, BleChange.Kind.ANCHORS))
        c.deliverConfigChange(ConfigChange.ResyncNeeded)
        never(100) { anchorFetches > 1 }

        val other = started(MockPositioningProvider())
        other.handleBleChange(BleChange(null, null, BleChange.Kind.ANCHORS))
        other.deliverConfigChange(ConfigChange.ResyncNeeded)
        never(100) { anchorFetches > 2 }
        assertEquals("UWB 등 다른 provider 면 받지 않는다(초기화 두 번뿐)", 2, anchorFetches)
        c.teardown()
        other.teardown()
    }

    /**
     * 옛 서버(404)면 콘솔 변경 때는 다시 묻지 않는다 — begin() 의 새로 받기만 늘 다시 묻는다(리뷰 ⑧). 또 404 면 다시 적어 둔다.
     */
    @Test fun oldServer_changesDoNotAskAgain_butBeginDoes() = runTest {
        anchorsAnswer = 404 to "{}"
        val spy = SpyBleProvider()
        val c = started(spy)
        assertEquals(1, anchorFetches)

        c.handleBleChange(BleChange(null, null, BleChange.Kind.ANCHORS))
        eventually { spy.reloads.size == 1 }
        c.deliverConfigChange(ConfigChange.ResyncNeeded)
        eventually { spy.reloads.size == 2 }
        assertEquals("ble.changed·재동기화는 묻지 않는다", 1, anchorFetches)

        c.refreshBleAnchorsOnBegin()
        assertEquals("begin 은 다시 묻는다", 2, anchorFetches)
        c.handleBleChange(BleChange(null, null, BleChange.Kind.ANCHORS))
        eventually { spy.reloads.size == 3 }
        assertEquals("또 404 — 다시 적어 둔다", 2, anchorFetches)

        anchorsAnswer = 200 to ONE_FLOOR // 서버가 올라갔다
        c.refreshBleAnchorsOnBegin()
        assertEquals(listOf("3"), c.bleAnchorFloors?.map { it.floorId })
        c.handleBleChange(BleChange(null, null, BleChange.Kind.ANCHORS))
        eventually { spy.reloads.size == 4 }
        assertEquals("이제는 콘솔 변경 때도 묻는다", 4, anchorFetches)
        c.teardown()
    }

    /** 측위를 끈 뒤 온 신호는 넘긴다. */
    @Test fun afterStop_signalsAreIgnored() = runTest {
        val spy = SpyBleProvider()
        val c = started(spy)
        c.stop()

        c.handleBleChange(BleChange(null, null, BleChange.Kind.ANCHORS))
        never(100) { anchorFetches > 1 }
        assertTrue(spy.reloads.isEmpty())
        c.teardown()
    }

    private companion object {
        const val ONE_FLOOR =
            """{ "floors": [ { "building_id": "b-1", "floor_id": "3", "anchors": [ { "id": 1, "name": "A", "mac": "02:00:00:00:03:01" } ] } ] }"""
        const val TWO_FLOORS =
            """{ "floors": [ { "building_id": "b-1", "floor_id": "3", "anchors": [ { "id": 1, "name": "A", "mac": "02:00:00:00:03:01" } ] }, """ +
                """{ "building_id": "b-1", "floor_id": "4", "anchors": [ { "id": 3, "name": "C", "mac": "02:00:00:00:04:01" } ] } ] }"""
    }
}
