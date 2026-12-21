package co.onecheck.ones1ght.android.ble

//
//  BlePositionTracker.kt
//  한 층의 전파지도와 지금 들리는 등록 기기 세기로 좌표를 계산한다.
//
//  · 들어오는 것: 등록 기기 광고의 세기([onPacket]), 폰의 움직임([MotionSource]).
//  · 나가는 것: [tick] 한 번에 도면 좌표 하나(아직 자리를 못 잡았으면 null).
//  · 한 바퀴의 순서: 걸음 모으기 → 기기별 세기 정리 → (방향을 아직 모르면) 걸으면서 방향 찾기 →
//    칸별 확률 갱신([GridHmmEngine]) → 멈춤·흔들림 다듬기([PositionStabilizer]).
//  · 시각은 전부 단조 시계(ms)다. 스캔이 준 수신 시각도 같은 시계다.
//  · Android 클래스를 쓰지 않는다(JVM 테스트로 그대로 돈다). 한 스레드에서만 부른다.
//

import co.onecheck.ones1ght.android.ble.tracking.BleCoexGuard
import co.onecheck.ones1ght.android.ble.tracking.GridHmmEngine
import co.onecheck.ones1ght.android.ble.tracking.GridHmmSettings
import co.onecheck.ones1ght.android.ble.tracking.GyroPdrTracker
import co.onecheck.ones1ght.android.ble.tracking.HeadingAligner
import co.onecheck.ones1ght.android.ble.tracking.HeadingAutoLock
import co.onecheck.ones1ght.android.ble.tracking.MotionSource
import co.onecheck.ones1ght.android.ble.tracking.MotionState
import co.onecheck.ones1ght.android.ble.tracking.Observation
import co.onecheck.ones1ght.android.ble.tracking.PositionStabilizer
import co.onecheck.ones1ght.android.ble.tracking.RadioMapIndex
import co.onecheck.ones1ght.android.ble.tracking.RssiWindow
import kotlin.math.cos
import kotlin.math.sin

