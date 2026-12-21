# OneS1ght SDK — Android (Kotlin)

**English** | [한국어](README.ko.md) | [日本語](README.ja.md)

📖 Documentation: https://docs.ones1ght.com/en/developers/sdk/integration/android

Indoor location intelligence SDK. Add it to your app to collect visit and movement data
through UWB (DL-TDoA) indoor positioning, and receive zone enter / exit / dwell events
on device. Same server contract, the same positioning structure (the engine finds the floor
over BLE and judges zones itself) and (with two platform-forced exceptions — the `Context` and `Activity`
arguments — plus the Android-only `SdkError.BuildingNotSet`, see [CHANGELOG](CHANGELOG.md)) the same public API as the iOS SDK.

---

## Requirements

| Item | Requirement |
|---|---|
| UWB positioning | **Android 17 (API 37)+** · UWB **DL-TDoA** capable device · Bluetooth LE (floor detection) |
| BLE positioning | Devices that cannot use UWB (Android 8.0+) · Bluetooth LE · BLE devices registered in the console — see [BLE positioning](#ble-positioning) |
| Tested devices | Google Pixel 10 Pro · Samsung Galaxy S25+ (SM-S936N, Android 17). Other models are untested — UWB chip features differ by device, so check positioning on your target devices first |
| Package | **Android 8.0 (API 26)+** (`minSdk 26`). Below Android 17, or on devices without UWB, the app runs normally; positioning runs over BLE (when BLE devices are registered in the console) or stays inactive (`OS_VERSION_TOO_LOW` / `E2001`) |
| Build | Your app: `compileSdk` 37 · JVM target **1.8+** (Java 8+). The SDK itself is compiled with Java 17 — your app does not need to target 17 |
| Language | Works from Java 8+ / Kotlin 1.9+ apps |

You also need keys and a configured space before the SDK does anything useful:

| Prerequisite | Where |
|---|---|
| SDK key (`ock_sdk_…`) | OneS1ght Console → **Mobile SDK** |
| Building · floor · locator setup | Your platform administrator (done at install) |
| Zones | OneS1ght Console → **Space Studio** |
| BLE devices · radio map (BLE positioning) | OneS1ght Console → **Space Studio** → **BLE** tab |

---

## Step 1: Project Setup

Add the dependency to your app module's `build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.ones1ght.sdk:android:0.0.15")
}
```

The SDK is published to **Maven Central** — no extra repository is needed. New Android
projects already list it; if yours does not, make sure `settings.gradle.kts` has:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
```

