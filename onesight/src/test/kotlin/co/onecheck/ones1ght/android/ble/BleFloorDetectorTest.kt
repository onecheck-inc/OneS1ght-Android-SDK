package co.onecheck.ones1ght.android.ble

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 층 고르기 규칙 — 점수(3초 안 가장 센 세기) · 0.8 이상 · 2등의 1.5배 · 두 번 연속 · 20초 안 들리면 잃음.
 * 세기 -40 dBm = 1.0점, -70 dBm = 0.5점.
 */
class BleFloorDetectorTest {

    private val none = BleFloorDetector.NONE

    /** 두 층, 층마다 기기 두 대. */
    private fun detector() = BleFloorDetector(intArrayOf(2, 2))

    @Test fun strongFloorIsDecidedOnSecondWin() {
        val d = detector()
        d.onHit(0, 0, -40, 100)
        assertEquals("한 번 이긴 것으로는 정하지 않는다", none, d.evaluate(500))
        d.onHit(0, 0, -40, 600)
        assertEquals(0, d.evaluate(1_000))
        assertEquals(0, d.current)
        assertEquals(1.0, d.scoreOf(0), 1e-9)
    }

    @Test fun oneWeakDeviceIsNotEnough() {
        val d = detector()
        for (t in 0..10) {
            d.onHit(0, 0, -70, t * 500L)
            assertEquals(none, d.evaluate(t * 500L + 400))
        }
        assertEquals(0.5, d.scoreOf(0), 1e-9)
    }

    @Test fun twoWeakDevicesAddUp() {
        val d = detector()
        for (t in 0..1) {
            d.onHit(0, 0, -70, t * 500L)
            d.onHit(0, 1, -70, t * 500L)
            d.evaluate(t * 500L + 400)
        }
        assertEquals(0, d.current)
    }

    @Test fun closeFloorsAreNotDecided_untilOneClearlyWins() {
        val d = detector()
        for (t in 0..5) {
            d.onHit(0, 0, -40, t * 500L) // 1.0
            d.onHit(1, 0, -46, t * 500L) // 0.9 — 1.5배가 안 된다
            assertEquals(none, d.evaluate(t * 500L + 400))
        }
        // 다른 층 신호가 3초 넘게 끊기면 점수에서 빠진다
        for (t in 6..14) {
            d.onHit(0, 0, -40, t * 500L)
            d.evaluate(t * 500L + 400)
        }
        assertEquals(0, d.current)
    }

    @Test fun keepsFloorThroughShortSilence_losesItAfter20s() {
        val d = detector()
        d.onHit(0, 0, -40, 0)
        d.evaluate(400)
        d.onHit(0, 0, -40, 500)
        assertEquals(0, d.evaluate(900))

        assertEquals("19초 조용한 것으로는 놓지 않는다", 0, d.evaluate(500 + 19_000))
        assertEquals(none, d.evaluate(500 + 20_000))
    }

    @Test fun switchesWhenOtherFloorWinsTwice() {
        val d = detector()
        d.onHit(0, 0, -40, 0)
        d.evaluate(400)
        d.onHit(0, 0, -40, 500)
        assertEquals(0, d.evaluate(900))

        // 층을 옮겼다 — 예전 층은 3초 뒤 점수에서 빠지고 새 층이 이긴다
        d.onHit(1, 0, -40, 5_000)
        assertEquals("한 번 이긴 것으로는 안 바꾼다", 0, d.evaluate(5_400))
        d.onHit(1, 0, -40, 5_500)
        assertEquals(1, d.evaluate(5_900))
    }

    @Test fun ignoresHitsOutsideTheRegisteredList() {
        val d = detector()
        d.onHit(5, 0, -40, 0)
        d.onHit(0, 9, -40, 0)
        d.onHit(-1, 0, -40, 0)
        d.evaluate(400)
        assertEquals(none, d.evaluate(900))
    }

    // ── 마스터(2026-12-19) ──

    /** 두 층: 0층은 기기 2대(마스터 0번), 1층은 기기 8대(마스터 0번). */
    private fun masterDetector(withMasters: Boolean) = BleFloorDetector(
        intArrayOf(2, 8),
        if (withMasters) intArrayOf(0, 0) else intArrayOf(BleFloorDetector.NONE, BleFloorDetector.NONE),
    )

    /** 내 층(0층) 2대가 -62 dBm, 위층(1층) 8대가 -85 dBm 으로 들린다. */
    private fun hearUnevenFloors(d: BleFloorDetector) {
        for (t in 0..3) {
            val at = t * 500L
            for (a in 0 until 2) d.onHit(0, a, -62, at)
            for (a in 0 until 8) d.onHit(1, a, -85, at)
            d.evaluate(at + 400)
        }
    }

