package co.onecheck.ones1ght.android.ble.tracking

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

internal class GyroPdrTracker(context: Context) : SensorEventListener, MotionSource {
    data class StepEvent(
        val timeMs: Long,
        val lengthM: Double,
        val mapHeadingDeg: Double,

        val rawGyroDeg: Double
    )

    companion object {
        const val WEINBERG_K = 0.38
        const val MIN_ACCEL_SWING = 0.1
        const val MIN_STEP_M = 0.35
        const val MAX_STEP_M = 0.75

        const val DEFAULT_STRIDE_SCALE = 1.0
        const val MIN_STRIDE_SCALE = 0.5
        const val MAX_STRIDE_SCALE = 1.5

        const val STATIONARY_AFTER_MS = StepDetector.WALK_HOLD_MS

        fun headingFromRotationMatrix(r: FloatArray): Float {
            val topUp = r[7]
            val east: Float
            val north: Float
            if (abs(topUp) > 0.7071f) {
                east = -r[2]
                north = -r[5]
            } else {
                east = r[1]
                north = r[4]
            }
            val deg = Math.toDegrees(atan2(east.toDouble(), north.toDouble()))
            return (((deg % 360.0) + 360.0) % 360.0).toFloat()
        }

        fun weinbergStepLength(accelMax: Double, accelMin: Double, scale: Double): Double =
            (WEINBERG_K * (accelMax - accelMin).coerceAtLeast(MIN_ACCEL_SWING).pow(0.25) * scale)
                .coerceIn(MIN_STEP_M, MAX_STEP_M)
    }

