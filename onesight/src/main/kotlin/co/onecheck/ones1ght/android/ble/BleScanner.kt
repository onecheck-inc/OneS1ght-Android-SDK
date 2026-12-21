package co.onecheck.ones1ght.android.ble

//
//  BleScanner.kt
//  BLE 광고 스캔 — 주변 기기의 광고를 걸러내지 않고 전부 받아 넘긴다(누구 것인지는 BleAnchorMatcher 가 가린다).
//
//  · 인터페이스로 둔 이유: JVM 테스트는 가짜 스캔을 물린다.
//  · 권한은 요청하지 않고 확인만 한다 — 없으면 시작하지 않고 그 사유를 돌려준다.
//    Android 12(API 31) 이상은 BLUETOOTH_SCAN + 정밀 위치, 그 아래는 정밀 위치다.
//  · 기기의 위치 서비스가 꺼져 있어도 시작하지 않는다 — 스캔은 걸리지만 OS 가 결과를 하나도 주지 않아,
//    그대로 두면 「층을 못 찾음」 으로만 보인다.
//  · 어떤 예외도 앱으로 내보내지 않는다 — 시작은 사유(Start)로 바꿔 돌려주고, 콜백은 그 광고만 버린다.
//

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.provider.Settings

internal interface BleScanner {

    /** 스캔을 걸어 본 결과. */
    enum class Start {
        OK,

        /** Bluetooth 가 꺼져 있다. */
        BLUETOOTH_OFF,

        /** 스캔 권한이 없다. */
        PERMISSION_DENIED,

        /** 이 기기에 BLE 가 없다. */
        UNSUPPORTED,

        /** 기기의 위치 서비스가 꺼져 있다 — 스캔을 걸어도 OS 가 결과를 주지 않는다. */
        LOCATION_OFF,
    }

    /**
     * 스캔을 건다. 광고는 [onAdvert] 로, 스캔이 도중에 실패하면 [onFailed] 로 온다(둘 다 메인 스레드).
     * [Start.OK] 가 아니면 걸리지 않은 것이다.
     */
    fun start(onAdvert: (BleAdvert) -> Unit, onFailed: (errorCode: Int) -> Unit): Start

    /** 스캔을 푼다. 걸려 있지 않으면 아무 일도 하지 않는다. */
    fun stop()
}

/** 실기기 스캔. */
internal class AndroidBleScanner(private val context: Context) : BleScanner {

    private var callback: ScanCallback? = null

    /**
     * 확인과 시작 사이에 Bluetooth 가 꺼지면 OS 의 startScan 이 IllegalStateException 을 던진다(권한 회수면 SecurityException).
     * 어느 예외도 앱으로 내보내지 않고 사유로 바꾼다.
     */
    override fun start(onAdvert: (BleAdvert) -> Unit, onFailed: (errorCode: Int) -> Unit): BleScanner.Start = try {
        startOrReason(onAdvert, onFailed)
    } catch (e: SecurityException) {
        BleScanner.Start.PERMISSION_DENIED
    } catch (e: IllegalStateException) {
        BleScanner.Start.BLUETOOTH_OFF
    } catch (e: Exception) {
        BleScanner.Start.UNSUPPORTED
    }

    @SuppressLint("MissingPermission") // 바로 위에서 확인한다(hasScanPermission)
    private fun startOrReason(onAdvert: (BleAdvert) -> Unit, onFailed: (errorCode: Int) -> Unit): BleScanner.Start {
        stop()
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)) return BleScanner.Start.UNSUPPORTED
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            ?: return BleScanner.Start.UNSUPPORTED
        if (!hasScanPermission()) return BleScanner.Start.PERMISSION_DENIED
        if (!adapter.isEnabled) return BleScanner.Start.BLUETOOTH_OFF
        if (!isLocationOn()) return BleScanner.Start.LOCATION_OFF
        val scanner = adapter.bluetoothLeScanner ?: return BleScanner.Start.BLUETOOTH_OFF

        // 콜백은 앱의 메인 스레드에서 돈다 — 여기서 던지면 앱이 죽는다. 그 광고(그 알림)만 버린다.
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (callback !== this) return
                try {
                    onAdvert(result.toAdvert())
                } catch (e: Exception) {
                }
            }

            override fun onScanFailed(errorCode: Int) {
                if (callback !== this) return
                callback = null
                try {
                    onFailed(errorCode)
                } catch (e: Exception) {
                }
            }
        }
        // 확장 광고·모든 PHY 까지 받는다 — 옛 방식(legacy)만 받으면 확장 광고로만 나오는 기기가 통째로 빠진다.
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setLegacy(false)
            .setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED)
            .build()
        scanner.startScan(null, settings, cb)
        callback = cb
        return BleScanner.Start.OK
    }

    @SuppressLint("MissingPermission")
    override fun stop() {
        val cb = callback ?: return
        callback = null
        try {
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)
                ?.adapter?.bluetoothLeScanner?.stopScan(cb)
        } catch (e: Exception) {
            // Bluetooth 가 그 사이 꺼졌거나 권한이 회수됐다 — 스캔은 이미 풀려 있다.
        }
    }

    private fun hasScanPermission(): Boolean {
        fun granted(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S || granted(Manifest.permission.BLUETOOTH_SCAN)
    }

    /** 기기의 위치 서비스가 켜져 있는가. 알 수 없으면 켜진 것으로 본다(되는 기기를 막지 않는다). */
    private fun isLocationOn(): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            (context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager)?.isLocationEnabled ?: true
        } else {
            @Suppress("DEPRECATION") // API 26·27 에는 isLocationEnabled 가 없다
            Settings.Secure.getInt(context.contentResolver, Settings.Secure.LOCATION_MODE, Settings.Secure.LOCATION_MODE_OFF) !=
                Settings.Secure.LOCATION_MODE_OFF
        }
    } catch (e: Exception) {
        true
    }

    private fun ScanResult.toAdvert(): BleAdvert {
        val record = scanRecord
        val blocks = ArrayList<ByteArray>(2)
        record?.manufacturerSpecificData?.let { data ->
            for (i in 0 until data.size()) data.valueAt(i)?.let { blocks.add(it) }
        }
        record?.serviceData?.values?.forEach { value -> if (value != null) blocks.add(value) }
        return BleAdvert(
            address = device?.address,
            name = record?.deviceName,
            dataBlocks = blocks,
            rssi = rssi,
            atMs = timestampNanos / NANOS_PER_MS,
        )
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000L
    }
}
