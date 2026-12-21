package co.onecheck.ones1ght.android.ble

//
//  BleAnchorMatcher.kt
//  스캔으로 들은 광고가 「등록된 고정 BLE 기기 중 어느 것인가」를 가린다.
//
//  등록 정보는 MAC(필수 — 콘솔이 보안을 위해 반드시 받는다)과 디바이스 이름(별칭) 둘이다(콘솔 `/positioning/ble-anchors`).
//  **MAC 으로만 맞춘다**:
//    ① 스캔이 준 기기 주소 = 등록 MAC
//    ② 광고 안(제조사 데이터·서비스 데이터)에 등록 MAC 이 들어 있다 — 주소를 바꿔 가며 광고하는 기기가
//       진짜 MAC 을 데이터에 싣는 경우. 바이트 순서는 기기마다 달라 앞·뒤 두 방향을 다 본다
//
//  ①·② 는 Android·iOS 공통 규칙이다. 디바이스 이름으로는 맞추지 않는다 — 누구나 같은 이름으로 광고할 수 있다.
//  (iOS 는 스캔 MAC 을 주지 않아, 광고에 MAC 이 없는 기기는 디바이스 이름으로 맞추고 흉내 막기로 지킨다 — iOS 만의 규칙.)
//  디바이스 이름은 하나에만 쓴다: 이름은 등록 기기와 같은데 어느 등록 기기와도 MAC 으로 안 맞는 광고를 알아본다
//  ([nameMismatches] — 기기 MAC 이 바뀌었거나(재부팅 등) 누가 흉내 내는 것, E3011).
//  MAC 을 읽을 수 없는 등록 기기는 맞추지도, 이름을 보지도 않는다.
//  상태가 없고 Android 클래스를 쓰지 않는다(JVM 테스트로 그대로 돈다).
//

import co.onecheck.ones1ght.android.model.BleAnchorFloor

/** 스캔으로 들은 광고 한 건 — 맞추는 데 쓰는 것만 담는다. */
internal class BleAdvert(
    /** 스캔이 준 기기 주소(`AA:BB:CC:DD:EE:FF`). 모르면 null. */
    val address: String?,
    /** 광고에 실린 이름(디바이스 이름과 견줘 본다 — 맞추는 데는 쓰지 않는다). 없으면 null. */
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

    /**
     * 디바이스 이름 → 그 이름으로 등록된 기기. **맞추는 데 쓰지 않는다** — 이름은 같은데 어느 등록 MAC 으로도 안 맞는 광고를
     * 알아보는 데만 쓴다([nameMismatches]). 같은 이름이 여러 층에 등록될 수 있다.
     */
    private val byName = HashMap<String, MutableList<Hit>>()

    init {
        floors.forEachIndexed { f, floor ->
            floor.anchors.forEachIndexed { a, anchor ->
                // MAC 을 읽을 수 없는 등록 기기는 맞추지 않는다 — 이름도 보지 않는다.
                val mac = parseMac(anchor.mac) ?: return@forEachIndexed
                val hit = Hit(f, a)
                byMac.putIfAbsent(mac, hit)
                byMacInData.putIfAbsent(mac, hit)
                byMacInData.putIfAbsent(reversed(mac), hit)
                val key = nameKey(anchor.name)
                if (key.isNotEmpty()) byName.getOrPut(key) { ArrayList(1) }.add(hit)
            }
        }
    }

    /** 이 광고가 등록 기기의 것이면(스캔 주소 또는 광고 안 MAC) 그 기기, 아니면 빈 목록. 이름으로는 맞추지 않는다. */
    fun match(adv: BleAdvert): List<Hit> {
        parseMac(adv.address)?.let { address -> byMac[address]?.let { return listOf(it) } }
        if (byMacInData.isNotEmpty()) {
            for (block in adv.dataBlocks) findMac(block)?.let { return listOf(it) }
        }
        return emptyList()
    }

    /**
     * 광고에 실린 이름이 등록 기기의 디바이스 이름과 같은데(띄어쓰기·대소문자 무시) 이 광고가 **어느 등록 기기와도 MAC 으로
     * 맞지 않았을 때** 그 이름의 등록 기기들. 이 기기들에는 들린 것으로 치지 않는다 — 기기 MAC 이 바뀌었거나(재부팅 등)
     * 누가 흉내 내는 것이라 알리기만 한다(E3011).
     *
     * [matched] 는 이 광고를 [match] 한 결과다. 하나라도 MAC 으로 맞았으면 빈 목록이다 — 같은 이름이 다른 층에도 등록돼
     * 있으면, 제 MAC 으로 맞게 들린 기기 때문에 다른 층의 같은 이름 기기를 어긋났다고 알리던 오탐이 있었다.
     */
    fun nameMismatches(adv: BleAdvert, matched: List<Hit>): List<Hit> {
        if (matched.isNotEmpty() || byName.isEmpty()) return emptyList()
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
