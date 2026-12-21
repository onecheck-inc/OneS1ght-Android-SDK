package co.onecheck.ones1ght.android.ble

import co.onecheck.ones1ght.android.ble.tracking.RadioMapIndex
import co.onecheck.ones1ght.android.model.ResRadioMap
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.Arrays

/**
 * 전파지도 정리 때 기기 자리 맞추기(거리에 따른 세기 감쇠 회귀)의 후보 칸 — 그 기기가 가장 세게 들린 위 64칸만 본다.
 * 칸이 64 이하면 예전(모든 칸)과 비트까지 같다. 값은 전부 지어낸 것이다([RadioMapFixture]).
 */
class RadioMapIndexFitTest {

    private fun index(res: ResRadioMap): RadioMapIndex =
        (BleRadioMap.from(res, RadioMapFixture.anchors()) as BleRadioMap.Outcome.Ready).map.index

    /** 감쇠 회귀가 바꾸는 값 전부를 비트 그대로 접은 것. */
    private fun bits(index: RadioMapIndex): Long {
        var h = Arrays.hashCode(index.omniPathLossFilled).toLong()
        for (rd in 0 until 4) h = h * 1_000_003L + Arrays.hashCode(index.roundPathLossFilled[rd])
        return h
    }

    /** (0,0) 모서리 기기가 제 곁 세 칸(1·2·9번)에서는 안 들린 지도 — 들리지 않은 칸도 예전엔 후보였다. */
    private fun withHoles(): ResRadioMap {
        val holes = setOf(1, 2, 9)
        val devices = RadioMapFixture.devices.map { d ->
            val full = RadioMapFixture.device(d)
            if (d.id != 11L) return@map full
            val keep = full.gridNo.indices.filter { full.gridNo[it] !in holes }
            full.copy(
                gridNo = keep.map { full.gridNo[it] }, round = keep.map { full.round[it] }, rssi = keep.map { full.rssi[it] },
                rssiMin = keep.map { full.rssiMin[it] }, rssiMax = keep.map { full.rssiMax[it] }, hitCount = keep.map { full.hitCount[it] },
            )
        }
        return RadioMapFixture.response(devices = devices)
    }

    /** 칸 39개(≤ 64) — 후보를 줄이기 전 코드(후보 = 모든 칸)로 잰 값과 비트까지 같다. 들리지 않은 칸이 있어도. */
    @Test fun upTo64Cells_isBitForBitTheSameAsBefore() {
        val plain = index(RadioMapFixture.response())
        val holes = index(withHoles())
        assertEquals(39, plain.cellCount)
        assertFalse("감쇠 회귀가 실제로 값을 바꾸는 지도여야 한다", plain.omniPathLossFilled.contentEquals(plain.omniFilled))
        assertFalse(holes.omniPathLossFilled.contentEquals(holes.omniFilled))

        assertEquals(BEFORE_PLAIN, bits(plain))
        assertEquals(BEFORE_HOLES, bits(holes))
    }

    @Test fun upTo64Cells_everyCellIsACandidate_evenUnheardOnes() {
        val raw = FloatArray(64) { if (it % 3 == 0) Float.NaN else -60f - it }
        assertArrayEquals(IntArray(64) { it }, RadioMapIndex.anchorFitCandidates(raw, 1, 0, 64))
    }

    /** 칸이 64보다 많으면 그 기기가 센 순서로 위 64칸 — 들리지 않은 칸은 빼고, 같은 세기면 번호가 작은 칸 먼저, 돌려줄 때는 번호 순. */
    @Test fun moreThan64Cells_strongest64HeardCells_inCellOrder() {
        val n = 100
        val anchors = 2
        val ai = 1
        val raw = FloatArray(n * anchors) { -200f } // 다른 기기(0번) 칸 — 섞이면 안 된다
        for (ci in 0 until n) {
            raw[ci * anchors + ai] = when {
                ci < 10 -> Float.NaN // 가장 앞 열 칸은 안 들렸다
                ci < 60 -> -50f - ci * 0.1f // 센 50칸
                else -> -80f // 나머지 40칸은 같은 세기 — 앞 번호 14칸만 들어간다
            }
        }
        val expected = (10 until 60) + (60 until 74)

        val got = RadioMapIndex.anchorFitCandidates(raw, anchors, ai, n)

        assertEquals(RadioMapIndex.ANCHOR_FIT_CANDIDATES, got.size)
        assertArrayEquals(expected.toIntArray(), got)
    }

    @Test fun moreThan64Cells_fewerHeardCellsThanTheLimit_takesAllHeard() {
        val n = 80
        val raw = FloatArray(n) { if (it % 2 == 0) -60f else Float.NaN }
        assertArrayEquals((0 until n step 2).toList().toIntArray(), RadioMapIndex.anchorFitCandidates(raw, 1, 0, n))
    }

    private companion object {
        // 후보를 줄이기 전 코드(942d909)로 잰 값.
        const val BEFORE_PLAIN = -5790582935177113908L
        const val BEFORE_HOLES = -8821699473095873727L
    }
}
