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
}
