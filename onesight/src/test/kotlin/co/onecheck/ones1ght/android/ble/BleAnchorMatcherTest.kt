package co.onecheck.ones1ght.android.ble

import co.onecheck.ones1ght.android.model.BleAnchor
import co.onecheck.ones1ght.android.model.BleAnchorFloor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 스캔한 광고를 등록 기기와 맞추는 규칙 — 주소 → 광고 안의 MAC. **Android 는 MAC 으로만 맞춘다** — 디바이스 이름만으로는
 * 맞지 않고, 이름은 같은데 MAC 이 다른 광고를 알아보는 데만 쓴다(E3011). 주소·광고 안 MAC 은 iOS `BleAnchorMatcherTests` 와 같다.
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
                BleAnchor(id = 3, name = "Shared Name", mac = "02:00:00:00:00:A3"),
                BleAnchor(id = 6, name = "No Mac", mac = null), // MAC 없는 등록 기기 — 맞추지도 이름을 보지도 않는다
            ),
        ),
        BleAnchorFloor(
            buildingId = "b-1",
            floorId = "2",
            anchors = listOf(
                BleAnchor(id = 4, name = "Shared Name", mac = "02:00:00:00:00:B1"),
                BleAnchor(id = 5, name = "", mac = "02:00:00:00:00:B2"), // 디바이스 이름이 없는 기기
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

    /** 디바이스 이름만으로는 맞지 않는다(띄어쓰기·대소문자를 맞춰도) — 누구나 같은 이름으로 광고할 수 있다. */
    @Test fun nameAlone_neverMatches() {
        assertTrue(matcher.match(advert(name = "anchor  a")).isEmpty())
        assertTrue(matcher.match(advert(name = "ANCHORA")).isEmpty())
        assertTrue(matcher.match(advert(address = "02:00:00:00:00:EE", name = "Shared Name")).isEmpty())
    }

    /** 이름은 같은데 그 기기의 MAC 이 아닌 주소로 들리면 알아본다(띄어쓰기·대소문자 무시) — 같은 이름이 두 층에 있으면 둘 다. */
    @Test fun nameMismatches_findTheRegisteredDevicesHeardFromAnotherMac() {
        val spoof = advert(address = "02:00:00:00:00:EE", name = "anchor  a")
        assertEquals(listOf(0 to 0), matcher.nameMismatches(spoof, matcher.match(spoof)).pairs())
        val shared = advert(address = "02:00:00:00:00:EE", name = "Shared Name")
        assertEquals(listOf(0 to 2, 1 to 0), matcher.nameMismatches(shared, matcher.match(shared)).pairs())
    }

    /** MAC 으로 맞은 광고는 어긋남이 아니다 — 이름이 같은 기기든, 다른 등록 기기의 이름을 달고 왔든. */
    @Test fun nameMismatches_areEmptyOnceTheAdvertMatchedByMac() {
        val own = advert(address = "02:00:00:00:00:A1", name = "Anchor A")
        assertEquals(listOf(0 to 0), matcher.match(own).pairs())
        assertTrue(matcher.nameMismatches(own, matcher.match(own)).isEmpty())

        val borrowed = advert(address = "02:00:00:00:00:A1", name = "Display One")
        assertEquals("주소가 이름보다 먼저다", listOf(0 to 0), matcher.match(borrowed).pairs())
        assertTrue(matcher.nameMismatches(borrowed, matcher.match(borrowed)).isEmpty())
    }

    /**
     * 같은 이름이 두 층에 등록돼 있을 때 한쪽이 제 MAC 으로 들리면 다른 층의 같은 이름 기기를 어긋났다고 하지 않는다 —
     * 예전엔 2층 「Shared Name」이 제 MAC 으로 들릴 때마다 1층 「Shared Name」을 mac_mismatch 로 알렸다(리뷰 ③).
     */
    @Test fun sharedNameOnAnotherFloor_isNotAMismatch_whenOneMatchedByMac() {
        val upstairs = advert(address = "02:00:00:00:00:B1", name = "Shared Name")
        assertEquals(listOf(1 to 0), matcher.match(upstairs).pairs())
        assertTrue(matcher.nameMismatches(upstairs, matcher.match(upstairs)).isEmpty())

        val inData = advert(name = "shared name", blocks = arrayOf(bytes(0x02, 0x00, 0x00, 0x00, 0x00, 0xA3)))
        assertEquals("광고 안 MAC 으로 맞아도 같다", listOf(0 to 2), matcher.match(inData).pairs())
        assertTrue(matcher.nameMismatches(inData, matcher.match(inData)).isEmpty())
    }

    /** MAC 을 읽을 수 없는 등록 기기는 맞추지도, 이름을 보지도 않는다. */
    @Test fun anchorWithoutMac_isNeitherMatchedNorNameChecked() {
        val adv = advert(address = "02:00:00:00:00:EE", name = "No Mac")
        assertTrue(matcher.match(adv).isEmpty())
        assertTrue(matcher.nameMismatches(adv, emptyList()).isEmpty())
    }

    @Test fun unregisteredAdvert_matchesNothing() {
        assertTrue(matcher.match(advert(address = "02:00:00:00:00:EE", name = "Someone Else")).isEmpty())
        assertTrue(matcher.match(advert(blocks = arrayOf(bytes(0x02, 0x00, 0x00)))).isEmpty()) // 6바이트 미만
        assertTrue("이름 없는 광고가 디바이스 이름 없는 등록 기기와 맞으면 안 된다", matcher.match(advert(name = "  ")).isEmpty())
        assertTrue(matcher.nameMismatches(advert(name = "  "), emptyList()).isEmpty())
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
