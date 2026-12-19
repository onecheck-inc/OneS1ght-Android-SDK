package co.onecheck.ones1ght.android.ble

//
//  BleAnchorMatcher.kt
//  스캔으로 들은 광고가 「등록된 고정 BLE 기기 중 어느 것인가」를 가린다.
//
//  등록 정보는 이름과 MAC 둘뿐이다(콘솔 `/positioning/ble-anchors`). 맞추는 순서:
//    ① 스캔이 준 기기 주소 = 등록 MAC
//    ② 광고 안(제조사 데이터·서비스 데이터)에 등록 MAC 이 들어 있다 — 주소를 바꿔 가며 광고하는 기기가
//       진짜 MAC 을 데이터에 싣는 경우. 바이트 순서는 기기마다 달라 앞·뒤 두 방향을 다 본다
//    ③ 광고 이름 = 등록 이름(띄어쓰기·대소문자 무시)
//
//  ②·③ 은 Android·iOS 공통 규칙이다 — iOS 는 스캔에서 기기 주소를 주지 않아 ① 을 쓸 수 없다.
//  상태가 없고 Android 클래스를 쓰지 않는다(JVM 테스트로 그대로 돈다).
//

import co.onecheck.ones1ght.android.model.BleAnchorFloor

/** 스캔으로 들은 광고 한 건 — 맞추는 데 쓰는 것만 담는다. */
internal class BleAdvert(
    /** 스캔이 준 기기 주소(`AA:BB:CC:DD:EE:FF`). 모르면 null. */
    val address: String?,
    /** 광고에 실린 이름. 없으면 null. */
    val name: String?,
    /** 광고에 실린 제조사 데이터·서비스 데이터 덩어리들. */
    val dataBlocks: List<ByteArray>,
    /** 수신 세기(dBm). */
    val rssi: Int,
    /** 수신 시각 — 단조 시계(부팅 뒤 ms). 콜백이 늦게 와도 실제로 받은 때다. */
    val atMs: Long,
)

/**
 * @param floors 등록 목록. 결과의 층 번호·기기 번호는 이 목록의 순서다.
 */
internal class BleAnchorMatcher(floors: List<BleAnchorFloor>) {

    /** 알아본 기기 — [floor] 번째 층의 [anchor] 번째 기기. */
    class Hit(val floor: Int, val anchor: Int)

    private val byMac = HashMap<Long, Hit>()

    /** 광고 안에서 찾을 값 — 등록 MAC 과 그 바이트를 뒤집은 것. */
    private val byMacInData = HashMap<Long, Hit>()

    /** 같은 이름이 여러 층에 등록될 수 있다 — 그러면 그 층들 모두에 들린 것으로 친다. */
    private val byName = HashMap<String, MutableList<Hit>>()

    init {
        floors.forEachIndexed { f, floor ->
            floor.anchors.forEachIndexed { a, anchor ->
                val hit = Hit(f, a)
                parseMac(anchor.mac)?.let { mac ->
                    byMac.putIfAbsent(mac, hit)
                    byMacInData.putIfAbsent(mac, hit)
                    byMacInData.putIfAbsent(reversed(mac), hit)
                }
                val key = nameKey(anchor.name)
                if (key.isNotEmpty()) byName.getOrPut(key) { ArrayList(1) }.add(hit)
            }
        }
    }

    /** 이 광고가 등록 기기의 것이면 그 기기(들), 아니면 빈 목록. */
    fun match(adv: BleAdvert): List<Hit> {
        parseMac(adv.address)?.let { address -> byMac[address]?.let { return listOf(it) } }
        if (byMacInData.isNotEmpty()) {
            for (block in adv.dataBlocks) findMac(block)?.let { return listOf(it) }
        }
        val name = adv.name ?: return emptyList()
        return byName[nameKey(name)] ?: emptyList()
    }

    /** 덩어리 안의 연속 6바이트가 등록 MAC(앞 방향 또는 뒤집힌 것)이면 그 기기. */
    private fun findMac(block: ByteArray): Hit? {
        if (block.size < MAC_BYTES) return null
        var window = 0L
        for (i in block.indices) {
            window = ((window shl 8) or (block[i].toLong() and 0xFF)) and MAC_MASK
            if (i >= MAC_BYTES - 1) byMacInData[window]?.let { return it }
        }
        return null
    }

    internal companion object {
        private const val MAC_BYTES = 6
        private const val MAC_MASK = 0xFFFF_FFFF_FFFFL

        /** `AA:BB:CC:DD:EE:FF`(대소문자·구분자 `:` `-` 무관) → 48비트 값. 모양이 다르면 null. */
        fun parseMac(text: String?): Long? {
            if (text == null) return null
            var value = 0L
            var digits = 0
            for (c in text) {
                if (c == ':' || c == '-') continue
                val d = Character.digit(c, 16)
                if (d < 0) return null
                value = (value shl 4) or d.toLong()
                digits += 1
                if (digits > MAC_BYTES * 2) return null
            }
            return if (digits == MAC_BYTES * 2) value else null
        }

        private fun reversed(mac: Long): Long {
            var out = 0L
            var rest = mac
            repeat(MAC_BYTES) {
                out = (out shl 8) or (rest and 0xFF)
                rest = rest ushr 8
            }
            return out
        }

        /** 이름 비교용 — 띄어쓰기를 빼고 소문자로. */
        fun nameKey(name: String): String = buildString(name.length) {
            for (c in name) if (!c.isWhitespace()) append(c.lowercaseChar())
        }
    }
}
