package co.onecheck.ones1ght.android.ble

import co.onecheck.ones1ght.android.ble.tracking.GyroPdrTracker
import co.onecheck.ones1ght.android.ble.tracking.MotionSource
import co.onecheck.ones1ght.android.model.BleAnchor
import co.onecheck.ones1ght.android.model.BleAnchorFloor
import co.onecheck.ones1ght.android.model.RadioMapCell
import co.onecheck.ones1ght.android.model.RadioMapDevice
import co.onecheck.ones1ght.android.model.ResRadioMap
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 테스트용 전파지도 — 가로 8칸 × 세로 5칸(1 m 칸) 방의 네 모서리에 기기를 하나씩 둔 것으로 지어냈다.
 * 세기는 거리로만 정했다(멀수록 약하다). 값은 전부 지어낸 것이다.
 */
internal object RadioMapFixture {

    const val BUILDING = "b-1"
    const val FLOOR = "3"
    const val COLS = 8
    const val ROWS = 5
    const val OFFSET_X = 0.5
    const val OFFSET_Y = 0.4

    /** 들어갈 수 없는 칸 하나(왼쪽 위 모서리). */
    const val BLOCKED_GRID_NO = (ROWS - 1) * COLS + 1

    class Device(val id: Long, val mac: String, val x: Double, val y: Double)

    val devices = listOf(
        Device(11, "02:00:00:00:00:A1", 0.0, 0.0),
        Device(12, "02:00:00:00:00:A2", COLS.toDouble(), 0.0),
        Device(13, "02:00:00:00:00:A3", 0.0, ROWS.toDouble()),
        Device(14, "02:00:00:00:00:A4", COLS.toDouble(), ROWS.toDouble()),
    )

    /** 칸 좌표 ([x], [y]) 에서 [device] 가 들리는 세기. */
    fun rssiAt(device: Device, x: Double, y: Double): Int {
        val d = hypot(x - device.x, y - device.y).coerceAtLeast(0.5)
        return (-45.0 - 22.0 * log10(d)).roundToInt()
    }

    fun anchors(): List<BleAnchor> = devices.map { BleAnchor(it.id, "Anchor ${it.id}", it.mac) }

    fun floor(): BleAnchorFloor = BleAnchorFloor(BUILDING, FLOOR, anchors())

    fun cells(): List<RadioMapCell> = (0 until ROWS).flatMap { gy ->
        (0 until COLS).map { gx ->
            val gridNo = gy * COLS + gx + 1
            val blocked = gridNo == BLOCKED_GRID_NO
            RadioMapCell(
                gridNo = gridNo, gridX = gx, gridY = gy,
                x0 = gx.toDouble(), x1 = gx + 1.0, y0 = gy.toDouble(), y1 = gy + 1.0,
                cx = gx + 0.5, cy = gy + 0.5,
                status = if (blocked) "BLOCKED" else "DONE",
                scanCount = if (blocked) 0 else 4,
            )
        }
    }

    fun device(d: Device, cells: List<RadioMapCell> = cells()): RadioMapDevice {
        val gridNo = ArrayList<Int>()
        val round = ArrayList<Int>()
        val rssi = ArrayList<Int>()
        for (c in cells) {
            if (c.status == "BLOCKED") continue
            for (r in 1..4) {
                gridNo.add(c.gridNo)
                round.add(r)
                rssi.add(rssiAt(d, c.cx, c.cy))
            }
        }
        return RadioMapDevice(
            anchorId = d.id, mac = d.mac, gridNo = gridNo, round = round, rssi = rssi,
            rssiMin = rssi.map { it - 2 }, rssiMax = rssi.map { it + 2 }, hitCount = rssi.map { 10 },
        )
    }

    fun response(
        cells: List<RadioMapCell> = cells(),
        devices: List<RadioMapDevice> = this.devices.map { device(it, cells) },
        compassDeg: Double? = 90.0,
    ): ResRadioMap = ResRadioMap(
        buildingId = BUILDING, floorId = FLOOR, hasMap = true, version = 1, sparse = false,
        gridSizeM = 1.0, mapNorthCompassDeg = compassDeg, offsetX = OFFSET_X, offsetY = OFFSET_Y,
        cells = cells, devices = devices,
    )

    fun map(): BleRadioMap = (BleRadioMap.from(response(), anchors()) as BleRadioMap.Outcome.Ready).map
}

/** 가짜 움직임 — 테스트가 걸음과 방향을 직접 넣는다. 방향은 처음부터 맞춰진 것으로 둔다. */
internal class FakeMotion : MotionSource {
    var starts = 0
    var stops = 0
    var compassOffsetDeg: Double? = null
    var moving = false

    /** 켜지지 않는 센서를 흉내 낸다. */
    var failOnStart = false

    /** 계산 도중 예외가 나는 경우를 흉내 낸다. */
    var failOnDrain = false

    override var hasHeading = true
    override var gyroHeadingDeg = 0.0
    override var mapHeadingDeg = 0.0
    override var headingConfirmed = true
    override var lastStepMs = 0L
    override var pdrX = 0.0
    override var pdrY = 0.0

    private val pending = ArrayList<GyroPdrTracker.StepEvent>()

    /** [headingDeg](0 = 도면 위쪽, 90 = 오른쪽) 로 한 걸음. */
    fun step(atMs: Long, lengthM: Double, headingDeg: Double) {
        moving = true
        mapHeadingDeg = headingDeg
        gyroHeadingDeg = headingDeg
        lastStepMs = atMs
        pdrX += lengthM * sin(Math.toRadians(headingDeg))
        pdrY += lengthM * cos(Math.toRadians(headingDeg))
        pending.add(GyroPdrTracker.StepEvent(atMs, lengthM, headingDeg, headingDeg))
    }

    override fun start(compassOffsetDeg: Double?, sparseFastEntry: Boolean) {
        starts += 1
        this.compassOffsetDeg = compassOffsetDeg
        check(!failOnStart) { "motion start failed" }
    }

    override fun stop() {
        stops += 1
    }

    override fun drainSteps(): List<GyroPdrTracker.StepEvent> {
        check(!failOnDrain) { "motion read failed" }
        return ArrayList(pending).also { pending.clear() }
    }

    override fun isMoving(nowMs: Long): Boolean = moving

    override fun applyHeadingCorrection(deg: Double) {}

    override fun confirmHeadingAuto(newOffsetDeg: Double) {
        headingConfirmed = true
    }

    override fun confirmHeadingByTrajectory() {
        headingConfirmed = true
    }
}