internal class BlePositionTracker(
    private val map: BleRadioMap,
    private val motion: MotionSource,
) {

    /** 도면 좌표(m). */
    class Fix(val x: Double, val y: Double)

    private val index = map.index

    private val settings = GridHmmSettings()
    private val engine = GridHmmEngine(index, settings)
    private val stabilizer = PositionStabilizer(index)
    private val autoLock = HeadingAutoLock(engine)
    private val aligner = HeadingAligner()

    /** 기기별 최근 세기. */
    private val windows = Array(index.anchorCount) { RssiWindow() }

    /** 갑자기 튀어 오른 세기를 잠깐 붙잡아 두었다가, 계속 높을 때만 창에 넣는다. */
    private val guard = BleCoexGuard(index.anchorCount, BleCoexGuard.deviceGroups(index)) { ai, t, r -> windows[ai].add(t, r) }

    private var stationarySinceMs = 0L

    /** 계산에 쓰는 기기의 광고가 마지막으로 들어온 시각. 아직 없으면 0. */
    var lastPacketMs = 0L
        private set

    fun start() {
        engine.reset()
        stabilizer.reset()
        autoLock.reset()
        aligner.reset()
        stationarySinceMs = 0L
        lastPacketMs = 0L
        motion.start(map.compassDeg, false)
    }

    fun stop() {
        motion.stop()
    }

    /**
     * @param anchorIndex [BleRadioMap.anchorIndex] 가 준 번호.
     * @param atMs 스캔이 준 수신 시각.
     * @param nowMs 지금.
     */
    fun onPacket(anchorIndex: Int, atMs: Long, rssi: Int, nowMs: Long) {
        if (rssi !in RSSI_MIN..RSSI_MAX || anchorIndex !in windows.indices) return
        lastPacketMs = nowMs
        guard.onPacket(anchorIndex, atMs, rssi)
    }

    /** [TICK_MS] 마다 부른다. */
    fun tick(nowMs: Long): Fix? {
        guard.flush(nowMs)

        val steps = motion.drainSteps()
        var dx = 0.0
        var dy = 0.0
        var rawDx = 0.0
        var rawDy = 0.0
        var stepLen = 0.0
        for (s in steps) {
            val rad = Math.toRadians(s.mapHeadingDeg)
            dx += s.lengthM * sin(rad)
            dy += s.lengthM * cos(rad)
            val rawRad = Math.toRadians(s.rawGyroDeg)
            rawDx += s.lengthM * sin(rawRad)
            rawDy += s.lengthM * cos(rawRad)
            stepLen += s.lengthM
        }
        val moving = motion.isMoving(nowMs)
        val stationary = !moving
        var heading = motion.mapHeadingDeg
        var confirmed = motion.headingConfirmed
        if (stationary) {
            if (stationarySinceMs == 0L) stationarySinceMs = nowMs
        } else {
            stationarySinceMs = 0L
        }

        val ble = HashMap<Int, Double>()
        val spread = HashMap<Int, Double>()
        val missing = ArrayList<Int>()
        for (a in index.anchors) {
            val w = windows[a.index]
            w.estimate(nowMs, stationary, stationarySinceMs)?.let { ble[a.index] = it }
            spread[a.index] = w.spread(nowMs)
            // 한 번은 들렸는데 한동안 안 들린다 — 그 기기가 세게 들리던 칸에 있을 가능성을 낮춘다.
            if (w.lastSeenMs > 0L && nowMs - w.lastSeenMs >= STRONG_MISSING_MS) missing.add(a.index)
        }
        val obs = Observation(ble = ble, missingStrongBle = missing, bleSpread = spread)

        // 도면 기준 방향을 아직 모르면(나침반으로 못 맞췄다) 걸음과 세기 변화로 찾는다.
        if (!confirmed && motion.hasHeading) {
            val lock = autoLock.tick(rawDx, rawDy, stepLen, motion.gyroHeadingDeg, stationary, obs, settings)
            if (lock != null) {
                motion.confirmHeadingAuto(lock.offsetDeg)
                engine.adoptBelief(lock.spatialBelief)
                aligner.reset()
                confirmed = true
                heading = motion.mapHeadingDeg
                // 방금 모은 걸음도 새로 정한 방향으로 다시 계산한다.
                dx = 0.0
                dy = 0.0
                for (s in steps) {
                    val rad = Math.toRadians(RadioMapIndex.norm360(s.rawGyroDeg + lock.offsetDeg))
                    dx += s.lengthM * sin(rad)
                    dy += s.lengthM * cos(rad)
                }
            }
        }

        val lastStepMs = motion.lastStepMs
        val state = when {
            !moving -> MotionState.STATIONARY
            lastStepMs > 0L && nowMs - lastStepMs < GyroPdrTracker.STATIONARY_AFTER_MS -> MotionState.WALKING
            else -> MotionState.MOVING
        }
        val engineEst = engine.tick(dx, dy, state, heading, confirmed, obs)
        val est = stabilizer.apply(engineEst, engine.probabilities(), state)

        // 곧게 걸으면 좌표가 움직인 방향으로 도면 기준 방향을 맞춘다 — 방향을 아직 못 믿을 때만.
        val correction = if (confirmed) 0.0 else aligner.update(motion.pdrX, motion.pdrY, stepLen, est.x, est.y, stationary, false)
        if (correction != 0.0) {
            motion.applyHeadingCorrection(correction)
            if (aligner.confirmHits >= HEADING_CONFIRM_HITS) motion.confirmHeadingByTrajectory()
        }

        return if (est.initialized) Fix(est.x + map.offsetX, est.y + map.offsetY) else null
    }

    internal companion object {
        /** 계산 주기. */
        const val TICK_MS: Long = 100L

        /** 들렸던 기기가 이만큼 안 들리면 「안 들림」으로 친다. */
        const val STRONG_MISSING_MS: Long = 5_500L

        private const val HEADING_CONFIRM_HITS = 2

        /** 이 범위 밖의 세기는 「모름」이거나 칩이 낸 이상값이다. */
        private const val RSSI_MIN = -120
        private const val RSSI_MAX = -1
    }
}
