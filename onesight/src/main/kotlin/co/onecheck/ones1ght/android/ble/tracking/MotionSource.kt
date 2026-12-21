package co.onecheck.ones1ght.android.ble.tracking

//
//  MotionSource.kt
//  좌표 계산이 폰의 움직임(걸음·방향)을 읽는 창구.
//
//  실기기는 센서로 채운다([GyroPdrTracker]). 인터페이스로 둔 이유: JVM 테스트는 가짜 움직임을 물린다.
//  각도는 전부 도(°)이고 0° 가 도면 위쪽(+y), 시계 방향으로 커진다.
//

internal interface MotionSource {

    /** 방향 센서 값이 한 번이라도 들어왔는가. */
    val hasHeading: Boolean

    /** 센서 기준 방향 — 도면과 맞추기 전 값. 아직 없으면 NaN. */
    val gyroHeadingDeg: Double

    /** 도면 기준 방향. */
    val mapHeadingDeg: Double

    /** 도면 기준 방향을 믿어도 되는가(나침반으로 맞췄거나 걸으면서 맞췄다). */
    val headingConfirmed: Boolean

    /** 마지막 걸음 시각(단조 시계 ms). 아직 없으면 0. */
    val lastStepMs: Long

    /** 걸음만으로 쌓은 위치(m) — 걸은 방향을 도면과 맞추는 데 쓴다. */
    val pdrX: Double
    val pdrY: Double

    /** @param compassOffsetDeg 도면 위쪽을 볼 때의 나침반 값. 모르면 null. */
    fun start(compassOffsetDeg: Double?, sparseFastEntry: Boolean)

    fun stop()

    /** 지난번 뒤로 생긴 걸음들. */
    fun drainSteps(): List<GyroPdrTracker.StepEvent>

    fun isMoving(nowMs: Long): Boolean

    /** 도면 기준 방향을 [deg] 만큼 돌린다. */
    fun applyHeadingCorrection(deg: Double)

    /** 걸으면서 찾은 값으로 도면 기준 방향을 정한다. */
    fun confirmHeadingAuto(newOffsetDeg: Double)

    /** 걸은 자취가 지금 방향과 맞았다 — 방향을 믿는다. */
    fun confirmHeadingByTrajectory()
}
