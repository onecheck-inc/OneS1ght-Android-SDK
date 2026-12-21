package co.onecheck.ones1ght.android.model

import co.onecheck.ones1ght.android.internal.SdkJson
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * 콘솔에서 바뀐 것 — 고객사에게 알리는 형태(`FloorSession.onConfigChanged` 로 전달된다).
 *
 * ⚠️ 이벤트는 얇다. "무엇이 바뀌었다"만 오고 값은 오지 않는다(rate_hz 처럼 작은 값은 예외).
 * 무엇을 다시 받을지는 고객사가 정한다 — SDK 는 대신 정하지 않는다.
 *
 * 파싱(`ConfigChange.parse`)은 이 타입을 쓰는 쪽(Task 6, SSE 프레임 해석)에서
 * `companion object` 확장 함수로 붙인다 — 여기는 데이터 모양만.
 *
 * 포팅 원본: ConfigChange.swift 의 `ConfigChange` enum(파싱 로직 제외).
 */
public sealed class ConfigChange {
    /** 구역이 생기거나 바뀌거나 사라졌다. */
    public data class ZonesChanged(public val floorId: String?) : ConfigChange()

    /** 층 도면이 바뀌었다. */
    public data class PlanChanged(public val floorId: String?) : ConfigChange()

    /** 시책 상태가 바뀌었다(실행·활성화·연결·중지). */
    public data class RulesChanged(public val zoneId: String?) : ConfigChange()

    /** 원격 설정이 바뀌었다. 값이 직접 실려 온다. */
    public data class SdkConfigChanged(public val rateHz: Int?, public val logLevel: String?) : ConfigChange()

    /**
     * 연결이 (재)수립됐거나 이벤트를 놓쳤다 — 그 사이에 무엇이든 바뀌었을 수 있다.
     * 지금 쓰고 있는 것을 통째로 다시 받아야 한다.
     */
    public data object ResyncNeeded : ConfigChange()

    /** 파싱 확장([parse])의 받침 — SDK 내부 전용(0.0.6 까지 빈 공개 companion 이었다. iOS 에는 없는 자리다). */
    internal companion object
}

/**
 * SSE 프레임(`event`/`data`) 한 건을 신호로 바꾼다. JSON 이 깨졌으면 null(그 한 건만 버린다).
 *
 * ⚠️ **모르는 `event` 타입도 null 이 아니라 `change == null` 로 돌려준다.** 서버가 새 타입을
 * 늘렸을 때 seq 추적이 끊기면 다음 이벤트에서 갭 오탐이 나 불필요한 재동기화가 돈다.
 *
 * 반환값은 (seq, change) — seq 는 갭 판정(Task 6, [co.onecheck.ones1ght.android.runtime.LiveConfigStream])에 쓴다.
 *
 * 포팅 원본: ConfigChange.swift 의 `LiveSignal.parse`.
 */
internal fun ConfigChange.Companion.parse(event: String, data: String): Pair<Int?, ConfigChange?>? {
    val element = try {
        SdkJson.parseToJsonElement(data)
    } catch (e: SerializationException) {
        return null
    }
    val obj = element as? JsonObject ?: return null

    val seq = (obj["seq"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
    val floorId = (obj["floor_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content

    val change = when (event) {
        "zones.changed" -> ConfigChange.ZonesChanged(floorId = floorId)
        "plan.changed" -> ConfigChange.PlanChanged(floorId = floorId)
        // ⚠️ zone_id 는 콘솔에서 숫자로 온다 — 문자열 필드는 아니지만 값은 그대로 문자열화한다
        // (JSON null 은 제외 — contentOrNull 이 처리).
        "rules.changed" -> ConfigChange.RulesChanged(zoneId = (obj["zone_id"] as? JsonPrimitive)?.contentOrNull)
        "sdk.config.changed" -> ConfigChange.SdkConfigChanged(
            rateHz = (obj["rate_hz"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull,
            logLevel = (obj["log_level"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
        )
        else -> null // hello 포함 — 기준선만 갱신
    }
    return seq to change
}

/**
 * BLE 등록 기기·전파지도가 콘솔에서 바뀌었다(`ble.changed`) — **SDK 안에서만 쓴다.**
 *
 * 고객사는 BLE 를 모른다(UWB 를 못 쓰는 폰의 측위 재료일 뿐이다). 그래서 공개 [ConfigChange] 에 하위 타입을 늘리지 않는다 —
 * 늘리면 고객 앱의 빠짐없는 `when` 이 깨진다. 코디네이터가 받아 등록 목록을 다시 받고 BLE provider 에 알린다.
 * iOS `BleChange` 와 같다.
 *
 * @property buildingId 실려 오면 받아 두는 참고값일 뿐이다 — 콘솔은 테넌트 전체로 싣지 않고 보낸다(한 층만 구독한 앱도 다른 층
 *   변경을 받아야 한다 — BLE 층 탐지는 모든 층을 쓴다). 층을 가려 반영하는 데 쓰지 않는다.
 * @property floorId [buildingId] 와 같다(참고값).
 */
internal data class BleChange(val buildingId: String?, val floorId: String?, val kind: Kind) {
    enum class Kind {
        /** 기기 추가·수정·삭제·마스터 변경. (어느 쪽이든 SDK 는 등록 목록과 전파지도를 모두 다시 받는다.) */
        ANCHORS,

        /** 전파지도를 다시 올렸거나 그 위치 보정(offset)을 바꿨다. */
        RADIO_MAP,
    }

    internal companion object {
        /**
         * `ble.changed` 프레임이면 그 신호, 아니면(다른 이벤트·깨진 JSON) null. 일련번호는 [ConfigChange.Companion.parse] 가 센다 —
         * 그쪽은 이 이벤트를 모르는 타입으로 보고 `change == null` 로 돌려주므로 seq 추적이 끊기지 않는다.
         */
        fun parse(event: String, data: String): BleChange? {
            if (event != "ble.changed") return null
            val obj = try {
                SdkJson.parseToJsonElement(data) as? JsonObject
            } catch (e: SerializationException) {
                null
            } ?: return null
            // kind 가 없거나 모르는 값이면 등록 목록으로 본다(SDK 가 하는 일은 어느 쪽이든 같다 — 참고용).
            val kind = if ((obj["kind"] as? JsonPrimitive)?.takeIf { it.isString }?.content == "radio_map") Kind.RADIO_MAP else Kind.ANCHORS
            return BleChange(
                buildingId = (obj["building_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
                floorId = (obj["floor_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
                kind = kind,
            )
        }
    }
}