    private val appContext = context.applicationContext
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gameRotation: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val magRotation: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val accelerometer: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val stepDetector: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)

    private val gameR = FloatArray(9)
    private val magR = FloatArray(9)
    private var hasGameR = false
    private var hasMagR = false
    private var detector = StepDetector()

    @Volatile
    var sparseFastEntry: Boolean = false
        private set

    private var sensorClockOffsetNs = Long.MAX_VALUE

    @Volatile
    override var gyroHeadingDeg: Double = Double.NaN
        private set

    @Volatile
    var magneticHeadingDeg: Double = Double.NaN
        private set

    @Volatile
    var offsetDeg: Double = 0.0
        private set

    @Volatile
    override var headingConfirmed: Boolean = false
        private set

    @Volatile
    var manuallyAligned: Boolean = false
        private set

    @Volatile
    var stepCount = 0
        private set

    @Volatile
    var hwStepCount = 0
        private set

    @Volatile
    var accelStd = 0.0
        private set

    @Volatile
    var verticalStd = 0.0
        private set

    @Volatile
    var yawRateDps = 0.0
        private set

    val stepCandidatesDropped: Int get() = detector.candidatesDropped
    val stepYawRejected: Int get() = detector.yawRejected

    @Volatile
    override var pdrX = 0.0
        private set
    @Volatile
    override var pdrY = 0.0
        private set

    @Volatile
    override var lastStepMs = 0L
        private set

    @Volatile
    var stepLengthScale = DEFAULT_STRIDE_SCALE

    var hasHardwareStepDetector = false
        private set
    var usesGameRotation = false
        private set

    private var compassSeed: CompassNorthSeed? = null

    @Volatile
    var compassOffsetDeg: Double = Double.NaN
        private set

    @Volatile
    var compassAccuracyDeg: Double = Double.NaN
        private set

    val compassMapHeadingDeg: Double
        get() = if (magneticHeadingDeg.isNaN() || compassOffsetDeg.isNaN()) Double.NaN else RadioMapIndex.norm360(magneticHeadingDeg - compassOffsetDeg)
    private val pending = ArrayList<StepEvent>()
    private var running = false

    override val mapHeadingDeg: Double
        get() = if (gyroHeadingDeg.isNaN()) 0.0 else RadioMapIndex.norm360(gyroHeadingDeg + offsetDeg)

    override val hasHeading: Boolean get() = !gyroHeadingDeg.isNaN()

    override fun start(compassOffsetDeg: Double?, sparseFastEntry: Boolean) {
        if (running) stop()
        running = true
        this.sparseFastEntry = sparseFastEntry
        detector = if (sparseFastEntry) StepDetector.forSparseLargeStore() else StepDetector()
        resetPath()
        gyroHeadingDeg = Double.NaN
        magneticHeadingDeg = Double.NaN
        val validOffset = compassOffsetDeg != null && !compassOffsetDeg.isNaN()
        this.compassOffsetDeg = if (validOffset) compassOffsetDeg!! else Double.NaN
        compassSeed = if (validOffset) {
            CompassNorthSeed(compassOffsetDeg!!).also { it.start(SystemClock.elapsedRealtime()) }
        } else {
            null
        }
        compassAccuracyDeg = Double.NaN
        offsetDeg = 0.0
        headingConfirmed = false
        manuallyAligned = false
        hwStepCount = 0
        detector.reset()
        sensorClockOffsetNs = Long.MAX_VALUE
        hasGameR = false
        hasMagR = false
        accelStd = 0.0
        verticalStd = 0.0
        yawRateDps = 0.0

        usesGameRotation = gameRotation != null
        gameRotation?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        magRotation?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        accelerometer?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }

        hasHardwareStepDetector = stepDetector != null &&
            appContext.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) ==
            PackageManager.PERMISSION_GRANTED
        if (hasHardwareStepDetector) {
            sensorManager.registerListener(this, stepDetector, SensorManager.SENSOR_DELAY_FASTEST)
        }
    }

    override fun stop() {
        running = false
        sensorManager.unregisterListener(this)
    }

    @Synchronized
    fun resetPath() {
        pdrX = 0.0
        pdrY = 0.0
        stepCount = 0
        lastStepMs = 0L
        pending.clear()
    }

    @Synchronized
    override fun drainSteps(): List<StepEvent> {
        if (pending.isEmpty()) return emptyList()
        val out = ArrayList(pending)
        pending.clear()
        return out
    }

    override fun isMoving(nowMs: Long): Boolean = detector.isMoving(nowMs)

    fun isStationary(nowMs: Long): Boolean = !isMoving(nowMs)

    fun alignNorthNow(): Boolean {
        if (gyroHeadingDeg.isNaN()) return false
        offsetDeg = RadioMapIndex.norm180(-gyroHeadingDeg)
        compassSeed = null
        headingConfirmed = true
        manuallyAligned = true
        return true
    }

    override fun applyHeadingCorrection(deg: Double) {
        offsetDeg = RadioMapIndex.norm180(offsetDeg + deg)
    }

    override fun confirmHeadingAuto(newOffsetDeg: Double) {
        offsetDeg = RadioMapIndex.norm180(newOffsetDeg)
        compassSeed = null
        headingConfirmed = true
    }

    override fun confirmHeadingByTrajectory() {
        if (headingConfirmed) return
        headingConfirmed = true
    }

    private fun feedCompass(event: SensorEvent) {
        val seed = compassSeed ?: return
        val yaw = if (usesGameRotation) {
            if (!hasGameR) return
            CompassNorthSeed.frameYawDeg(magR, gameR)
        } else 0.0
        val off = seed.onSample(SystemClock.elapsedRealtime(), yaw, compassAccuracyDeg, yawRateDps)
        if (seed.done) {
            compassSeed = null
            return
        }
        if (off.isNaN()) return
        offsetDeg = off
        if (!headingConfirmed) headingConfirmed = true
    }

    // 센서 콜백은 앱의 스레드에서 돈다 — 여기서 던지면 앱이 죽는다. 기기마다 다른 센서 값(길이·NaN)으로 무엇이 깨져도
    // 그 표본 하나만 버린다(걸음·방향이 잠깐 덜 정확해질 뿐이다).
    override fun onSensorChanged(event: SensorEvent?) {
        try {
            onSample(event ?: return)
        } catch (e: Exception) {
        }
    }

    private fun onSample(event: SensorEvent) {
        when (event.sensor?.type) {
            Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(gameR, event.values)
                hasGameR = true
                gyroHeadingDeg = headingFromRotationMatrix(gameR).toDouble()

                detector.onRotation(eventTimeMs(event), gameR)
                yawRateDps = detector.yawRateDps
            }
            Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(magR, event.values)
                hasMagR = true
                val mag = headingFromRotationMatrix(magR).toDouble()
                magneticHeadingDeg = mag

                compassAccuracyDeg = if (event.values.size >= 5 && event.values[4] >= 0f) Math.toDegrees(event.values[4].toDouble()) else Double.NaN
                if (!usesGameRotation) {
                    gyroHeadingDeg = mag
                    detector.onRotation(eventTimeMs(event), magR)
                    yawRateDps = detector.yawRateDps
                }
                feedCompass(event)
            }
            Sensor.TYPE_ACCELEROMETER -> onAccel(event)
            Sensor.TYPE_STEP_DETECTOR -> hwStepCount++
        }
    }

    private fun eventTimeMs(event: SensorEvent): Long {
        val offset = SystemClock.elapsedRealtimeNanos() - event.timestamp
        if (offset < sensorClockOffsetNs) sensorClockOffsetNs = offset
        return (event.timestamp + sensorClockOffsetNs) / 1_000_000L
    }

    private fun onAccel(event: SensorEvent) {
        val v = event.values ?: return
        if (v.size < 3) return
        val r = when {
            hasGameR -> gameR
            hasMagR -> magR
            else -> null
        }
        val rawGyro = if (gyroHeadingDeg.isNaN()) 0.0 else gyroHeadingDeg
        val tMs = eventTimeMs(event)
        val steps = detector.onAccel(
            tMs,
            v[0].toDouble(), v[1].toDouble(), v[2].toDouble(),
            r, mapHeadingDeg, rawGyro
        )
        accelStd = detector.accelStd
        verticalStd = detector.verticalStd
        for (st in steps) onStep(st)
    }

    @Synchronized
    private fun onStep(st: StepDetector.Step) {
        val length = weinbergStepLength(st.swingMax, st.swingMin, stepLengthScale)
        val rad = Math.toRadians(st.mapHeadingDeg)
        pdrX += length * sin(rad)
        pdrY += length * cos(rad)
        stepCount++
        lastStepMs = st.timeMs
        pending.add(StepEvent(st.timeMs, length, st.mapHeadingDeg, st.rawGyroDeg))
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
