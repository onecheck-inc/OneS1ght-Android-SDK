package co.onecheck.ones1ght.android.ble.tracking

//
//  GridHmmTypes.kt
//  좌표 계산([GridHmmEngine])에 들어가는 것과 나오는 것.
//
//  기기 번호는 전부 [RadioMapIndex.anchors] 의 순번이다. 좌표는 칸 좌표(m, 방 모서리 = 0,0)다 —
//  도면 좌표는 층의 offset 을 더한 값이다.
//

/** 폰의 움직임 상태. */
internal enum class MotionState {
    /** 가만히 있다. */
    STATIONARY,

    /** 걸음이 잡혔다. */
    WALKING,

    /** 흔들리지만 걸음은 없다(손에 들고 돌아서는 중 등). */
    MOVING,
}

/** 한 tick 동안 들린 것. */
internal class Observation(
    /** 기기별 지금 세기(dBm). */
    val ble: Map<Int, Double>,

    /** 들린 적이 있는데 한동안 안 들리는 기기. 그 기기가 세게 들리던 칸일 가능성을 낮춘다. */
    val missingStrongBle: Collection<Int> = emptyList(),

    /** 기기별 최근 세기의 흔들림(dB). 클수록 그 기기 값을 덜 믿는다. */
    val bleSpread: Map<Int, Double> = emptyMap(),

    /** 희소 지도에서만 쓰는 값. 희소 지도는 받지 않으므로 늘 비어 있다. */
    val missingUnseenTier1Ble: Collection<Int> = emptyList(),
)

/** 한 tick 의 결과. */
internal data class Estimate(
    /** 다듬은 좌표(m) — 화면 · 전송에 쓰는 값. */
    val x: Double,
    val y: Double,

    /** 다듬기 전 좌표(m) — 확률이 몰린 곳 근처 상위 칸들의 가중 평균. */
    val rawX: Double,
    val rawY: Double,

    /** 고른 칸(순번 · 칸 번호 · 열 · 행). */
    val peakIndex: Int,
    val gridNo: Int,
    val gridX: Int,
    val gridY: Int,

    /** 고른 칸 둘레에 몰린 확률(0~1). */
    val confidence: Double,

    /** 이번 tick 에 반영한 기기 수. 0 이면 이번엔 신호를 반영하지 않았다. */
    val bleUsed: Int,

    /** 신호를 한 번이라도 반영했는가. false 면 좌표를 믿지 않는다. */
    val initialized: Boolean = true,
)
