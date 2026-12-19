package co.onecheck.ones1ght.android.ble

//
//  BleFloorProvider.kt
//  UWB 를 쓸 수 없는 기기에서 BLE 로 「지금 어느 층인가」를 찾고, 그 층에 전파지도가 있으면 좌표도 낸다.
//
//  · 재료는 콘솔에 등록된 고정 BLE 기기 목록이다(초기화 때 받아 둔 것 — SessionCoordinator.bleAnchorFloors).
//  · 층: 스캔([BleScanner]) → 등록 기기인지 가림([BleAnchorMatcher]) → 층 고름([BleFloorDetector] — 층마다 지정한
//    마스터 기기가 들리면 그 층) →
//    `onFloorDetected` 로 층 ID 를 올린다. UWB 엔진이 층을 올리는 것과 같은 길이라 앱에는 같은 콜백으로 보인다.
//  · 좌표: 층을 잡으면 그 층의 전파지도를 한 번 받아([BleRadioMap]) 계산을 돌리고([BlePositionTracker]),
//    `onPosition` 으로 도면 좌표를 올린다 — 이것도 UWB 엔진이 좌표를 올리는 것과 같은 길이다. 전파지도가 없거나
//    쓸 수 없는 층에서는 층만 알리고 그 사실을 한 번 남긴다(E3010). 층을 잃으면 계산도 멈춘다.
//  · 좌표 계산이 예외로 멈추거나 숫자가 아닌 값을 내도 앱으로 번지지 않는다 — 그 층의 좌표만 끄고(E3010) 층은 계속 알린다.
//  · **구역 이벤트는 내지 않는다.**
//  · 상태는 코어 디스패처(메인) 한 스레드에서만 만진다. 스캔 콜백도 메인으로 온다.
//

import android.os.SystemClock
import co.onecheck.ones1ght.android.ble.tracking.BleScanWatchdog
import co.onecheck.ones1ght.android.ble.tracking.MotionSource
import co.onecheck.ones1ght.android.model.BleAnchorFloor
import co.onecheck.ones1ght.android.model.Coordinates
import co.onecheck.ones1ght.android.model.ResRadioMap
import co.onecheck.ones1ght.android.network.ApiError
import co.onecheck.ones1ght.android.positioning.PositioningProvider
import co.onecheck.ones1ght.android.positioning.PositioningProviderDelegate
import co.onecheck.ones1ght.android.runtime.LogLevel
import co.onecheck.ones1ght.android.runtime.SdkErrorCode
import co.onecheck.ones1ght.android.runtime.SdkLocalized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * @param anchors 지금 세션이 받아 둔 등록 목록 — 시작할 때마다 묻는다(키를 바꾸면 세션이 새로 만들어진다).
 * @param nowMs 단조 시계(ms). 테스트가 바꿔 끼운다.
 * @param radioMap 한 층의 전파지도를 서버에서 받는다(건물 ID·층 ID). 받을 길이 없으면 null 을 돌려준다.
 *   이 값이나 [motion] 이 없으면 층까지만 찾는다.
 * @param motion 좌표 계산이 쓸 움직임 입력을 새로 만든다.
 * @param wallClockMs 좌표에 붙일 시각(벽시계 ms) — UWB 쪽과 같은 시계다.
 * @param computeDispatcher 전파지도·계산기를 차리는 무거운 일을 돌릴 곳. 운영은 메인 밖(Dispatchers.Default),
 *   테스트는 [dispatcher] 그대로(가상 시계).
 */
