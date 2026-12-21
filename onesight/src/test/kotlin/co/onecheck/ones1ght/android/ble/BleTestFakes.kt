package co.onecheck.ones1ght.android.ble

//
//  BleTestFakes.kt
//  BLE provider 테스트 공용 가짜 — 스캐너와 provider 콜백 기록. iOS `FakeBleScanner`·`BleRecorder` 와 같은 이름이다.
//

import co.onecheck.ones1ght.android.model.Coordinates
import co.onecheck.ones1ght.android.model.ZoneEventStatus
import co.onecheck.ones1ght.android.positioning.PositioningProvider
import co.onecheck.ones1ght.android.positioning.PositioningProviderDelegate
import co.onecheck.ones1ght.android.runtime.SdkErrorCode

internal class FakeBleScanner(private val clock: () -> Long) : BleScanner {
    var result = BleScanner.Start.OK
    var onAdvert: ((BleAdvert) -> Unit)? = null
    var onFailed: ((Int) -> Unit)? = null
    var starts = 0
    var stops = 0

    override fun start(onAdvert: (BleAdvert) -> Unit, onFailed: (errorCode: Int) -> Unit): BleScanner.Start {
        starts += 1
        if (result == BleScanner.Start.OK) {
            this.onAdvert = onAdvert
            this.onFailed = onFailed
        }
        return result
    }

    override fun stop() {
        stops += 1
        onAdvert = null
        onFailed = null
    }

    fun hear(address: String, rssi: Int = -40) = onAdvert?.invoke(BleAdvert(address, null, emptyList(), rssi, clock()))

    /** 주소와 광고 이름이 함께 들린 광고. */
    fun hear(address: String?, name: String?, rssi: Int = -40) = onAdvert?.invoke(BleAdvert(address, name, emptyList(), rssi, clock()))
}

internal class BleRecorder : PositioningProviderDelegate {
    val floors = ArrayList<String?>()
    val reports = ArrayList<Pair<SdkErrorCode, String>>()
    val stops = ArrayList<Boolean>()
    val fixes = ArrayList<Coordinates>()
    val fixFloors = HashSet<String?>()
    val fixTimes = HashSet<Long>()
    val positions: Int get() = fixes.size

    override fun onPosition(provider: PositioningProvider, coordinates: Coordinates, floorId: String?, atMs: Long) {
        fixes.add(coordinates)
        fixFloors.add(floorId)
        fixTimes.add(atMs)
    }

    override fun onZone(provider: PositioningProvider, zoneId: String, status: ZoneEventStatus, floorId: String?, atMs: Long) {}

    override fun onFloorDetected(provider: PositioningProvider, floorId: String?) {
        floors.add(floorId)
    }

    override fun onReport(provider: PositioningProvider, code: SdkErrorCode, context: String) {
        reports.add(code to context)
    }

    override fun onStoppedUnexpectedly(provider: PositioningProvider, retryable: Boolean, context: String) {
        stops.add(retryable)
    }
}
