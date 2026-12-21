package co.onecheck.ones1ght.android.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/**
 * 전파지도 + 들리는 세기 + 움직임 → 좌표. 지어낸 방([RadioMapFixture])에서, 어떤 자리의 세기를 들려 주면
 * 그 자리 근처 좌표가 나오는지를 본다. 실제 장소의 정확도를 재는 테스트가 아니다.
 */
class BlePositionTrackerTest {

    private val map = RadioMapFixture.map()
    private val motion = FakeMotion()
    private val tracker = BlePositionTracker(map, motion)
    private var now = 10_000L

    /** 칸 좌표 ([x], [y]) 에 있을 때 들릴 세기를 네 기기 모두에서 한 번씩 들려 준다. */
    private fun hearAt(x: Double, y: Double) {
        for (d in RadioMapFixture.devices) {
            tracker.onPacket(map.anchorIndex(d.id), now, RadioMapFixture.rssiAt(d, x, y), now)
        }
    }

    /** 0.1초씩 [ms] 동안 돌린다. 0.2초마다 ([x], [y]) 의 세기를 들려 준다. @return 마지막 좌표 */
    private fun standAt(x: Double, y: Double, ms: Long): BlePositionTracker.Fix? {
        var last: BlePositionTracker.Fix? = null
        var tickNo = 0
        val until = now + ms
        while (now < until) {
            if (tickNo % 2 == 0) hearAt(x, y)
            now += BlePositionTracker.TICK_MS
            last = tracker.tick(now)
            tickNo += 1
        }
        return last
    }

    @Test fun startHandsTheCompassValueToTheMotionSource() {
        tracker.start()
        assertEquals(1, motion.starts)
        assertEquals(90.0, motion.compassOffsetDeg!!, 1e-9)

        tracker.stop()
        assertEquals(1, motion.stops)
    }

    @Test fun noSignal_noPosition() {
        tracker.start()
        var last: BlePositionTracker.Fix? = null
        repeat(50) {
            now += BlePositionTracker.TICK_MS
            last = tracker.tick(now)
        }
        assertNull("아무것도 안 들리면 좌표를 지어내지 않는다", last)
        assertEquals(0L, tracker.lastPacketMs)
    }

    @Test fun standingStill_settlesNearThePlaceWhoseSignalIsHeard_inFloorPlanCoordinates() {
        tracker.start()
        val fix = standAt(6.5, 1.5, 20_000)

        assertNotNull(fix)
        val error = hypot(fix!!.x - (6.5 + RadioMapFixture.OFFSET_X), fix.y - (1.5 + RadioMapFixture.OFFSET_Y))
        assertTrue("들려 준 자리에서 ${"%.2f".format(error)} m 떨어진 좌표가 나왔다", error < 1.0)
        assertTrue("마지막으로 들린 때를 기억한다", tracker.lastPacketMs in (now - 500)..now)
    }

    @Test fun walkingAcrossTheRoom_followsTheWalk() {
        tracker.start()
        val begin = standAt(1.5, 2.5, 15_000)
        assertNotNull(begin)
        assertTrue("왼쪽에서 시작한다(x=${begin!!.x})", begin.x < 3.0 + RadioMapFixture.OFFSET_X)

        // 오른쪽(90°)으로 0.5초에 0.6 m 씩 5 m 를 걷는다 — 걷는 자리의 세기도 같이 들려 준다.
        var x = 1.5
        var last: BlePositionTracker.Fix? = null
        var tickNo = 0
        while (x < 6.5) {
            if (tickNo % 5 == 0) {
                x += 0.6
                motion.step(now, 0.6, 90.0)
            }
            if (tickNo % 2 == 0) hearAt(x, 2.5)
            now += BlePositionTracker.TICK_MS
            last = tracker.tick(now)
            tickNo += 1
        }
        motion.moving = false
        val end = standAt(x, 2.5, 10_000) ?: last

        assertNotNull(end)
        assertTrue("오른쪽으로 옮겨 갔다(x=${end!!.x})", end.x > begin.x + 3.0)
        val error = hypot(end.x - (x + RadioMapFixture.OFFSET_X), end.y - (2.5 + RadioMapFixture.OFFSET_Y))
        assertTrue("걸어간 자리에서 ${"%.2f".format(error)} m 떨어진 좌표가 나왔다", error < 1.5)
    }

    @Test fun outOfRangeSignalStrengthIsIgnored() {
        tracker.start()
        tracker.onPacket(0, now, 127, now) // 세기 모름
        tracker.onPacket(0, now, 0, now)
        tracker.onPacket(-1, now, -50, now) // 계산에 없는 기기
        tracker.onPacket(99, now, -50, now)

        assertEquals(0L, tracker.lastPacketMs)
    }
}
