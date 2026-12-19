package co.onecheck.ones1ght.android.ble

import co.onecheck.ones1ght.android.model.BleAnchor
import co.onecheck.ones1ght.android.model.BleAnchorFloor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 스캔한 광고를 등록 기기와 맞추는 규칙 — 주소 → 광고 안의 MAC → 이름 순서.
 * 값은 전부 지어낸 것이다(02:00:00:… 은 로컬 관리 주소).
 */
class BleAnchorMatcherTest {

    private val floors = listOf(
        BleAnchorFloor(
            buildingId = "b-1",
            floorId = "1",
            anchors = listOf(
                BleAnchor(id = 1, name = "Anchor A", mac = "02:00:00:00:00:A1"),
                BleAnchor(id = 2, name = "Display One", mac = "02:00:00:00:00:A2"),
                BleAnchor(id = 3, name = "Shared Name", mac = null),
            ),
        ),
        BleAnchorFloor(
            buildingId = "b-1",
            floorId = "2",
            anchors = listOf(
                BleAnchor(id = 4, name = "Shared Name", mac = null),
                BleAnchor(id = 5, name = "", mac = null), // 맞출 단서가 없는 기기
            ),
        ),
    )
    private val matcher = BleAnchorMatcher(floors)

    private fun advert(address: String? = null, name: String? = null, vararg blocks: ByteArray) =
        BleAdvert(address, name, blocks.toList(), rssi = -50, atMs = 0L)

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private fun List<BleAnchorMatcher.Hit>.pairs() = map { it.floor to it.anchor }

    @Test fun matchesScannedAddress_anyCaseAndSeparator() {
        assertEquals(listOf(0 to 0), matcher.match(advert(address = "02:00:00:00:00:A1")).pairs())
        assertEquals(listOf(0 to 1), matcher.match(advert(address = "02-00-00-00-00-a2")).pairs())
    }

    /** 스캔 주소가 등록 MAC 과 달라도(주소를 못 받는 쪽 포함) 광고 데이터에 MAC 이 실려 있으면 맞춘다. */
    @Test fun matchesMacInsideAdvertData_forwardAndReversed() {
        val forward = bytes(0x01, 0x02, 0x02, 0x00, 0x00, 0x00, 0x00, 0xA2, 0x09)
        val reversed = bytes(0x7F, 0xA2, 0x00, 0x00, 0x00, 0x00, 0x02)
        assertEquals(listOf(0 to 1), matcher.match(advert(address = "02:00:00:00:00:FF", blocks = arrayOf(forward))).pairs())
        assertEquals(listOf(0 to 1), matcher.match(advert(blocks = arrayOf(reversed))).pairs())
    }

    @Test fun matchesName_ignoringSpacesAndCase() {
        assertEquals(listOf(0 to 0), matcher.match(advert(name = "anchor  a")).pairs())
        assertEquals(listOf(0 to 0), matcher.match(advert(name = "ANCHORA")).pairs())
    }

    /** 같은 이름이 두 층에 있으면 두 층 모두에 들린 것으로 친다 — 이름만으로는 층을 못 가른다. */
    @Test fun sameNameOnTwoFloors_hitsBoth() {
        assertEquals(listOf(0 to 2, 1 to 0), matcher.match(advert(name = "Shared Name")).pairs())
    }

    @Test fun addressWinsOverName() {
        assertEquals(listOf(0 to 0), matcher.match(advert(address = "02:00:00:00:00:A1", name = "Display One")).pairs())
    }

    @Test fun unregisteredAdvert_matchesNothing() {
        assertTrue(matcher.match(advert(address = "02:00:00:00:00:EE", name = "Someone Else")).isEmpty())
        assertTrue(matcher.match(advert(blocks = arrayOf(bytes(0x02, 0x00, 0x00)))).isEmpty()) // 6바이트 미만
        assertTrue("이름 없는 광고가 이름 없는 등록 기기와 맞으면 안 된다", matcher.match(advert(name = "  ")).isEmpty())
        assertTrue(matcher.match(advert()).isEmpty())
    }

    @Test fun parseMac_rejectsOtherShapes() {
        assertEquals(0x0200_0000_00A1L, BleAnchorMatcher.parseMac("02:00:00:00:00:a1"))
        assertEquals(0x0200_0000_00A1L, BleAnchorMatcher.parseMac("0200000000A1"))
        assertNull(BleAnchorMatcher.parseMac(null))
        assertNull(BleAnchorMatcher.parseMac(""))
        assertNull(BleAnchorMatcher.parseMac("02:00:00:00:00"))
        assertNull(BleAnchorMatcher.parseMac("02:00:00:00:00:A1:FF"))
        assertNull(BleAnchorMatcher.parseMac("02:00:00:00:00:ZZ"))
    }
}
