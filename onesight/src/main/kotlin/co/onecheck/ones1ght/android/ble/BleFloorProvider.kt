package co.onecheck.ones1ght.android.ble

//
//  BleFloorProvider.kt
//  UWB 를 쓸 수 없는 기기에서 BLE 로 「지금 어느 층인가」를 찾고, 그 층에 전파지도가 있으면 좌표도 낸다.
//
//  · 재료는 콘솔에 등록된 고정 BLE 기기 목록이다(SessionCoordinator.bleAnchorFloors — 초기화·begin 때 받고, 콘솔에서 바뀌면
//    다시 받는다). MAC 으로만 맞춘다 — MAC 을 읽을 수 없는 등록 기기는 맞추지 않는다([BleAnchorMatcher]).
//    디바이스 이름은 같은데 어느 등록 MAC 으로도 안 맞는 주소로 들리면 맞추지 않고 기기마다 한 번 알린다(E3011 · reason=mac_mismatch).
//  · 콘솔에서 기기·마스터·전파지도를 바꾸면 앱을 다시 켜지 않아도 반영한다 — 코디네이터가 `ble.changed`·재동기화 때
//    [reloadAnchors] 를 부른다. 스캔은 끊지 않고 가림·층 고름만 새로 만들며, 좌표 계산은 필요할 때만 다시 차린다.
//  · 층: 스캔([BleScanner]) → 등록 기기인지 가림([BleAnchorMatcher]) → 층 고름([BleFloorDetector] — 층마다 지정한
//    마스터 기기가 들리면 그 층) →
//    `onFloorDetected` 로 층 ID 를 올린다. UWB 엔진이 층을 올리는 것과 같은 길이라 앱에는 같은 콜백으로 보인다.
//  · 좌표: 층을 잡으면 그 층의 전파지도를 한 번 받아([BleRadioMap]) 계산을 돌리고([BlePositionTracker]),
//    `onPosition` 으로 도면 좌표를 올린다 — 이것도 UWB 엔진이 좌표를 올리는 것과 같은 길이다. 전파지도가 없거나
//    쓸 수 없는 층에서는 층만 알리고 그 사실을 한 번 남긴다(E3010). 층을 잃으면 계산도 멈춘다.
//  · 좌표 계산이 예외로 멈추거나 숫자가 아닌 값을 내도 앱으로 번지지 않는다 — 그 층의 좌표만 끄고(E3010) 층은 계속 알린다.
//  · **어떤 예외도 앱으로 내보내지 않는다**(SDK 는 남의 앱 안에서 돈다 — 기능이 멈추는 것은 괜찮아도 앱이 죽으면 안 된다).
//    밖에서 들어오는 길(시작·멈춤·스캔 콜백·판정·계산 고리·전파지도 준비·콘솔 변경 반영)과 앱 쪽으로 나가는 길(delegate·로그)을
//    모두 [guard] 로 감싸 그 일만 건너뛰고 자리마다 한 번 남긴다. 그래도 새는 코루틴 예외는 [scope] 의 처리기가 받는다.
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
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Collections

/** 등록 목록을 다시 읽을 때 받아 둔 전파지도를 어떻게 할지. iOS `BleRadioMapReload` 와 같다. */
internal enum class BleRadioMapReload {
    /** 기기가 바뀐 층의 것만 버린다. */
    KEEP,

    /**
     * 모두 버린다(쓸 수 없다고 적어 둔 층도) — 다음에 그 층을 잡을 때 다시 받는다. 지금 도는 좌표 계산은 그대로 둔다.
     * 재동기화(재연결·놓친 이벤트) 때 쓴다: 바뀌었는지 모르는데 재연결마다 계산을 다시 차리면 좌표가 끊긴다.
     */
    FORGET,

    /**
     * 모두 버리고, 잡은 층은 지금 다시 받아 좌표 계산을 새로 시작한다 — `ble.changed` 때 쓴다(무언가 바뀌었다).
     * 이벤트는 테넌트 전체로 오고 어느 층인지 싣지 않는다 — 층을 가리지 않는다.
     */
    REFETCH,
}