    @Test fun sumRule_leansToTheFloorWithMoreDevices() {
        // 마스터가 없으면 예전 규칙(합) — 2 × 0.633 = 1.27 < 8 × 0.25 = 2.0 → 위층으로 잘못 정한다(마스터가 필요한 이유).
        val d = masterDetector(withMasters = false)
        hearUnevenFloors(d)
        assertEquals(1, d.current)
        assertEquals(false, d.byMaster)
    }

    @Test fun masterRule_picksTheFloorWhoseMasterIsStrongest() {
        // 마스터끼리 겨룬다 — 0층 마스터 0.633 vs 1층 마스터 0.25 → 0층.
        val d = masterDetector(withMasters = true)
        hearUnevenFloors(d)
        assertEquals(0, d.current)
        assertEquals(true, d.byMaster)
    }

    @Test fun faintOtherFloorMaster_fallsBackToTheSumRule() {
        // 1층 마스터만 바닥 너머로 약하게(-90 dBm = 0.17) 들리고, 0층은 마스터가 아닌 기기 둘이 세다 → 합 규칙으로 0층.
        val d = BleFloorDetector(intArrayOf(3, 3), intArrayOf(2, 0))
        for (t in 0..3) {
            val at = t * 500L
            d.onHit(0, 0, -55, at)
            d.onHit(0, 1, -58, at)
            d.onHit(1, 0, -90, at)
            d.evaluate(at + 400)
        }
        assertEquals(false, d.byMaster)
        assertEquals(0, d.current)
    }

    /**
     * 마스터를 일부 층에만 정했다(리뷰 ④) — 1층(0번) 마스터 없음·기기 8대가 -60 dBm, 2층(1번) 마스터가 -80 dBm(0.33 ≥ 0.3).
     * 예전엔 마스터끼리 겨뤄 1층 점수가 0 이라 2층으로 갔다. 마스터 없는 층이 들리면 합 규칙 — 8 × 0.67 = 5.3 > 0.33 → 1층.
     */
    @Test fun floorWithoutMasterIsHeard_usesTheSumRule() {
        val d = BleFloorDetector(intArrayOf(8, 2), intArrayOf(BleFloorDetector.NONE, 0))
        for (t in 0..3) {
            val at = t * 500L
            for (a in 0 until 8) d.onHit(0, a, -60, at)
            d.onHit(1, 0, -80, at)
            d.evaluate(at + 400)
        }
        assertEquals(false, d.byMaster)
        assertEquals(0, d.current)
    }

    /** 마스터 없는 층이 들리지 않으면(합 점수 0) 마스터 판정 그대로다 — 마스터 있는 층끼리 마스터로 겨룬다. */
    @Test fun floorWithoutMasterIsSilent_mastersStillDecide() {
        val d = BleFloorDetector(intArrayOf(2, 8, 4), intArrayOf(0, 0, BleFloorDetector.NONE))
        for (t in 0..3) {
            val at = t * 500L
            for (a in 0 until 2) d.onHit(0, a, -62, at)
            for (a in 0 until 8) d.onHit(1, a, -85, at)
            d.evaluate(at + 400)
        }
        assertEquals(true, d.byMaster)
        assertEquals(0, d.current)
    }

    /** 모든 층이 마스터를 가졌으면 예전과 같다 — 한 층의 마스터가 안 들리고 다른 기기만 들려도 마스터끼리 겨룬다. */
    @Test fun everyFloorHasAMaster_behavesAsBefore() {
        val d = BleFloorDetector(intArrayOf(2, 8), intArrayOf(0, 0))
        for (t in 0..3) {
            val at = t * 500L
            d.onHit(0, 0, -62, at)
            for (a in 1 until 8) d.onHit(1, a, -60, at) // 1번 층은 마스터(0번)를 뺀 7대가 세게 들린다
            d.evaluate(at + 400)
        }
        assertEquals(true, d.byMaster)
        assertEquals("마스터 점수로 — 1번 층 마스터가 안 들리면 0점", 0, d.current)
    }

    @Test fun walkingUpstairs_switchesWhenTheNewMasterClearlyWins() {
        val d = masterDetector(withMasters = true)
        hearUnevenFloors(d)
        assertEquals(0, d.current)
        // 계단을 올라 1층 마스터가 -55 dBm, 0층 마스터가 -88 dBm 이 된다.
        for (t in 4..11) { // 앞 층 세기가 3초 창에서 빠진 뒤 두 번 이겨야 바뀐다
            val at = t * 500L
            d.onHit(0, 0, -88, at)
            d.onHit(1, 0, -55, at)
            d.evaluate(at + 400)
        }
        assertEquals(1, d.current)
    }
}