internal class BleFloorProvider(
    private val anchors: () -> List<BleAnchorFloor>,
    private val scanner: BleScanner,
    dispatcher: CoroutineDispatcher,
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val radioMap: (suspend (buildingId: String, floorId: String) -> ResRadioMap?)? = null,
    private val motion: (() -> MotionSource)? = null,
    private val wallClockMs: () -> Long = { System.currentTimeMillis() },
    private val computeDispatcher: CoroutineDispatcher = dispatcher,
) : PositioningProvider {

    override var delegate: PositioningProviderDelegate? = null

    /** 진행 로그가 나갈 곳 — SDK 가 표준 디버그 훅에 잇는다. */
    var logSink: ((LogLevel, String) -> Unit)? = null

    /** 스캔 중인가. */
    var isRunning: Boolean = false
        private set

    /** 지금 잡은 층. 못 잡았으면 null. */
    var detectedFloor: BleAnchorFloor? = null
        private set

    override var isPaused: Boolean = false
        private set

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var loop: Job? = null
    private var floors: List<BleAnchorFloor> = emptyList()
    private var matcher: BleAnchorMatcher? = null
    private var detector: BleFloorDetector? = null

    /** 층을 찾기 시작한(또는 잃은) 시각 — 미탐지 알림(E3007)의 기준. */
    private var searchingSinceMs = 0L
    private var warnedNotDetected = false

    /** 이번 스캔에서 한 번이라도 들린 등록 기기(층 번호·기기 번호). */
    private val heard = HashSet<Long>()

    /** 좌표를 계산하는 중인가. */
    val isPositioning: Boolean get() = tracker != null

    /** 받아 둔 전파지도(건물/층) — 층을 잃었다 다시 잡아도 또 받지 않는다. 좌표를 못 내는 층은 null 로 적어 둔다. */
    private val maps = HashMap<String, BleRadioMap?>()
    private var mapJob: Job? = null
    private var tickJob: Job? = null
    private var tracker: BlePositionTracker? = null
    private var trackerMap: BleRadioMap? = null

    /** 좌표를 계산 중인 층의 번호([floors] 순서). 계산 중이 아니면 -1. */
    private var trackerFloor = -1

    /** 스캔을 건(다시 건) 시각 — 스캔이 조용히 멈췄는지 보는 기준. */
    private var scanStartedMs = 0L
    private val watchdog = BleScanWatchdog()

    override fun start() {
        if (isRunning) return
        val list = anchors().filter { it.buildingId.isNotBlank() && it.floorId.isNotBlank() && it.anchors.isNotEmpty() }
        if (list.isEmpty()) {
            // 등록된 기기가 없으면 층을 고를 근거가 없다 — 다시 켜 봐도 같다.
            fail(SdkErrorCode.FLOOR_NOT_DETECTED, "ble anchors=0", retryable = false)
            return
        }
        floors = list
        matcher = BleAnchorMatcher(list)
        // 층마다 마스터 기기(콘솔에서 지정, 층마다 한 대) — 들리면 그 층으로 바로 정한다.
        detector = BleFloorDetector(
            anchorCounts = IntArray(list.size) { list[it].anchors.size },
            masters = IntArray(list.size) { f -> list[f].anchors.indexOfFirst { it.isMaster } },
        )
        heard.clear()

        val failure = startScan()
        if (failure != null) {
            clear()
            // 넷 다 사람이 풀어야 한다(Bluetooth·위치 켜기 · 권한 허용 · 기기) — 다시 켜 보지 않는다.
            fail(failure, "ble scan", retryable = false)
            return
        }

        isRunning = true
        searchingSinceMs = nowMs()
        warnedNotDetected = false
        log(LogLevel.INFO, SdkLocalized.t("ble.floorSearch", list.sumOf { it.anchors.size }, list.size))
        loop = scope.launch {
            while (isActive) {
                delay(BleFloorDetector.EVALUATE_EVERY_MS)
                evaluate()
            }
        }
    }

    override fun stop() {
        if (!isRunning) return
        isRunning = false
        scanner.stop()
        clear()
        loseFloor()
    }

    // 일시정지는 좌표를 내보내는 것만 멈춘다 — 스캔과 계산은 계속 돈다(층과 자리를 잃지 않게).
    override fun pause() {
        isPaused = true
    }

    override fun resume() {
        isPaused = false
    }

    private fun onAdvert(adv: BleAdvert) {
        if (!isRunning || adv.rssi == RSSI_UNKNOWN) return
        val hits = matcher?.match(adv) ?: return
        if (hits.isEmpty()) return
        val now = nowMs()
        for (hit in hits) {
            detector?.onHit(hit.floor, hit.anchor, adv.rssi, now)
            heard.add(hit.floor.toLong() shl 32 or hit.anchor.toLong())
            if (hit.floor == trackerFloor) {
                val floor = floors[hit.floor]
                val anchor = floor.anchors[hit.anchor]
                try {
                    trackerMap?.let { tracker?.onPacket(it.anchorIndex(anchor.id), adv.atMs, adv.rssi, now) }
                } catch (e: Exception) {
                    giveUpPositioning(floor, "calc ${e.javaClass.simpleName}")
                }
            }
        }
    }

    private fun evaluate() {
        val d = detector ?: return
        val now = nowMs()
        val floorIndex = d.evaluate(now)
        val floor = floors.getOrNull(floorIndex)
        if (floor !== detectedFloor) {
            detectedFloor = floor
            endPositioning() // 층이 바뀌었거나 잃었다 — 앞 층의 계산은 끝낸다
            if (floor != null) {
                log(LogLevel.INFO, SdkLocalized.t("ble.floorDetected", floor.floorId) + if (d.byMaster) " (master)" else "")
                delegate?.onFloorDetected(this, floor.floorId)
                beginPositioning(floor, floorIndex)
            } else {
                // 잡았던 층의 기기가 더 안 들린다 — 다시 찾는다. 미탐지 알림도 여기서부터 다시 잰다.
                searchingSinceMs = now
                warnedNotDetected = false
                log(LogLevel.WARN, SdkLocalized.t("ble.floorLost"))
                delegate?.onFloorDetected(this, null)
            }
        }
        if (floor == null && !warnedNotDetected && now - searchingSinceMs >= FLOOR_DETECT_DELAY_MS) {
            // 한 번만 알린다 — 같은 줄이 로그를 덮지 않게.
            warnedNotDetected = true
            delegate?.onReport(
                this,
                SdkErrorCode.FLOOR_NOT_DETECTED,
                "ble anchors=${floors.sumOf { it.anchors.size }} heard=${heard.size} after=${FLOOR_DETECT_DELAY_MS / 1000}s",
            )
        }
    }

    /** 스캔이 도중에 죽었다 — 정리하고 코어에 알린다(코어가 잠시 뒤 다시 켜 본다). */
    private fun onScanFailed(errorCode: Int) {
        if (!isRunning) return
        isRunning = false
        clear()
        loseFloor()
        delegate?.onStoppedUnexpectedly(this, retryable = true, context = "ble scan failed code=$errorCode")
    }

    // MARK: - 좌표

    /**
     * 이 층의 전파지도를 (없으면 받아서) 좌표 계산을 켠다. 좌표를 낼 수 없는 층이면 아무 일도 하지 않는다.
     *
     * ⚠️ 지도를 계산 모양으로 바꾸는 일([BleRadioMap.from])과 계산기를 차리는 일([BlePositionTracker] — 칸 그래프)은
     *    칸 수에 따라 오래 걸린다. 예전엔 메인(앱 화면 스레드)에서 해서 2,000칸 층에서 13초 동안 앱이 멈췄다(앱 응답 없음).
     *    그래서 [computeDispatcher] 에서 하고, 끝난 뒤 메인에서 아직 그 층인지 보고 켠다.
     */
    private fun beginPositioning(floor: BleAnchorFloor, floorIndex: Int) {
        val fetch = radioMap ?: return
        val makeMotion = motion ?: return
        val key = floor.buildingId + "/" + floor.floorId
        // null 로 적어 둔 층 = 좌표를 낼 수 없다(다시 켜기 전까지 다시 걸지 않는다).
        if (maps.containsKey(key) && maps[key] == null) return
        mapJob = scope.launch {
            val map = maps[key] ?: loadMap(fetch, floor, key) ?: return@launch
            val t = try {
                val source = makeMotion()
                withContext(computeDispatcher) { BlePositionTracker(map, source) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                giveUpPositioning(floor, "start ${e.javaClass.simpleName}")
                return@launch
            }
            if (!isRunning || detectedFloor !== floor) return@launch
            startTracker(floor, floorIndex, map, t)
        }
    }

    /** 전파지도를 받아 계산 모양으로 바꾼다. 못 쓰는 층이면 그 사실을 남기고 null. 통신·서버 문제면 층을 잡고 있는 동안 다시 받는다. */
    private suspend fun loadMap(
        fetch: suspend (buildingId: String, floorId: String) -> ResRadioMap?,
        floor: BleAnchorFloor,
        key: String,
    ): BleRadioMap? {
        var announcedRetry = false
        while (currentCoroutineContext().isActive) {
            // null = 잠깐의 통신·서버 문제 — 층을 잡고 있는 동안 다시 받아 본다.
            val outcome: BleRadioMap.Outcome? = try {
                val res = fetch(floor.buildingId, floor.floorId)
                if (res == null) {
                    BleRadioMap.Outcome.Unusable("no session")
                } else {
                    withContext(computeDispatcher) { BleRadioMap.from(res, floor.anchors) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiError.Network) {
                null
            } catch (e: ApiError.Server) {
                null
            } catch (e: Exception) {
                // 옛 서버(404)·권한 밖의 층·읽을 수 없는 응답 — 다시 받아도 같다. 사유는 종류 이름만 남긴다.
                BleRadioMap.Outcome.Unusable(e.javaClass.simpleName)
            }
            if (!isRunning || detectedFloor !== floor) return null
            when (outcome) {
                null -> {
                    if (!announcedRetry) {
                        announcedRetry = true
                        log(LogLevel.WARN, SdkLocalized.t("ble.mapFetchRetry", floor.floorId))
                    }
                    delay(MAP_RETRY_MS)
                }
                is BleRadioMap.Outcome.Unusable -> {
                    // 다시 받아도 같다 — 이 층은 층만 알린다. 다시 켜기 전까지 한 번만 남긴다(maps 에 null 로 적어 둔다).
                    maps[key] = null
                    log(LogLevel.WARN, SdkLocalized.t("ble.mapUnavailable", floor.floorId, outcome.reason))
                    delegate?.onReport(this, SdkErrorCode.RADIO_MAP_UNAVAILABLE, "floor=${floor.floorId} reason=${outcome.reason}")
                    return null
                }
                is BleRadioMap.Outcome.Ready -> {
                    maps[key] = outcome.map
                    return outcome.map
                }
            }
        }
        return null
    }

    /** 차려 둔 계산기를 켠다(센서 등록 — 메인). 켜다 실패하면 이 층은 층만 알린다. */
    private fun startTracker(floor: BleAnchorFloor, floorIndex: Int, map: BleRadioMap, t: BlePositionTracker) {
        try {
            t.start()
        } catch (e: Exception) {
            // 센서를 켜다 실패했다 — 켜다 만 것을 끄고 이 층은 층만 알린다.
            try {
                t.stop()
            } catch (ignored: Exception) {
            }
            giveUpPositioning(floor, "start ${e.javaClass.simpleName}")
            return
        }
        tracker = t
        trackerMap = map
        trackerFloor = floorIndex
        watchdog.reset()
        log(LogLevel.INFO, SdkLocalized.t("ble.positionStart", floor.floorId, map.index.cellCount, map.deviceCount))
        tickJob = scope.launch {
            while (isActive) {
                delay(BlePositionTracker.TICK_MS)
                tick(floor)
            }
        }
    }

    private fun tick(floor: BleAnchorFloor) {
        val t = tracker ?: return
        val now = nowMs()
        val fix = try {
            t.tick(now)
        } catch (e: Exception) {
            giveUpPositioning(floor, "calc ${e.javaClass.simpleName}")
            return
        }
        if (fix != null) {
            // 숫자가 아닌 좌표는 앱·서버로 내보내지 않는다. 한 번 깨진 계산은 저절로 돌아오지 않는다.
            if (!fix.x.isFinite() || !fix.y.isFinite()) {
                giveUpPositioning(floor, "calc non-finite")
                return
            }
            // 높이는 재지 않는다 — 0 으로 둔다.
            if (!isPaused) delegate?.onPosition(this, Coordinates(fix.x, fix.y, 0.0), floor.floorId, wallClockMs())
        }
        // 스캔은 오래 켜 두면 OS 가 조용히 멈추는 기기가 있다 — 한동안 안 들리거나 오래 돌았으면 다시 건다.
        if (watchdog.shouldRestart(now, t.lastPacketMs, scanStartedMs) || watchdog.shouldRefresh(now, scanStartedMs)) {
            restartScan()
        }
    }

    private fun endPositioning() {
        mapJob?.cancel()
        mapJob = null
        tickJob?.cancel()
        tickJob = null
        val t = tracker
        tracker = null
        trackerMap = null
        trackerFloor = -1
        // 움직임 입력(센서)을 끄다 실패해도 앱으로 번지지 않게 한다 — 계산은 이미 내려놓았다.
        try {
            t?.stop()
        } catch (e: Exception) {
        }
    }

    /**
     * 좌표 계산이 예외로 멈췄거나 쓸 수 없는 값을 냈다 — 앱을 죽이지 않고 이 층의 좌표만 끈다. 층은 계속 알린다.
     * 다시 켜기 전까지 이 층에서 계산을 다시 걸지 않는다(같은 지도면 같은 자리에서 또 멈춘다).
     */
    private fun giveUpPositioning(floor: BleAnchorFloor, reason: String) {
        endPositioning()
        maps[floor.buildingId + "/" + floor.floorId] = null
        log(LogLevel.WARN, SdkLocalized.t("ble.mapUnavailable", floor.floorId, reason))
        delegate?.onReport(this, SdkErrorCode.RADIO_MAP_UNAVAILABLE, "floor=${floor.floorId} reason=$reason")
    }

    // MARK: - 스캔

    /** 스캔을 건다. 못 걸었으면 그 사유(코드), 걸렸으면 null. */
    private fun startScan(): SdkErrorCode? {
        val failure = when (scanner.start(::onAdvert, ::onScanFailed)) {
            BleScanner.Start.OK -> null
            BleScanner.Start.BLUETOOTH_OFF -> SdkErrorCode.BLUETOOTH_OFF
            BleScanner.Start.PERMISSION_DENIED -> SdkErrorCode.PERMISSION_DENIED
            BleScanner.Start.UNSUPPORTED -> SdkErrorCode.DEVICE_NOT_SUPPORTED
            BleScanner.Start.LOCATION_OFF -> SdkErrorCode.LOCATION_OFF
        }
        scanStartedMs = nowMs()
        return failure
    }

    private fun restartScan() {
        scanner.stop()
        val failure = startScan() ?: return
        // 그 사이 Bluetooth·위치가 꺼졌거나 권한이 회수됐다 — 처음 켤 때 못 건 것과 같이 다룬다.
        isRunning = false
        clear()
        loseFloor()
        fail(failure, "ble scan restart", retryable = false)
    }

    private fun clear() {
        loop?.cancel()
        loop = null
        matcher = null
        detector = null
        endPositioning()
        maps.clear()
    }

    private fun loseFloor() {
        if (detectedFloor == null) return
        detectedFloor = null
        delegate?.onFloorDetected(this, null)
    }

    private fun fail(code: SdkErrorCode, context: String, retryable: Boolean) {
        delegate?.onReport(this, code, context)
        delegate?.onStoppedUnexpectedly(this, retryable, context)
    }

    private fun log(level: LogLevel, line: String) {
        logSink?.invoke(level, line)
    }

    internal companion object {
        /** 스캔을 켰는데 이만큼 지나도록 층이 안 잡히면 E3007 을 남긴다(UWB 쪽과 같은 20초). */
        const val FLOOR_DETECT_DELAY_MS: Long = 20_000L

        /** 스캔이 세기를 모를 때 주는 값. */
        private const val RSSI_UNKNOWN = 127

        /** 전파지도를 못 받았을 때(통신·서버 문제) 다시 받아 보기까지. */
        const val MAP_RETRY_MS: Long = 10_000L
    }
}