/**
 * 콘솔에서 바뀐 BLE 등록 기기·전파지도를 스캔을 끊지 않고 반영하는 provider — 코디네이터가 `ble.changed`·재동기화 때 부른다.
 * [BleFloorProvider] 만 따른다. iOS `BleAnchorsReloadable` 과 같다.
 */
internal interface BleAnchorsReloadable {
    /** 등록 목록을 다시 읽어 반영하고, 받아 둔 전파지도는 [radioMaps] 대로 한다. 돌고 있지 않으면 아무 일도 하지 않는다. */
    fun reloadAnchors(radioMaps: BleRadioMapReload)
}

/**
 * @param anchors 지금 세션이 받아 둔 등록 목록 — 시작할 때와 [reloadAnchors] 때마다 묻는다(키를 바꾸면 세션이 새로 만들어진다).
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
) : PositioningProvider, BleAnchorsReloadable {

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

    /** 예상 못 한 예외를 남긴 자리 — 자리마다 한 번만 남긴다([unexpected]). */
    private val unexpectedAt: MutableSet<String> = Collections.synchronizedSet(HashSet())

    // 처리기 = 마지막 그물: 여기 코루틴에서 잡히지 않은 예외(전파지도 준비 중 Error 포함)가 앱의 스레드로 나가 앱을 죽이지 않게.
    private val scope = CoroutineScope(SupervisorJob() + dispatcher + CoroutineExceptionHandler { _, e -> unexpected("job", e) })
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

    /** 좌표 계산기가 등록 기기 신호를 마지막으로 받은 시각([nowMs] 시계). 계산 중이 아니면 null — 진단·테스트용. */
    val trackerLastPacketMs: Long? get() = tracker?.lastPacketMs

    /**
     * 받아 둔 전파지도(건물/층) — 층을 잃었다 다시 잡아도, 멈췄다 다시 켜도(앱이 배경에 다녀옴) 또 받지 않는다. 좌표를 못 내는
     * 층은 null 로 적어 둔다. 버리는 때는 [reloadAnchors] 의 FORGET·REFETCH 와 등록 목록이 바뀐 층(그 층 기기가 바뀌었다)뿐이다.
     */
    private val maps = HashMap<String, BleRadioMap?>()
    private var mapJob: Job? = null
    private var tickJob: Job? = null
    private var tracker: BlePositionTracker? = null
    private var trackerMap: BleRadioMap? = null

    /** 좌표를 계산 중인 층의 번호([floors] 순서). 계산 중이 아니면 -1. */
    private var trackerFloor = -1

    /** 스캔을 건(다시 건) 시각 — 스캔이 조용히 멈췄는지 보는 기준. */
    private var scanStartedMs = 0L

    /**
     * 등록 기기로 맞은 광고를 마지막으로 받은 시각([onAdvert]) — 스캔이 조용히 멈췄는지 보는 기준([checkScan]). MAC 으로 맞은
     * 광고와, 디바이스 이름이 맞아 E3011 로 버린 광고 둘 다 센다(스캔은 살아 있다). 좌표 계산기가 아니라 여기서 잰다:
     * 전파지도가 없는 층(층만 알림)·지도를 받는 중에도 스캔은 멈출 수 있다.
     */
    private var lastAnchorAdvertMs = Long.MIN_VALUE
    private val watchdog = BleScanWatchdog()

    /** 마지막으로 남긴 「MAC 없는 등록 기기」 수 — 같은 수를 되풀이해 남기지 않는다. */
    private var warnedWithoutMac = 0

    /** 이번 시작에서 「이름은 같은데 MAC 이 다르다」(E3011)를 이미 알린 등록 기기(ID) — 기기마다 한 번만 알린다. */
    private val macMismatchReported = HashSet<Long>()

    override fun start() {
        if (isRunning) return
        try {
            startScanning()
        } catch (e: Exception) {
            // 예상 못 한 예외 — 켜다 만 것을 내려놓고 멈춘 것으로 알린다(다시 켜 봐도 같을 수 있어 재시도하지 않는다).
            unexpected("start", e)
            isRunning = false
            guard("start") { scanner.stop() }
            clear()
            fail(SdkErrorCode.FLOOR_NOT_DETECTED, "ble start error=${e.javaClass.simpleName}", retryable = false)
        }
    }

    private fun startScanning() {
        val (list, withoutMac) = usable(anchors())
        if (list.isEmpty()) {
            // 등록된 기기가 없으면 층을 고를 근거가 없다 — 다시 켜 봐도 같다.
            fail(SdkErrorCode.FLOOR_NOT_DETECTED, "ble anchors=0", retryable = false)
            return
        }
        // 받아 둔 전파지도는 멈췄다 켜도 쓴다 — 등록 기기가 그대로인 층의 것만(지도는 그 층의 등록 기기로 차린 것이다).
        keepMapsOfUnchangedFloors(floors, list)
        floors = list
        matcher = BleAnchorMatcher(list)
        detector = makeDetector(list)
        heard.clear()
        macMismatchReported.clear()
        warnedWithoutMac = 0
        warnWithoutMac(withoutMac)
        lastAnchorAdvertMs = Long.MIN_VALUE
        watchdog.reset()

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
                guard("evaluate") { evaluate() }
            }
        }
    }

    /**
     * 멈춘다(앱의 end()·배경으로 내려감). 받아 둔 전파지도는 둔다 — 다시 켜면 지도를 다시 받거나 다시 정리하지 않는다(계산기만 새로).
     * 잡았던 층은 잃었다고 알린다 — 내장 UWB provider 가 멈출 때(엔진 정지 뒤 finishStopped → onFloorDetected(null))와 같다.
     */
    /**
     * 받아 둔 전파지도를 모두 버린다 — 앱이 [co.onecheck.ones1ght.android.FloorSession.begin] 으로 직접 켤 때만 부른다(멈춰 있을 때만).
     * 측위를 끈 동안 온 `ble.changed` 는 코디네이터가 버리므로, 그 사이 콘솔에서 전파지도만 바꿨으면(맞춤 위치·정북) 들고 있던
     * 지도가 옛것이다. 앱이 배경에 다녀오는 멈춤·켜기는 이걸 부르지 않아 지도를 다시 받지 않는다.
     */
    fun forgetRadioMaps() = guard("forgetMaps") {
        if (!isRunning) maps.clear()
    }

    override fun stop() {
        if (!isRunning) return
        isRunning = false
        guard("stop") { scanner.stop() }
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

    /** 스캔 콜백 — 들어온 광고로 무엇이 깨져도 앱으로 내보내지 않는다(그 광고만 건너뛴다). */
    private fun onAdvert(adv: BleAdvert) = guard("advert") { handleAdvert(adv) }

    private fun handleAdvert(adv: BleAdvert) {
        if (!isRunning) return
        val m = matcher ?: return
        val hits = m.match(adv)
        val misses = if (adv.name != null) m.nameMismatches(adv, hits) else emptyList()
        for (miss in misses) reportMacMismatch(miss, adv)
        if (hits.isEmpty() && misses.isEmpty()) return
        val now = nowMs()
        // 스캔이 살아 있다 — 등록 기기로 맞은 광고면(MAC 으로 맞음, 또는 이름이 맞아 버린 광고도) 세기를 몰라도 센다.
        lastAnchorAdvertMs = now
        if (hits.isEmpty() || adv.rssi == RSSI_UNKNOWN) return
        for (hit in hits) {
            detector?.onHit(hit.floor, hit.anchor, adv.rssi, now)
            heard.add(hit.floor.toLong() shl 32 or hit.anchor.toLong())
            if (hit.floor == trackerFloor) {
                val floor = floors.getOrNull(hit.floor) ?: continue
                val anchor = floor.anchors.getOrNull(hit.anchor) ?: continue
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
        // ⚠️ 같은 층인지는 값으로 본다(iOS 구조체 비교와 같다) — 목록을 다시 읽으면(reloadAnchors) 층 객체가 새로 생긴다.
        if (floor != detectedFloor) {
            detectedFloor = floor
            endPositioning() // 층이 바뀌었거나 잃었다 — 앞 층의 계산은 끝낸다
            if (floor != null) {
                log(LogLevel.INFO, SdkLocalized.t("ble.floorDetected", floor.floorId) + if (d.byMaster) " (master)" else "")
                emitFloor(floor.floorId)
                beginPositioning(floor)
            } else {
                // 잡았던 층의 기기가 더 안 들린다 — 다시 찾는다.
                announceFloorLost(now)
            }
        }
        if (floor == null && !warnedNotDetected && now - searchingSinceMs >= FLOOR_DETECT_DELAY_MS) {
            // 한 번만 알린다 — 같은 줄이 로그를 덮지 않게.
            warnedNotDetected = true
            report(
                SdkErrorCode.FLOOR_NOT_DETECTED,
                "ble anchors=${floors.sumOf { it.anchors.size }} heard=${heard.size} after=${FLOOR_DETECT_DELAY_MS / 1000}s",
            )
        }
        if (isRunning) checkScan(now)
    }

    /**
     * 스캔은 오래 켜 두면 OS 가 조용히 멈추는 기기가 있다 — 등록 기기가 한동안 안 들리거나 오래 돌았으면 다시 건다.
     * 층 판정 고리([evaluate], 0.5초)에서 본다: 예전엔 좌표 계산 고리([tick])에만 있어 전파지도가 없는 층(층만 알림)·
     * 지도를 받는 중·층을 못 잡은 동안엔 스캔이 멈춰도 다시 걸지 않았다(리뷰 ②).
     */
    private fun checkScan(now: Long) {
        if (watchdog.shouldRestart(now, lastAnchorAdvertMs, scanStartedMs) || watchdog.shouldRefresh(now, scanStartedMs)) {
            restartScan()
        }
    }

    /** 잡았던 층을 잃었다고 알리고 다시 찾는다. 미탐지 알림도 여기서부터 다시 잰다. (층과 계산은 부르는 쪽이 이미 내려놓았다.) */
    private fun announceFloorLost(now: Long) {
        searchingSinceMs = now
        warnedNotDetected = false
        log(LogLevel.WARN, SdkLocalized.t("ble.floorLost"))
        emitFloor(null)
    }

    /**
     * 디바이스 이름은 등록 기기와 같은데 어느 등록 기기와도 MAC 으로 안 맞는 광고를 들었다 — 맞추지 않고, 기기마다 한 번 알린다(E3011).
     * 기기 MAC 이 바뀌었거나(재부팅 등) 누가 흉내 내는 것이다. 관리자가 콘솔 로그에서 보고 MAC 을 고치거나 현장을 본다.
     */
    private fun reportMacMismatch(hit: BleAnchorMatcher.Hit, adv: BleAdvert) {
        val anchor = floors.getOrNull(hit.floor)?.anchors?.getOrNull(hit.anchor) ?: return
        if (!macMismatchReported.add(anchor.id)) return
        val heardAt = adv.address ?: "?"
        log(LogLevel.WARN, SdkLocalized.t("ble.macMismatch", anchor.name, heardAt))
        report(SdkErrorCode.BLE_DEVICE_UNVERIFIED, "name=${anchor.name} reason=mac_mismatch heard=$heardAt")
    }

    /** 스캔이 도중에 죽었다 — 정리하고 코어에 알린다(코어가 잠시 뒤 다시 켜 본다). */
    private fun onScanFailed(errorCode: Int) {
        if (!isRunning) return
        isRunning = false
        clear()
        loseFloor()
        guard("delegate") { delegate?.onStoppedUnexpectedly(this, retryable = true, context = "ble scan failed code=$errorCode") }
    }

    // MARK: - 좌표

    /**
     * 이 층의 전파지도를 (없으면 받아서) 좌표 계산을 켠다. 좌표를 낼 수 없는 층이면 아무 일도 하지 않는다.
     *
     * ⚠️ 지도를 계산 모양으로 바꾸는 일([BleRadioMap.from])과 계산기를 차리는 일([BlePositionTracker] — 칸 그래프)은
     *    칸 수에 따라 오래 걸린다. 예전엔 메인(앱 화면 스레드)에서 해서 2,000칸 층에서 13초 동안 앱이 멈췄다(앱 응답 없음).
     *    그래서 [computeDispatcher] 에서 하고, 끝난 뒤 메인에서 아직 그 층인지 보고 켠다.
     */
    private fun beginPositioning(floor: BleAnchorFloor) {
        val fetch = radioMap ?: return
        val makeMotion = motion ?: return
        val key = key(floor)
        // null 로 적어 둔 층 = 좌표를 낼 수 없다(콘솔에서 바뀌어 지도를 버리기 전까지 다시 걸지 않는다 — [maps]).
        if (maps.containsKey(key) && maps[key] == null) return
        mapJob = scope.launch { guard("map") { prepareTracker(floor, fetch, makeMotion, key) } }
    }

    /** [beginPositioning] 의 본체 — 지도를 (없으면 받아서) 계산기를 차리고 켠다. */
    private suspend fun prepareTracker(
        floor: BleAnchorFloor,
        fetch: suspend (buildingId: String, floorId: String) -> ResRadioMap?,
        makeMotion: () -> MotionSource,
        key: String,
    ) {
        val map = maps[key] ?: loadMap(fetch, floor, key) ?: return
        val t = try {
            val source = makeMotion()
            withContext(computeDispatcher) { BlePositionTracker(map, source) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            giveUpPositioning(floor, "start ${e.javaClass.simpleName}")
            return
        }
        if (!isRunning || detectedFloor != floor) return
        startTracker(floor, map, t)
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
            if (!isRunning || detectedFloor != floor) return null
            when (outcome) {
                null -> {
                    if (!announcedRetry) {
                        announcedRetry = true
                        log(LogLevel.WARN, SdkLocalized.t("ble.mapFetchRetry", floor.floorId))
                    }
                    delay(MAP_RETRY_MS)
                }
                is BleRadioMap.Outcome.Unusable -> {
                    // 다시 받아도 같다 — 이 층은 층만 알린다. 지도를 버리기 전까지 한 번만 남긴다(maps 에 null 로 적어 둔다).
                    maps[key] = null
                    log(LogLevel.WARN, SdkLocalized.t("ble.mapUnavailable", floor.floorId, outcome.reason))
                    report(SdkErrorCode.RADIO_MAP_UNAVAILABLE, "floor=${floor.floorId} reason=${outcome.reason}")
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

    /**
     * 차려 둔 계산기를 켠다(센서 등록 — 메인). 켜다 실패하면 이 층은 층만 알린다.
     * 층 번호는 켜는 이때 찾는다 — 전파지도를 받는 사이 등록 목록이 바뀌어([reloadAnchors]) 번호가 밀렸을 수 있다.
     */
    private fun startTracker(floor: BleAnchorFloor, map: BleRadioMap, t: BlePositionTracker) {
        val floorIndex = floors.indexOf(floor)
        if (floorIndex < 0) return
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
        log(LogLevel.INFO, SdkLocalized.t("ble.positionStart", floor.floorId, map.index.cellCount, map.deviceCount))
        tickJob = scope.launch {
            while (isActive) {
                delay(BlePositionTracker.TICK_MS)
                guard("tick") { tick(floor) }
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
            if (!isPaused) guard("delegate") { delegate?.onPosition(this, Coordinates(fix.x, fix.y, 0.0), floor.floorId, wallClockMs()) }
        }
        // 스캔 감시는 여기가 아니라 층 판정 고리([checkScan])에서 한다 — 두 곳에서 보면 두 번 다시 건다.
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
     * 지도를 버리기 전까지([maps]) 이 층에서 계산을 다시 걸지 않는다(같은 지도면 같은 자리에서 또 멈춘다).
     */
    private fun giveUpPositioning(floor: BleAnchorFloor, reason: String) {
        endPositioning()
        maps[key(floor)] = null
        log(LogLevel.WARN, SdkLocalized.t("ble.mapUnavailable", floor.floorId, reason))
        report(SdkErrorCode.RADIO_MAP_UNAVAILABLE, "floor=${floor.floorId} reason=$reason")
    }

    // MARK: - 콘솔 변경 반영 (BleAnchorsReloadable)

    /**
     * 콘솔에서 등록 기기(추가·수정·삭제·마스터)나 전파지도가 바뀌었다 — **스캔을 끊지 않고** 반영한다.
     *
     * - 등록 목록을 [anchors] 에서 다시 읽어 가림·층 고름을 새로 만든다. 남은 기기의 최근 세기와 층 판정은 이어 간다
     *   ([BleFloorDetector.carryOver]) — 바뀐 마스터는 다음 판정부터 쓴다.
     * - 잡은 층이 목록에서 사라졌으면 층을 잃은 것으로 알린다(`onFloorDetected(null)`). 층은 남았는데 그 층의 기기가
     *   바뀌었으면 층은 그대로 두고 좌표 계산만 새로 차린다(전파지도도 다시 받는다 — 옛 기기로 만든 지도라서).
     * - 받아 둔 전파지도는 [radioMaps] 대로 한다([BleRadioMapReload]). 버릴 때는 쓸 수 없다고 적어 둔 층도 버린다(새로 올렸을
     *   수 있다). [BleRadioMapReload.REFETCH] 면 잡은 층의 좌표 계산을 끝내고 전파지도를 다시 받아 새로 시작한다.
     * - 목록이 비었으면 처음 켤 때 기기가 없는 것과 같이 멈춘다(`ble anchors=0`).
     */
    override fun reloadAnchors(radioMaps: BleRadioMapReload) = guard("reload") { reload(radioMaps) }

    private fun reload(radioMaps: BleRadioMapReload) {
        if (!isRunning) return
        val (list, withoutMac) = usable(anchors())
        if (list.isEmpty()) {
            isRunning = false
            guard("stop") { scanner.stop() }
            clear()
            maps.clear() // 등록 기기가 다 지워졌다 — 받아 둔 지도는 쓸 데가 없다
            loseFloor()
            fail(SdkErrorCode.FLOOR_NOT_DETECTED, "ble anchors=0", retryable = false)
            return
        }
        warnWithoutMac(withoutMac)
        var restart = false
        if (list != floors) restart = replaceFloors(list)
        if (radioMaps != BleRadioMapReload.KEEP) maps.clear()
        if (radioMaps == BleRadioMapReload.REFETCH) restart = true
        val floor = detectedFloor
        if (restart && floor != null) {
            endPositioning()
            beginPositioning(floor)
        }
    }

    /** [reloadAnchors] 의 기본(전파지도는 기기가 바뀐 층의 것만 버린다). */
    fun reloadAnchors() = reloadAnchors(BleRadioMapReload.KEEP)

    /** 새 등록 목록으로 갈아 끼운다. 돌려주는 값 = 잡은 층의 좌표 계산을 새로 차려야 하는가(그 층의 기기가 바뀌었다). */
    private fun replaceFloors(list: List<BleAnchorFloor>): Boolean {
        val old = floors
        // 옛 층 번호(같은 건물·층 ID) · 옛 기기 번호(같은 ID·MAC·디바이스 이름 — 같은 신호원)를 새 번호마다 찾는다.
        val oldIndexByKey = HashMap<String, Int>()
        old.forEachIndexed { i, f -> oldIndexByKey.putIfAbsent(key(f), i) }
        val floorOf = IntArray(list.size) { BleFloorDetector.NONE }
        val anchorOf = Array(list.size) { nf ->
            val floor = list[nf]
            val of = oldIndexByKey[key(floor)] ?: return@Array IntArray(floor.anchors.size) { BleFloorDetector.NONE }
            floorOf[nf] = of
            val oldAnchors = old[of].anchors
            IntArray(floor.anchors.size) { na ->
                val a = floor.anchors[na]
                oldAnchors.indexOfFirst { it.id == a.id && it.mac == a.mac && it.name == a.name }
            }
        }
        val fresh = makeDetector(list)
        detector?.let { fresh.carryOver(it, floorOf, anchorOf) }
        val nextHeard = HashSet<Long>()
        for (nf in anchorOf.indices) {
            val of = floorOf[nf]
            if (of < 0) continue
            anchorOf[nf].forEachIndexed { na, oa ->
                if (oa >= 0 && heard.contains(of.toLong() shl 32 or oa.toLong())) nextHeard.add(nf.toLong() shl 32 or na.toLong())
            }
        }
        keepMapsOfUnchangedFloors(old, list)
        floors = list
        matcher = BleAnchorMatcher(list)
        detector = fresh
        heard.clear()
        heard.addAll(nextHeard)
        log(LogLevel.INFO, SdkLocalized.t("ble.anchorsReloaded", list.sumOf { it.anchors.size }, list.size))

        val current = detectedFloor ?: return false
        val next = list.firstOrNull { key(it) == key(current) }
        if (next == null) {
            // 잡았던 층이 목록에서 지워졌다 — 층을 잃은 것으로 알리고 다시 찾는다.
            detectedFloor = null
            endPositioning()
            announceFloorLost(nowMs())
            return false
        }
        detectedFloor = next
        if (next.anchors != current.anchors) return true
        // 그대로인 층 — 앞에 층이 끼거나 빠져 번호만 바뀌었을 수 있다.
        if (tracker != null) trackerFloor = list.indexOf(next)
        return false
    }

    /** 받아 둔 전파지도는 등록 기기가 그대로인 층([old] 와 [list] 에서 같은 층·같은 기기)의 것만 남긴다 — 지도는 그 층의 등록 기기로 차린 것이다. */
    private fun keepMapsOfUnchangedFloors(old: List<BleAnchorFloor>, list: List<BleAnchorFloor>) {
        if (maps.isEmpty()) return
        val oldByKey = HashMap<String, BleAnchorFloor>()
        for (f in old) oldByKey.putIfAbsent(key(f), f)
        val kept = HashMap<String, BleRadioMap?>()
        for (f in list) {
            val key = key(f)
            val before = oldByKey[key] ?: continue
            if (before.anchors == f.anchors && maps.containsKey(key)) kept[key] = maps[key]
        }
        maps.clear()
        maps.putAll(kept)
    }

    /** MAC 을 읽을 수 없는 등록 기기가 있으면 그 수를 한 번 남긴다(콘솔에서 MAC 을 넣어야 쓰인다). */
    private fun warnWithoutMac(count: Int) {
        if (count <= 0 || count == warnedWithoutMac) return
        warnedWithoutMac = count
        log(LogLevel.WARN, SdkLocalized.t("ble.anchorsWithoutMac", count))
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

    /** 스캔 판정·좌표 계산을 내려놓는다. 받아 둔 전파지도([maps])는 그대로 둔다 — 다시 켜면 또 쓴다. */
    private fun clear() {
        loop?.cancel()
        loop = null
        matcher = null
        detector = null
        endPositioning()
    }

    private fun loseFloor() {
        if (detectedFloor == null) return
        detectedFloor = null
        emitFloor(null)
    }

    private fun fail(code: SdkErrorCode, context: String, retryable: Boolean) {
        report(code, context)
        guard("delegate") { delegate?.onStoppedUnexpectedly(this, retryable, context) }
    }

    // MARK: - 앱으로 나가는 길 — 앱 훅이 던져도 여기서 끝난다

    private fun emitFloor(floorId: String?) = guard("delegate") { delegate?.onFloorDetected(this, floorId) }

    private fun report(code: SdkErrorCode, context: String) = guard("delegate") { delegate?.onReport(this, code, context) }

    private fun log(level: LogLevel, line: String) {
        try {
            logSink?.invoke(level, line)
        } catch (e: Exception) {
            // 로그 훅(앱 코드)이 던졌다 — 로그 한 줄만 버린다(여기서 또 남기면 같은 훅을 다시 부른다).
        }
    }

    /**
     * 예상 못 한 예외를 앱으로 내보내지 않는다 — [block] 만 건너뛰고 자리([where])마다 한 번 남긴다. 취소는 그대로 넘긴다.
     * 바깥 값(등록 목록·스캔 결과·전파지도·센서)이나 앱 훅 때문에 SDK 기능이 멈추는 것은 괜찮아도 앱이 죽으면 안 된다.
     */
    private inline fun guard(where: String, block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            unexpected(where, e)
        }
    }

    private fun unexpected(where: String, e: Throwable) {
        if (!unexpectedAt.add(where)) return
        log(LogLevel.ERROR, "ble: unexpected ${e.javaClass.simpleName} at $where — skipped")
    }

    internal companion object {
        /**
         * 쓸 수 있는 등록 목록 — 건물·층 ID 가 있고 MAC 을 읽을 수 있는 기기가 한 대라도 있는 층만 남긴다.
         * MAC 없는 기기는 층 안에 그대로 둔다(맞추지만 않는다 — 전파지도가 디바이스 이름을 쓴다). 두 번째 값 = MAC 없는 기기 수.
         * provider 가 켤 때·다시 읽을 때 쓰고, `FloorSession.begin()` 도 [hasUsableAnchors] 로 같은 거르기를 쓴다.
         */
        fun usable(raw: List<BleAnchorFloor>): Pair<List<BleAnchorFloor>, Int> {
            var withoutMac = 0
            val list = raw.filter { f ->
                if (f.buildingId.isBlank() || f.floorId.isBlank()) return@filter false
                val macs = f.anchors.count { BleAnchorMatcher.parseMac(it.mac) != null }
                withoutMac += f.anchors.size - macs
                macs > 0
            }
            return list to withoutMac
        }

        /** 이 목록으로 BLE 측위를 켤 수 있는가 — [usable] 이 남기는 층이 하나라도 있다(provider 가 켤 때 보는 것과 같다). */
        fun hasUsableAnchors(raw: List<BleAnchorFloor>): Boolean = usable(raw).first.isNotEmpty()

        /** 층마다 마스터 기기(콘솔에서 지정, 층마다 한 대) — 들리면 그 층으로 바로 정한다. */
        private fun makeDetector(list: List<BleAnchorFloor>) = BleFloorDetector(
            anchorCounts = IntArray(list.size) { list[it].anchors.size },
            masters = IntArray(list.size) { f -> list[f].anchors.indexOfFirst { it.isMaster } },
        )

        private fun key(floor: BleAnchorFloor): String = floor.buildingId + "/" + floor.floorId

        /** 스캔을 켰는데 이만큼 지나도록 층이 안 잡히면 E3007 을 남긴다(UWB 쪽과 같은 20초). */
        const val FLOOR_DETECT_DELAY_MS: Long = 20_000L

        /** 스캔이 세기를 모를 때 주는 값. */
        private const val RSSI_UNKNOWN = 127

        /** 전파지도를 못 받았을 때(통신·서버 문제) 다시 받아 보기까지. */
        const val MAP_RETRY_MS: Long = 10_000L
    }
}
