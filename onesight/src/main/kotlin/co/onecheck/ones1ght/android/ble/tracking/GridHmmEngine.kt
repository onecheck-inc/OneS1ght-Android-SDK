package co.onecheck.ones1ght.android.ble.tracking

//
//  GridHmmEngine.kt
//  BLE 좌표 계산 본체. 칸마다 「폰이 여기 있을 확률」을 들고, tick 마다 세 단계를 차례로 돈다.
//
//    1. MotionPredictor  — 움직인 만큼 확률을 옮긴다.
//    2. SignalScorer     — 들린 세기를 지도와 비교해 확률에 곱한다.
//    3. PositionPicker   — 확률이 몰린 곳에서 위치를 고르고 점을 다듬는다.
//
//  같은 입력이면 좌표가 소수점 끝자리까지 같아야 한다 — BleTrackingGoldenTest 가 확인한다.
//
//  함께 보는 파일
//    GridHmmConfig.kt   — 숫자와 설정 (GridHmmTuning · GridHmmSettings · GridHmmConstants)
//    GridHmmTypes.kt    — 주고받는 값 (Observation · Estimate · MotionState)
//    CellGraph.kt       — 칸끼리의 연결(벽은 막는다)
//    HeadingAligner.kt  — 걸은 방향으로 도면 기준 방향 맞추기
//
//  일부 칸만 수집한 지도는 받지 않는다.
//

internal class GridHmmEngine(
    val index: RadioMapIndex,
    val settings: GridHmmSettings = GridHmmSettings(),
    val tuning: GridHmmTuning = GridHmmTuning(),
) {
    val graph = CellGraph(index)

    private val n = graph.n
    private val belief = DoubleArray(n)
    private val predictor = MotionPredictor(graph, settings, tuning)
    private val scorer = SignalScorer(index, settings, tuning)
    private val picker = PositionPicker(index, graph, settings, tuning)

    init {
        reset()
    }

    /** 모든 칸을 같은 확률로 되돌린다. */
    fun reset() {
        belief.fill(1.0 / n)
        scorer.reset()
        picker.reset()
    }

    /** 바깥에서 계산한 칸별 확률로 바꿔 낀다(방향 찾기가 끝났을 때). 고른 칸은 잊는다. */
    fun adoptBelief(newBelief: DoubleArray) {
        if (newBelief.size != n) return
        var s = 0.0
        for (i in 0 until n) s += newBelief[i].coerceAtLeast(0.0)
        if (s <= 0.0 || s.isNaN()) return
        for (i in 0 until n) belief[i] = newBelief[i].coerceAtLeast(0.0) / s
        picker.forgetPeak()
    }

    /** 칸별 확률의 사본. */
    fun probabilities(): DoubleArray = belief.copyOf()

    /**
     * 한 tick.
     * [dispX]/[dispY] 는 지난 tick 뒤 움직인 거리(m, 도면 기준), [headingDeg] 는 폰이 향한 방향(도면 위 = 0).
     * [headingConfirmed] 가 false 면 방향을 아직 믿지 않는다 — 걸음은 거리만, 지도는 네 방향 평균만 쓴다.
     */
    fun tick(
        dispX: Double,
        dispY: Double,
        motion: MotionState,
        headingDeg: Double,
        headingConfirmed: Boolean,
        obs: Observation,
    ): Estimate {
        predictor.predict(belief, dispX, dispY, motion, headingConfirmed)
        val bleUsed = scorer.update(belief, obs, motion == MotionState.STATIONARY, headingDeg, headingConfirmed)
        return picker.pick(belief, bleUsed, motion, scorer.obsUpdates)
    }
}