Your app module needs `minSdk = 26` or higher. UWB positioning runs only on Android 17 (API 37)+ —
below that `deviceAvailability` is `OS_VERSION_TOO_LOW` and `requestPermission(activity)` returns `UNSUPPORTED`
without a prompt; `begin()` positions over BLE when BLE devices are registered in the console ([BLE positioning](#ble-positioning)),
and otherwise throws `SdkError.OsVersionTooLow` (`E2001`). Everything else (initialize, spaces, profiles) works on every supported OS.

> Upgrading from 0.0.8? Nothing to change — only the positioning engine was updated (UWB sessions on Galaxy S25+).
> Upgrading from 0.0.7? No API change. The SDK's Gson R8 rule now covers only the positioning engine — if your app's
> own Gson models relied on it, add your own Gson rules (Gson 2.11+ ships them) — see [CHANGELOG](CHANGELOG.md).
> Upgrading from 0.0.6? **Breaking** — the `ApiClient` constructor, `IdentityStore` (and its key-value stores), `SdkDefaults`,
> `MockPositioningProvider` and `ConfigChange.Companion` are now internal, and `building(buildingId = …)` is `building(id = …)`.
> Renamed APIs (`permissions` → `requestPermission`, …) still work with a warning — see [CHANGELOG](CHANGELOG.md).
> Upgrading from 0.0.5? Bluetooth being off is now logged as `E2004` instead of `E2003` (positioning permission denied) —
> if you checked `E2003` in `onDebugLog` for that, check `E2004` too. A `when` over `SdkErrorCode` without `else` needs a
> `BLUETOOTH_OFF` branch — see [CHANGELOG](CHANGELOG.md).
> Upgrading from 0.0.4? Nothing to change — 0.0.5 only adds API (an app can now create the positioning
> provider itself and observe its state; see [CHANGELOG](CHANGELOG.md)).
> Upgrading from 0.0.3? Nothing to change — you may lower your app's `minSdk` back (26+).
> Upgrading from 0.0.2? `requestPermission(activity)` now also asks for
> `BLUETOOTH_SCAN`, and `setFloorMap` became optional — see [CHANGELOG](CHANGELOG.md).
> Upgrading from 0.0.1? The coordinates also changed (`co.onecheck.ones1ght:android` →
> `com.ones1ght.sdk:android`); package names are the same.

The library's own manifest declares `RANGING`, `BLUETOOTH_SCAN`, `ACCESS_FINE_LOCATION`,
`ACCESS_COARSE_LOCATION`, `INTERNET`, `ACCESS_NETWORK_STATE` and `CHANGE_NETWORK_STATE`, plus
`BLUETOOTH` and `BLUETOOTH_ADMIN` for Android 11 and below — these are merged into your app automatically. You do not add them yourself.

---

## Step 2: SDK Initialization

Call this once at app start. It verifies the key, confirms the backend is reachable, and
receives tenant settings.

```kotlin
import co.onecheck.ones1ght.android.OneS1ght

try {
    OneS1ght.initialize(
        context = applicationContext,
        sdkKey = "ock_sdk_…",
    )
} catch (e: Exception) {
    // E1002 (invalid key) · E1003 (positioning disabled) · E5001 (network) …
}
```

```java
// Java
OneS1ght.initialize(context, "ock_sdk_…", new Callback<Void>() {
    @Override public void onSuccess(Void result) { /* initialized */ }
    @Override public void onError(Throwable error) { /* E1002 · E1003 · E5001 */ }
});
```

> This is the only key you pass. Everything else positioning and maps need is **served by
> the console** — you do not embed it in the app, and changing it does not require a new
> app release. A platform administrator sets it in the console.

⚠️ `initialize` does **not** look up buildings or floors. Space selection is a separate
step (Step 5) — only your app knows which floor to use.

**Expected logs**

```
[I1001] verify passed (tenant: YOUR_TENANT) — tenant=YOUR_TENANT
```

### Check device support first

```kotlin
when (OneS1ght.deviceAvailability) {
    DeviceAvailability.AVAILABLE -> { }                        // UWB positioning
    else                         -> requestBlePermissions()    // BLE positioning — the app requests the permissions (Step 6 "BLE positioning")
}
```

This never throws, makes no network call and never waits. Read it **after `initialize`** —
the UWB check needs the app context that `initialize` (or `requestPermission(activity)`) hands
over. Read before that on Android 17+, it cannot check the chip and answers `DEVICE_NOT_SUPPORTED`
(with a WARN in `onDebugLog`); below Android 17 it answers `OS_VERSION_TOO_LOW` either way.

It checks that the device has a UWB chip. The rare device that has the chip but not DL-TDoA
support is caught when positioning starts, and logged as `E2002`.

⚠️ **This is the answer for UWB positioning.** Even when it is not `AVAILABLE`, `begin()` positions over BLE
if BLE devices are registered in the console — do not block your positioning screens on this value.

---

## Step 3: Permissions

Android requests the positioning permissions in one call — there is no separate
"location manager" step like on iOS.

```kotlin
when (OneS1ght.requestPermission(activity)) {
    PermissionStatus.AUTHORIZED  -> { /* ready to start positioning */ }
    PermissionStatus.DENIED      -> showSettingsGuide()      // no re-prompt — send to Settings
    PermissionStatus.UNSUPPORTED -> requestBlePermissions()     // device cannot use UWB — BLE positioning
    else                         -> showUnsupportedNotice()
}
```

```java
// Java
OneS1ght.requestPermission(activity, new Callback<PermissionStatus>() {
    @Override public void onSuccess(PermissionStatus status) {
        if (status == PermissionStatus.AUTHORIZED) { /* ready */ }
    }
    @Override public void onError(Throwable error) { }
});
```

`requestPermission(activity)` requests `RANGING` (UWB) + `ACCESS_FINE_LOCATION` + `BLUETOOTH_SCAN`
(nearby devices — the engine detects the floor over BLE) together through
`ActivityResultRegistry`, so it is safe to call any time after `onCreate`. It also asks for
`ACCESS_COARSE_LOCATION`, because Android 12+ only offers precise location when approximate
location is requested alongside it.

⚠️ Positioning needs **precise** location and **nearby devices**. If the user picks
"Approximate" or refuses nearby devices, the result is `DENIED`.

⚠️ If `deviceAvailability != AVAILABLE`, this returns `UNSUPPORTED` immediately with no
system prompt — on such devices the app requests the BLE positioning permissions itself ([BLE positioning](#ble-positioning)). If all three are already granted, it returns `AUTHORIZED`
immediately, also with no prompt. Otherwise the request times out after 30 seconds and
resolves to `DENIED`.

⚠️ Once denied, guide the user to your app's Settings screen — the system does not offer
a second in-app prompt for a permission the user has already refused.

### Permissions merged into your app

The SDK's manifest declares the permissions below, and Gradle's **manifest merger adds them to your app**
automatically — you don't add them yourself.

| Permission | Why |
|---|---|
| `INTERNET` · `ACCESS_NETWORK_STATE` · `CHANGE_NETWORK_STATE` | OneS1ght server; positioning engine license and geofences |
| `RANGING` | UWB positioning (Android 17+) |
| `BLUETOOTH_SCAN` (no `neverForLocation`) | The engine picks the floor from BLE scan results · BLE positioning (Android 12+) |
| `BLUETOOTH` · `BLUETOOTH_ADMIN` (`maxSdkVersion` 30) | BLE positioning (Android 11 and below) |
| `ACCESS_FINE_LOCATION` · `ACCESS_COARSE_LOCATION` | Precise location for positioning |

⚠️ Because they are merged, your app is treated as using location and nearby devices (Play Console declarations)
even on screens that never start positioning. If your app uses the SDK only for maps, zones or profiles and
**never calls `begin()`**, remove the positioning permissions in your app's `AndroidManifest.xml`:

```xml
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools">
    <uses-permission android:name="android.permission.RANGING" tools:node="remove" />
    <uses-permission android:name="android.permission.BLUETOOTH_SCAN" tools:node="remove" />
    <uses-permission android:name="android.permission.BLUETOOTH" tools:node="remove" />
    <uses-permission android:name="android.permission.BLUETOOTH_ADMIN" tools:node="remove" />
    <uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" tools:node="remove" />
    <uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" tools:node="remove" />
</manifest>
```

Result: `requestPermission(activity)` returns `DENIED` without a prompt (Android never prompts for an undeclared
permission) and positioning cannot start — the engine stops and `E2003` is logged. Initialization, maps, zones and
profiles keep working. Keep `INTERNET` and the two network-state permissions — the SDK needs them. Check the
result in Android Studio → `AndroidManifest.xml` → **Merged Manifest** tab.

---

## Step 4: Profile

The server issues a `profileId`. **Store it in your app and reuse it** — it is the key
that visit and movement data is attributed to.

```kotlin
// First run only — issue and store (SharedPreferences, etc.)
val profileId: String = savedProfileId ?: OneS1ght.createProfile(
    mapOf(
        "gender" to "F",
        "ageBand" to "20s",       // age band, not exact age
    ),
)

// Every run — attach the stored value
OneS1ght.identify(profileId)
```

Your member ID never reaches OneS1ght — only `profileId` does. You keep the mapping.

⚠️ Use **age bands** rather than exact ages. Gender + exact age + interests + movement
paths combined can become re-identifiable.

`identify` may be called before or after `initialize` — the value carries over to the session,
including after `reset()` or re-initializing with another key.

| Function | Purpose |
|---|---|
| `createProfile(attrs)` | Create, returns `profileId` |
| `fetchProfile(id)` | Read |
| `replaceProfile(id, attrs)` | Replace all attributes |
| `deleteProfile(id)` | Delete |
| `identify(profileId)` | Attach — required before positioning |

---

## Step 5: Select Space (optional)

```kotlin
val buildings = OneS1ght.buildings()
val floors = OneS1ght.floors(buildings[0].id)

OneS1ght.setFloorMap(floors[0], buildingId = buildings[0].id)
```

The positioning engine finds the floor by itself over BLE, the same as iOS — you can
`begin()` without a floor and coordinates still come out (that is the normal path — nothing is
sent to the server; `onDebugLog` shows one INFO line). If no floor is found within 20 seconds, `E3007` is logged.

`setFloorMap` fetches the floor's locators, UWB session ID and zones. Call it when you use
**zone events**: the engine reports zone entry/exit by area **name**, and the SDK matches that
name to a console zone of the selected floor to get the zone id it sends to the server
(`E3009` when a name has no match). If the floor the engine detects differs from the one you
set, `E3008` is logged. Calling it again while running switches floors — the session stays.

### Drawing the map

```kotlin
// floors() returns floors with image == null to keep the list light.
// Fetch the single floor you are drawing. If floor() or setFloorMap loaded this floor within the
// last 10 minutes (and no PlanChanged arrived since), it comes from cache; otherwise it is one request.
val floor = OneS1ght.floor(buildingId, floorId)

mapView.setBackground(
    floor.image,          // ByteArray? — PNG bytes
    minX = floor.minX, minY = floor.minY,
    maxX = floor.maxX, maxY = floor.maxY,
)
```

**Expected logs**

```
[I3001] Floor config loaded: 4 locators · 3 zones (floor 9f3a1c2e…) — building=B1 floor=9f3a1c2e locators=4 zones=3
```

If something is missing you get a code instead:

```
[E3003] No UWB session on floor — floor=9f3a1c2e
```

---

## Step 6: Start Positioning

```kotlin
val session = OneS1ght.floorSession()

session.onZoneEnter = ZoneListener { zone -> showCoupon(zone) }
session.onZoneExit  = ZoneListener { zone -> hideCoupon(zone) }
session.onZoneDwell = DwellListener { zone, seconds -> logDwell(zone, seconds) }
session.onPosition  = PositionListener { coord -> mapView.moveMarker(coord) }
session.onTriggers  = TriggersListener { zoneId, triggers -> handle(triggers) }
session.onFloorDetected = SessionFloorListener { floorId -> /* same value as Floor.id — setFloorMap that floor; null = lost */ }
session.onStopped   = SessionStoppedListener { reason ->
    // ENDED = you called end() · ENGINE_FAILED = the engine stopped and could not restart; call begin() again
    if (reason == FloorSession.StopReason.ENGINE_FAILED) showRestart()
}

session.begin()
…
OneS1ght.floorSession().end()
```

```java
// Java
FloorSession session = OneS1ght.floorSession();
session.setOnPosition(coord -> mapView.moveMarker(coord));
session.setOnZoneEnter(zone -> showCoupon(zone));

session.begin(new Callback<Void>() {
    @Override public void onSuccess(Void result) { /* positioning started */ }
    @Override public void onError(Throwable error) {
        // SdkError subclasses — check with instanceof
    }
});
```

`floorSession()` always returns the same instance — the UWB radio, positioning engine and
coordinate buffer are one per device, so multiple sessions would physically collide.

⚠️ **Call `begin()` after the permission is granted.** With UWB positioning, calling it without the permission does
not throw: the session starts but produces no positions, and `E2003` is logged. A
second `begin()` while that session is still running is ignored — so after the user grants
the permission, call `end()` first and then `begin()` again (with BLE positioning the session closes — see [BLE positioning](#ble-positioning)).

ℹ️ `begin(provider)` takes a custom positioning source. Zone callbacks (`onZoneEnter` · `onZoneExit` ·
`onZoneDwell`), `onFloorDetected` and `pause()`/`resume()` reach the session the same way for any provider —
through `PositioningProviderDelegate.onEmit` / `onFloorDetected` and `PositioningProvider.pause()`/`resume()`
(all optional, with default implementations). A custom provider only has to implement `delegate`, `start()`, `stop()`.

ℹ️ **Watching the positioning engine yourself (0.0.5+).** A map screen that needs the engine's
own state can create the built-in provider and pass it in — it is treated exactly like `begin()`
(same device check, zone listeners, debug log), and your hooks on the provider are kept:

```kotlin
if (UwbPositioningProvider.isSupported(context)) {
    val provider = UwbPositioningProvider(context)
    provider.onFloorDetected = FloorDetectedListener { floorId -> /* auto-select the floor */ }
    OneS1ght.floorSession().begin(provider)
    provider.latestPositionFlow.collect { position -> /* draw "me" */ }
}
```

`phase` · `isRunning` · `isPaused` · `latestPosition` · `detectedFloorId` · `measurementCount` · `log` are
available as getters and as `StateFlow`s (`…Flow`); Java apps use the getters plus `setOnChange(…)`.

### Pausing is not stopping

```kotlin
session.pause()      // stop showing/collecting — the engine keeps running
session.resume()     // resumes instantly — locators are not re-acquired
session.isPaused
```

| | `pause()` | `end()` |
|---|---|---|
| Position callbacks | stop | stop |
| Zone enter/exit | stop | stop |
| Upload to server | stop | flush, then stop |
| Engine · floor · locators | **kept** | released |
| Cost of coming back | instant | floor and locators found from scratch |

Use `pause()` for "stop showing my position for a moment". `end()` is for leaving the
space. Resuming clears the judgement state, so the first zone event after `resume()`
re-establishes where you are.

**Expected logs**

```
[I4001] Positioning started — visitor=v-20260928-001
[I4002] Positioning stopped — visitor=v-20260928-001
```

### BLE positioning

On devices that cannot use UWB (below Android 17, or no UWB chip), `begin()` positions with the BLE devices registered in
the console (**Space Studio** → **BLE** tab). If no usable device is registered, it throws `SdkError.OsVersionTooLow` (`E2001`) ·
`SdkError.DeviceNotSupported` (`E2002`) as before. Devices that can use UWB position over UWB even when BLE devices are registered.

| Item | BLE positioning |
|---|---|
| Floor | Finds the floor by the master device set for each floor and reports it through `onFloorDetected`. `null` when no registered device is heard for 20 seconds |
| Coordinates | Computed from the floor's radio map and the phone's motion sensors, delivered through `onPosition` — the same floor-local meters as UWB, `z` is 0, and the same coordinate keeps coming while the user stands still |
| Floor without a radio map | Floor only, no coordinates (`E3010`) |
| Zone events | Not delivered (`onZoneEnter` · `onZoneExit` · `onZoneDwell` · `onTriggers`) |
| `pause()` | Stops coordinates only — `resume()` continues right away |
| Background | Positioning stops and restarts when the app returns to the foreground (same as UWB) |
| Console changes | Changes to BLE devices · master · radio map apply without restarting the app |

**Your app requests the permissions itself.** On these devices `requestPermission(activity)` returns `UNSUPPORTED` without
a prompt and `deviceAvailability` answers for UWB, so do not block your positioning screens on either value.

| Permission | Applies to |
|---|---|
| `ACCESS_FINE_LOCATION` · `ACCESS_COARSE_LOCATION` | All versions |
| `BLUETOOTH_SCAN` | Android 12 and above |

```kotlin
private val blePermissions =
    registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result.isNotEmpty() && result.values.all { it }) startPositioning()   // all granted → begin()
    }

fun requestBlePermissions() {
    val permissions = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) permissions += Manifest.permission.BLUETOOTH_SCAN
    blePermissions.launch(permissions.toTypedArray())
}
```

If the BLE scan cannot start, the session closes after `begin()` has returned — `onStopped(ENGINE_FAILED)` arrives and
`E2003` (permission denied) · `E2004` (Bluetooth off) · `E2005` (device location services off) is logged. Fix the cause and call `begin()` again.

---

## API Reference

| Group | API |
|---|---|
| Setup | `initialize(context, sdkKey, baseUrl)` · `requestPermission(activity)` · `reset()` |
| Profile | `createProfile(attrs)` · `fetchProfile(id)` · `replaceProfile(id, attrs)` · `deleteProfile(id)` · `identify(profileId)` |
| Space | `buildings()` · `building(id)` · `floors(buildingId)` · `floor(b, f)` · `zones(b, f)` · `zone(b, f, z)` · `locators(b, f)` |
| Floor | `setFloorMap(floor, buildingId)` · `refreshZones()` |
| Positioning | `floorSession()` → `begin()` · `end()` · `pause()` · `resume()` · `isPaused` |
| Session callbacks | `onZoneEnter` · `onZoneExit` · `onZoneDwell` · `onPosition` · `onTriggers` · `onConfigChanged` · `onFloorDetected` · `onStopped` |
| Buffer | `uploadPendingPositions()` (upload now) · `discardPendingPositions()` (discard) |
| Status | `isInitialized` · `isDeviceAvailable` · `deviceAvailability` · `onDebugLog` · `setLanguage(code)` · `SDK_VERSION` |
| Console-provided values | `googleMapKey` |

⚠️ `discardPendingPositions()` **discards** buffered coordinates without sending. Use `uploadPendingPositions()` to upload.

ℹ️ **Renamed APIs (same as the iOS SDK).** The old names still compile and work, with a deprecation warning:
`permissions(activity)` → `requestPermission(activity)` · `getProfile` → `fetchProfile` · `putProfile` → `replaceProfile` ·
`send()` → `uploadPendingPositions()` · `empty()` → `discardPendingPositions()` · `ApiClient.DEFAULT_BASE_URL` → `OneS1ght.DEFAULT_BASE_URL`.

⚠️ SDK enums and sealed classes (`ConfigChange` · `SdkErrorCode` · `ZoneEvent` · `FloorSession.StopReason` · `PermissionStatus` ·
`DeviceAvailability` · `LogLevel`) can gain cases in a minor version — keep an `else` branch in `when`.

⚠️ `googleMapKey` is the only console value your app touches. The positioning license and
the space-service address are used inside the SDK only and are not exposed — your app
neither needs them nor has to manage them.

### Java and Kotlin

Every asynchronous public function is available two ways, under the same name:

- Kotlin: `suspend fun foo(...): T` — call it from a coroutine.
- Java: `fun foo(..., callback: Callback<T>)` — the callback runs on the main thread.
  When there is no return value, the callback type is `Callback<Void?>` (Java sees
  `Callback<Void>`), so you never have to handle `Unit.INSTANCE`.

ℹ️ If you call a Java callback variant on the main thread and the call finishes without
waiting on anything (for example an immediate `SdkError.NotInitialized`), the callback may
run **before the call returns**. Do not rely on code after the call running first.

Event callbacks (`onZoneEnter`, `onPosition`, …) are `fun interface` types, so both a
Kotlin lambda (`ZoneListener { zone -> … }`) and a Java lambda
(`session.setOnZoneEnter(zone -> …)`) work. `SdkError` and `ApiError` are `Exception`
subclasses, so Java code can branch on them with `instanceof`.

---

## Appendix

### How data flows

```
initialize ─→ begin ─→ [UWB coordinates] ─┬─→ onPosition            (your app)
                                           ├─→ buffer → server      (batched)
                                           └─→ zone judgement ─┬─→ onZoneEnter/Exit
                                                               └─→ server → onTriggers
```

`onZoneEnter` fires immediately from on-device judgement. `onTriggers` arrives after the
server responds — if the network is down you get the former but not the latter.

### Batching

| Trigger | Value |
|---|---|
| Count | 300 points |
| Interval | 60 seconds |
| Background | pause + flush |
| `end()` | flush remainder |

⚠️ UWB and BLE positioning are **foreground only** on Android. Positioning stops in the background and resumes
when you return — this is a platform limit, same as iOS.

⚠️ The buffer is in memory. Coordinates not yet uploaded are lost if the app is killed.

---

## Troubleshooting

Every failure carries a code. Include it when contacting support.

| Symptom | Codes | First check |
|---|---|---|
| App runs but no coordinates | `E3007` · `E2004` · `E2003` · `E4002` | Floor found over BLE (nearby devices allowed, Bluetooth on)? → locator placement |
| Zone events never fire | `E3009` · `E3004` | Floor set (`setFloorMap`)? Do console zone names match the installed areas? |
| Data lands on another floor | `E3008` | The floor set in the app vs. the floor the engine detected |
| Fails on specific devices | `E2001` · `E2002` | Android 17 / UWB DL-TDoA capable? If not, are BLE devices registered in the console? |
| BLE positioning closes right after `begin()` | `E2003` · `E2004` · `E2005` | Location · nearby devices permissions, Bluetooth and device location services on |
| BLE positioning reports the floor but no coordinates | `E3010` | The floor's radio map (Console Space Studio → BLE tab) |
| Permission prompt never returns | `E2003` | Denied once — guide to Settings |
| Started with Bluetooth off | `E2004` | Turn Bluetooth on in Quick Settings → start positioning again |
| 401 right after integration | `E1002` | Key status and environment (production/development) |
| Data missing in Console | `E5001` · `E5006` | Network → batching |

| Code | Meaning |
|---|---|
| `E1001` | SDK not initialized |
| `E1002` | Invalid or revoked SDK key |
| `E1003` | Positioning disabled for tenant |
| `E1004` | No profile attached |
| `E1007` | Positioning key unavailable from console — or the positioning engine rejected it (context `engine=1`·`engine=10`) |
| `E2001` | Android version too low |
| `E2002` | Device does not support UWB (or has no Bluetooth — context `engine=3 … unsupported`) |
| `E2003` | Positioning permission denied |
| `E2004` | Bluetooth is off |
| `E2005` | Device location services are off — BLE positioning cannot start |
| `E3001` | No building for `setFloorMap(floor)` (`SdkError.BuildingNotSet`) — `begin()` without a floor is normal and is not logged |
| `E3002` | No locators on floor |
| `E3003` | No UWB session on floor |
| `E3004` | No zones on floor |
| `E3006` | Locator lookup failed (map still renders) |
| `E3007` | Floor not detected over BLE within 20 s — also raised when the device rate-limits BLE scan starts (context `engine=13`; starting again after a moment clears it) |
| `E3008` | Engine floor differs from the floor set in the app |
| `E3009` | Engine area name matches no console zone — event not sent |
| `E3010` | No usable BLE radio map on the floor — floor only (context `reason`) |
| `E3011` | BLE device not verified — heard with the device name of a registered device but at an address other than its registered MAC (context `reason=mac_mismatch`). That signal is not used |
| `E4001` | UWB session failed |
| `E4002` | No position fix |
| `E4003` | Some locators not received — **WARN, positioning continues** |
| `E4004` | Zone judgement failed in the positioning engine |
| `E5001` | Network failure |
| `E5002` | Server error |
| `E5003` | Payload mismatch |
| `E5004` | Forbidden resource |
| `E5005` | Response decoding failed |
| `E5006` | Pending coordinates dropped |

Errors are also uploaded to the Console log analyzer, where tenant administrators can see
them without touching the app.

### Seeing SDK logs during development

```kotlin
OneS1ght.onDebugLog = DebugLogListener { level, message -> Log.d("OneS1ght", "[$level] $message") }
```

⚠️ Leave this unset in production.

---

## License

The OneS1ght SDK is proprietary software licensed to OneS1ght customers under their
service agreement with OneCheck Inc. See [LICENSE](LICENSE) for the full terms.
Third-party components bundled with or used by the SDK remain under their own licenses.

---

## Support

onesight-support@onecheck.co.kr
