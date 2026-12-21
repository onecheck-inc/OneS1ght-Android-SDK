# OneS1ght SDK — Android (Kotlin)

[English](README.md) | [한국어](README.ko.md) | **日本語**

📖 ドキュメント: https://docs.ones1ght.com/ja/developers/sdk/integration/android

屋内位置インテリジェンス SDK です。アプリに組み込むと UWB（DL-TDoA）屋内測位により
訪問・動線データを収集し、ゾーンの入場・退場・滞在イベントを端末上で直接受け取れます。
サーバー契約と測位の構造(エンジンが BLE でフロアを見つけ、ゾーンも自ら判定)は iOS SDK と同一で、
公開 API も(プラットフォームの制約による 2 点 — `Context`・`Activity` 引数 — と Android のみの `SdkError.BuildingNotSet` を
除き、[CHANGELOG](CHANGELOG.md) 参照)同じです。

---

## 動作要件

| 項目 | 要件 |
|---|---|
| UWB 測位 | **Android 17 (API 37) 以上** ・ UWB **DL-TDoA** 対応端末 ・ Bluetooth LE(フロア検出) |
| BLE 測位 | UWB を使えない端末(Android 8.0 以上) ・ Bluetooth LE ・ コンソールへの BLE デバイス登録 — [BLE 測位](#ble-測位) |
| 検証済み端末 | Google Pixel 10 Pro ・ Samsung Galaxy S25+ (SM-S936N, Android 17)。その他の機種は未検証です — 端末ごとに UWB チップの機能が異なるため、対象端末で測位できるか先に確認してください |
| パッケージ導入 | **Android 8.0 (API 26) 以上**(`minSdk 26`)。Android 17 未満や UWB 非搭載端末でもアプリは正常に動作し、測位は BLE で行うか(コンソールに BLE デバイスがある場合)無効になります(`OS_VERSION_TOO_LOW` / `E2001`) |
| ビルド環境 | アプリ: `compileSdk` 37 ・ JVM target **1.8 以上**(Java 8+)。SDK 自体は Java 17 でビルドしていますが、アプリが 17 に合わせる必要はありません |
| 言語 | Java 8+ / Kotlin 1.9+ のアプリで利用可能 |

SDK が実際に動作するには、キーと空間設定が先に用意されている必要があります。

| 事前準備 | 取得場所 |
|---|---|
| SDK キー (`ock_sdk_…`) | OneS1ght コンソール → **モバイル SDK** |
| 建物・フロア・ロケーターの設置 | 統合管理者(導入時に実施) |
| ゾーン | OneS1ght コンソール → **スペーススタジオ** |
| BLE デバイス・電波マップ (BLE 測位) | OneS1ght コンソール → **スペーススタジオ** → **BLE** タブ |

---

## Step 1: プロジェクト設定

アプリモジュールの `build.gradle.kts` に依存関係を追加します。

```kotlin
dependencies {
    implementation("com.ones1ght.sdk:android:0.0.14")
}
```

SDK は **Maven Central** で配布されています — リポジトリを別途追加する必要はありません。新しい
Android プロジェクトには最初から含まれています。含まれていない場合は `settings.gradle.kts` に
次の設定があることを確認してください。

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}
```

アプリモジュールの `minSdk` は **26 以上**であれば導入できます。UWB 測位は Android 17(API 37) 以上でのみ
動作します — それ未満では `deviceAvailability` が `OS_VERSION_TOO_LOW`、`requestPermission(activity)` は
ダイアログなしで `UNSUPPORTED` になり、`begin()` はコンソールに BLE デバイスが登録されていれば BLE で測位し([BLE 測位](#ble-測位))、
なければ `SdkError.OsVersionTooLow`(`E2001`)を throw します。初期化・空間取得・
プロフィールなどそれ以外の機能は、すべての対応 OS で動作します。

> 0.0.8 から更新する場合: 変更は不要です — 測位エンジンのみ更新されました(Galaxy S25+ の UWB セッション)。
> 0.0.7 から更新する場合: API の変更はありません。SDK が含める Gson の R8 ルールは測位エンジンのパッケージに限定されました —
> アプリ自身の Gson モデルがこのルールに頼っていた場合は、アプリに Gson ルールを直接置いてください(Gson 2.11+ は独自ルールを同梱)— [CHANGELOG](CHANGELOG.md)。
> 0.0.6 から更新する場合: **Breaking** — `ApiClient` のコンストラクタ・`IdentityStore`(とキー・バリューストア)・`SdkDefaults`・
> `MockPositioningProvider`・`ConfigChange.Companion` は非公開になり、`building(buildingId = …)` は `building(id = …)` です。
> 名前が変わった API(`permissions` → `requestPermission` など)は警告を出すだけでそのまま動作します — [CHANGELOG](CHANGELOG.md)。
> 0.0.5 から更新する場合: Bluetooth オフは `E2003`(測位権限の拒否)ではなく `E2004` として記録されます — `onDebugLog` で
> `E2003` によりオフを判定していた場合は `E2004` も確認してください。`SdkErrorCode` を `else` なしで分岐する `when` は
> `BLUETOOTH_OFF` の分岐を追加しないとコンパイルできません — [CHANGELOG](CHANGELOG.md)。
> 0.0.4 から更新する場合: 変更は不要です — 0.0.5 は API の追加のみです(アプリが測位 provider を直接
> 作成して状態を監視できるようになりました — [CHANGELOG](CHANGELOG.md))。
> 0.0.3 から更新する場合: 変更は不要です — アプリの `minSdk` を 26 以上の値に戻して構いません。
> 0.0.2 から更新する場合: `requestPermission(activity)` は
> `BLUETOOTH_SCAN` も一緒に要求し、`setFloorMap` は任意になりました — [CHANGELOG](CHANGELOG.md) 参照。
> 0.0.1 から更新する場合: 座標も変わっています(`co.onecheck.ones1ght:android` →
> `com.ones1ght.sdk:android`)。パッケージ名は同じです。

ライブラリ自身のマニフェストが `RANGING` ・ `BLUETOOTH_SCAN` ・ `ACCESS_FINE_LOCATION` ・
`ACCESS_COARSE_LOCATION` ・ `INTERNET` ・ `ACCESS_NETWORK_STATE` ・ `CHANGE_NETWORK_STATE` 権限と
Android 11 以下向けの `BLUETOOTH` ・ `BLUETOOTH_ADMIN` をアプリに自動的にマージします。アプリ側で個別に宣言する必要はありません。

---

## Step 2: SDK の初期化

アプリ起動時に 1 回呼び出します。キーを検証し、バックエンドへの到達を確認し、
テナント設定を受け取ります。

```kotlin
import co.onecheck.ones1ght.android.OneS1ght

try {
    OneS1ght.initialize(
        context = applicationContext,
        sdkKey = "ock_sdk_…",
    )
} catch (e: Exception) {
    // E1002(キー無効) ・ E1003(測位無効) ・ E5001(ネットワーク) など
}
```

```java
// Java
OneS1ght.initialize(context, "ock_sdk_…", new Callback<Void>() {
    @Override public void onSuccess(Void result) { /* 初期化完了 */ }
    @Override public void onError(Throwable error) { /* E1002 · E1003 · E5001 */ }
});
```

> アプリが渡すキーはこれ一つだけです。測位と地図に必要な残りのキーは**コンソールが
> 配信します** — アプリに埋め込む必要はなく、値を変更してもアプリを再配布する必要は
> ありません。統合管理者がコンソールで設定します。

⚠️ `initialize` は建物・フロアを**取得しません**。空間の選択は別ステップ(Step 5)です —
どのフロアを使うかはアプリだけが知っているためです。

**想定されるログ**

```
[I1001] verify passed (tenant: YOUR_TENANT) — tenant=YOUR_TENANT
```

### 端末の対応可否を先に確認

```kotlin
when (OneS1ght.deviceAvailability) {
    DeviceAvailability.AVAILABLE -> { }                        // UWB 測位
    else                         -> requestBlePermissions()    // BLE 測位 — 権限はアプリが取得(Step 6「BLE 測位」)
}
```

throw せず、ネットワークにもアクセスせず、待つこともありません。**`initialize` の後に**読んで
ください — UWB の確認には `initialize`(または `requestPermission(activity)`)が渡すアプリの Context が
必要です。それより前に読むと、Android 17 以上ではチップを確認できず `DEVICE_NOT_SUPPORTED` を返します
(`onDebugLog` に WARN が残ります)。Android 17 未満ではいつ読んでも `OS_VERSION_TOO_LOW` です。

端末に UWB チップがあるかを確認します。チップはあっても DL-TDoA に対応しない稀な端末は、
測位開始時に検出され `E2002` として記録されます。

⚠️ **UWB 測位を基準にした結果です。** `AVAILABLE` でなくても、コンソールに BLE デバイスが登録されていれば `begin()` は
BLE で測位します — この値で測位画面を塞がないでください。

---

## Step 3: 権限

Android は測位に必要な権限を一度に要求します — iOS のように位置情報の権限を
先に個別取得するステップはありません。

```kotlin
when (OneS1ght.requestPermission(activity)) {
    PermissionStatus.AUTHORIZED  -> { /* 測位開始可能 */ }
    PermissionStatus.DENIED      -> showSettingsGuide()      // 再要求は不可 — 設定アプリへ誘導
    PermissionStatus.UNSUPPORTED -> requestBlePermissions()     // UWB を使えない端末 — BLE 測位
    else                         -> showUnsupportedNotice()
}
```

```java
// Java
OneS1ght.requestPermission(activity, new Callback<PermissionStatus>() {
    @Override public void onSuccess(PermissionStatus status) {
        if (status == PermissionStatus.AUTHORIZED) { /* 開始可能 */ }
    }
    @Override public void onError(Throwable error) { }
});
```

`requestPermission(activity)` は `ActivityResultRegistry` を通じて `RANGING`(UWB) +
`ACCESS_FINE_LOCATION` + `BLUETOOTH_SCAN`(付近のデバイス — エンジンが BLE でフロアを検出します)を
まとめて要求するため、`onCreate` 以降であればいつ呼び出しても安全です。`ACCESS_COARSE_LOCATION`
も一緒に要求します — Android 12 以降は、おおよその位置情報を同時に要求しないと正確な位置情報を
選べないためです。

⚠️ 測位には**正確な**位置情報と**付近のデバイス**の権限が必要です。ユーザーが「おおよそ」を
選ぶか付近のデバイスを拒否すると、結果は `DENIED` です。

⚠️ `deviceAvailability != AVAILABLE` の場合、システムダイアログなしで即座に
`UNSUPPORTED` を返します — このような端末の BLE 測位の権限はアプリが自分で取得します([BLE 測位](#ble-測位))。3 つとも既に許可されている場合も、ダイアログなしで即座に
`AUTHORIZED` を返します。それ以外は 30 秒応答がないと `DENIED` として確定します。

⚠️ 一度拒否されると、システムは再度ダイアログを表示しません — アプリの設定画面へ
誘導してください。

### アプリに統合される権限

SDK のマニフェストが以下の権限を宣言しており、Gradle の**マニフェスト統合によってアプリに自動で追加されます** —
ご自身で追加する必要はありません。

| 権限 | 理由 |
|---|---|
| `INTERNET` · `ACCESS_NETWORK_STATE` · `CHANGE_NETWORK_STATE` | OneS1ght サーバー、測位エンジンのライセンス・ジオフェンス |
| `RANGING` | UWB 測位 (Android 17+) |
| `BLUETOOTH_SCAN` (`neverForLocation` なし) | エンジンが BLE スキャン結果からフロアを選びます ・ BLE 測位 (Android 12+) |
| `BLUETOOTH` · `BLUETOOTH_ADMIN` (`maxSdkVersion` 30) | BLE 測位 (Android 11 以下) |
| `ACCESS_FINE_LOCATION` · `ACCESS_COARSE_LOCATION` | 測位に必要な正確な位置情報 |

⚠️ 統合されるため、測位を開始しない画面しかなくても、アプリは位置情報・付近のデバイスを使うアプリとして扱われます
(Play Console の申告対象)。地図・ゾーン・プロフィールにのみ SDK を使い、**`begin()` を呼ばない**アプリであれば、
アプリの `AndroidManifest.xml` で測位権限を削除してください:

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

結果: `requestPermission(activity)` はダイアログなしで `DENIED` を返し(宣言していない権限は Android が要求しません)、
測位は開始できません — エンジンが停止し `E2003` が記録されます。初期化・地図・ゾーン・プロフィールはそのまま
動作します。`INTERNET` と 2 つのネットワーク状態の権限は SDK が使うため削除しないでください。結果は Android Studio →
`AndroidManifest.xml` → **Merged Manifest** タブで確認できます。

---

## Step 4: プロフィール

サーバーが `profileId` を発行します。**アプリで保存して再利用してください** —
訪問・動線データはこのキーに紐づきます。

```kotlin
// 初回のみ — 発行して保存(SharedPreferences など)
val profileId: String = savedProfileId ?: OneS1ght.createProfile(
    mapOf(
        "gender" to "F",
        "ageBand" to "20s",       // 正確な年齢ではなく年代
    ),
)

// 起動のたびに — 保存済みの値を紐づける
OneS1ght.identify(profileId)
```

貴社の会員 ID が OneS1ght に送られることはありません。送られるのは `profileId` のみで、
その対応関係は貴社のみが保持します。

⚠️ 年齢は**年代**で入力することを推奨します。性別・正確な年齢・関心事・動線が組み合わ
さると再識別の可能性が生じます。

`identify` は `initialize` の前後どちらで呼んでも構いません — `reset()` や別キーでの再初期化の
後も値はセッションに引き継がれます。

| 関数 | 用途 |
|---|---|
| `createProfile(attrs)` | 作成 — `profileId` を返す |
| `fetchProfile(id)` | 取得 |
| `replaceProfile(id, attrs)` | 属性の全置換 |
| `deleteProfile(id)` | 削除 |
| `identify(profileId)` | 紐づけ — 測位前に必須 |

---

## Step 5: 空間の選択(任意)

```kotlin
val buildings = OneS1ght.buildings()
val floors = OneS1ght.floors(buildings[0].id)

OneS1ght.setFloorMap(floors[0], buildingId = buildings[0].id)
```

測位エンジンは iOS と同じく BLE でフロアを自ら見つけます — フロアなしで `begin()` しても座標は
出力されます(正常な経路なのでサーバーには何も送らず、`onDebugLog` に INFO が一行だけ出ます)。20 秒以内にフロアが見つからないと
`E3007` が記録されます。

`setFloorMap` はそのフロアのロケーター・UWB セッション ID・ゾーンを取得します。**ゾーンイベント**を
使う場合は呼び出してください — エンジンはゾーンの入場・退場を領域の**名前**で報告し、SDK はその名前を
指定フロアのコンソールゾーンに照合してサーバーへ送るゾーン ID を得ます(一致する名前がなければ
`E3009`)。エンジンが検出したフロアが指定フロアと異なると `E3008` が記録されます。実行中に再度
呼び出すとフロアが切り替わり、セッションはそのまま維持されます。

### 地図の描画

```kotlin
// floors() は一覧を軽く保つため image が空です。
// 描画するフロアのみ単体で再取得します。10 分以内に floor()・setFloorMap でこのフロアを取得し、
// その後 PlanChanged がなければキャッシュから返り、そうでなければリクエストが 1 回発生します。
val floor = OneS1ght.floor(buildingId, floorId)

mapView.setBackground(
    floor.image,          // ByteArray? — PNG バイト
    minX = floor.minX, minY = floor.minY,
    maxX = floor.maxX, maxY = floor.maxY,
)
```

**想定されるログ**

```
[I3001] Floor config loaded: 4 locators · 3 zones (floor 9f3a1c2e…) — building=B1 floor=9f3a1c2e locators=4 zones=3
```

不足しているものがある場合はコードが代わりに出力されます。

```
[E3003] No UWB session on floor — floor=9f3a1c2e
```

---

## Step 6: 測位の開始

```kotlin
val session = OneS1ght.floorSession()

session.onZoneEnter = ZoneListener { zone -> showCoupon(zone) }
session.onZoneExit  = ZoneListener { zone -> hideCoupon(zone) }
session.onZoneDwell = DwellListener { zone, seconds -> logDwell(zone, seconds) }
session.onPosition  = PositionListener { coord -> mapView.moveMarker(coord) }
session.onTriggers  = TriggersListener { zoneId, triggers -> handle(triggers) }
session.onFloorDetected = SessionFloorListener { floorId -> /* Floor.id と同じ値 — そのフロアで setFloorMap。null = フロアを見失った */ }
session.onStopped   = SessionStoppedListener { reason ->
    // ENDED = アプリが end() · ENGINE_FAILED = エンジンが停止し再起動できず SDK が閉じた — begin() で再開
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
    @Override public void onSuccess(Void result) { /* 測位開始 */ }
    @Override public void onError(Throwable error) {
        // SdkError のサブクラス — instanceof で分岐
    }
});
```

`floorSession()` は常に同じインスタンスを返します — UWB 無線・測位エンジン・座標
バッファは端末ごとに 1 つのため、セッションが複数あると物理的に競合します。

⚠️ **`begin()` は権限を得てから呼んでください。** UWB 測位では権限なしで呼んでも `begin()` は throw
しません — セッションは始まりますが座標は出ず、`E2003` が残ります。そのセッションが動いて
いる間に再度呼んだ `begin()` は無視されるため、ユーザーが権限を許可した後は、まず `end()`
を呼んでから `begin()` を呼び直してください(BLE 測位ではセッションが閉じます — [BLE 測位](#ble-測位))。

ℹ️ `begin(provider)` はカスタム測位ソースを受け取ります。ゾーンコールバック(`onZoneEnter` ・ `onZoneExit` ・ `onZoneDwell`)・
`onFloorDetected`・`pause()`/`resume()` はどの provider でも同じ経路でセッションに届きます —
`PositioningProviderDelegate.onEmit` / `onFloorDetected` と `PositioningProvider.pause()`/`resume()`(すべて任意、既定実装あり)。
カスタム provider は `delegate`・`start()`・`stop()` だけを実装すれば十分です。

ℹ️ **測位エンジンの状態を直接見る(0.0.5~)。** 地図画面のようにエンジンの状態が必要な場合は、内蔵
provider を直接作成して渡せます — `begin()` と同じ扱いになり(同じ端末チェック・ゾーンリスナー・デバッグログ)、
provider に設定したアプリのフックはそのまま残ります:

```kotlin
if (UwbPositioningProvider.isSupported(context)) {
    val provider = UwbPositioningProvider(context)
    provider.onFloorDetected = FloorDetectedListener { floorId -> /* フロアの自動選択 */ }
    OneS1ght.floorSession().begin(provider)
    provider.latestPositionFlow.collect { position -> /* 現在地を描く */ }
}
```

`phase` ・ `isRunning` ・ `isPaused` ・ `latestPosition` ・ `detectedFloorId` ・ `measurementCount` ・ `log` は
ゲッターと `StateFlow`(`…Flow`)の両方で提供されます。Java アプリはゲッターと `setOnChange(…)` を使います。

### 一時停止は終了ではありません

```kotlin
session.pause()      // 座標表示・送信・ゾーン判定のみ停止(エンジンは動き続ける)
session.resume()     // 即座に再開 — ロケーターは再取得しない
session.isPaused
```

| | `pause()` | `end()` |
|---|---|---|
| 位置コールバック | 停止 | 停止 |
| ゾーン入場/退場 | 停止 | 停止 |
| サーバー送信 | 停止 | 残りを送信後に停止 |
| エンジン・フロア・ロケーター | **維持** | 解放 |
| 復帰コスト | 即座 | フロアとロケーターを最初から再取得 |

「一時的に自分の位置表示を止める」には `pause()` を、空間を離れるときは `end()` を
使います。再開すると判定状態がリセットされるため、`resume()` 後の最初のゾーン
イベントは現在位置を改めて確定します。

**想定されるログ**

```
[I4001] Positioning started — visitor=v-20260928-001
[I4002] Positioning stopped — visitor=v-20260928-001
```

### BLE 測位

UWB を使えない端末(Android 17 未満、または UWB チップなし)では、`begin()` はコンソール(**スペーススタジオ** → **BLE** タブ)に
登録された BLE デバイスで測位します。使える登録デバイスがなければ、従来どおり `SdkError.OsVersionTooLow`(`E2001`) ・
`SdkError.DeviceNotSupported`(`E2002`)を throw します。UWB を使える端末は、BLE デバイスが登録されていても UWB で測位します。

| 項目 | BLE 測位 |
|---|---|
| フロア | フロアごとに指定したマスターデバイスを基準にフロアを見つけ、`onFloorDetected` で通知。登録デバイスが 20 秒間受信されないと `null` |
| 座標 | そのフロアの電波マップとスマートフォンのモーションセンサーで計算し `onPosition` へ — UWB と同じフロアローカルのメートル、`z` は 0、立ち止まっている間も同じ座標が続けて届く |
| 電波マップのないフロア | フロアのみ通知し、座標はなし(`E3010`) |
| ゾーンイベント | 発生しない(`onZoneEnter` ・ `onZoneExit` ・ `onZoneDwell` ・ `onTriggers`) |
| `pause()` | 座標のみ停止 — `resume()` ですぐに再開 |
| バックグラウンド | 測位を停止し、フォアグラウンドに戻ると再開(UWB と同じ) |
| コンソールの変更 | BLE デバイス ・ マスター ・ 電波マップを変更すると、アプリを再起動しなくても反映 |

権限は**アプリが自分で**取得します。このような端末では `requestPermission(activity)` はダイアログなしで `UNSUPPORTED` を返し、
`deviceAvailability` も UWB を基準にした結果なので、この 2 つの値で測位画面を塞がないでください。

| 権限 | 対象 |
|---|---|
| `ACCESS_FINE_LOCATION` · `ACCESS_COARSE_LOCATION` | すべてのバージョン |
| `BLUETOOTH_SCAN` | Android 12 以上 |

```kotlin
private val blePermissions =
    registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result.isNotEmpty() && result.values.all { it }) startPositioning()   // すべて許可 → begin()
    }

fun requestBlePermissions() {
    val permissions = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) permissions += Manifest.permission.BLUETOOTH_SCAN
    blePermissions.launch(permissions.toTypedArray())
}
```

`begin()` が戻った後に BLE スキャンを開始できないと、セッションを閉じます — `onStopped(ENGINE_FAILED)` が届き、権限拒否
`E2003` ・ Bluetooth オフ `E2004` ・ 端末の位置情報サービスオフ `E2005` が記録されます。原因を解消してから `begin()` を呼び直してください。

---

## 主な API

| 区分 | API |
|---|---|
| 初期化 | `initialize(context, sdkKey, baseUrl)` · `requestPermission(activity)` · `reset()` |
| プロフィール | `createProfile(attrs)` · `fetchProfile(id)` · `replaceProfile(id, attrs)` · `deleteProfile(id)` · `identify(profileId)` |
| 空間取得 | `buildings()` · `building(id)` · `floors(buildingId)` · `floor(b, f)` · `zones(b, f)` · `zone(b, f, z)` · `locators(b, f)` |
| フロア指定 | `setFloorMap(floor, buildingId)` · `refreshZones()` |
| 測位 | `floorSession()` → `begin()` · `end()` · `pause()` · `resume()` · `isPaused` |
| セッションコールバック | `onZoneEnter` · `onZoneExit` · `onZoneDwell` · `onPosition` · `onTriggers` · `onConfigChanged` · `onFloorDetected` · `onStopped` |
| バッファ | `uploadPendingPositions()`(送信) · `discardPendingPositions()`(破棄) |
| 状態 | `isInitialized` · `isDeviceAvailable` · `deviceAvailability` · `onDebugLog` · `setLanguage(code)` · `SDK_VERSION` |
| コンソール提供値 | `googleMapKey` |

⚠️ `discardPendingPositions()` はバッファ内の座標を**送信せずに破棄します。** 送信は `uploadPendingPositions()` です。

ℹ️ **名前が変わった API(iOS SDK と同じ)。** 旧名も警告を出すだけでそのままコンパイル・動作します:
`permissions(activity)` → `requestPermission(activity)` · `getProfile` → `fetchProfile` · `putProfile` → `replaceProfile` ·
`send()` → `uploadPendingPositions()` · `empty()` → `discardPendingPositions()` · `ApiClient.DEFAULT_BASE_URL` → `OneS1ght.DEFAULT_BASE_URL`.

⚠️ SDK の enum・sealed class(`ConfigChange` · `SdkErrorCode` · `ZoneEvent` · `FloorSession.StopReason` · `PermissionStatus` ·
`DeviceAvailability` · `LogLevel`)はマイナー版でケースが増えることがあります — `when` には `else` を置いてください。

⚠️ アプリが直接扱うコンソール値は `googleMapKey` の一つだけです。測位ライセンスと
空間サービスのアドレスは SDK 内部でのみ使用し、外部には公開しません。

### Java と Kotlin

すべての非同期公開関数は同じ名前で 2 通り用意されています。

- Kotlin: `suspend fun foo(...): T` — コルーチンから呼び出します。
- Java: `fun foo(..., callback: Callback<T>)` — コールバックはメインスレッドで
  呼ばれます。戻り値がない場合は `Callback<Void?>`(Java では `Callback<Void>`)を
  使うため、`Unit.INSTANCE` を扱う必要はありません。

ℹ️ Java のコールバック版をメインスレッドで呼び、その呼び出しが何も待たずに終わる場合
(例: 即座に発生する `SdkError.NotInitialized`)、コールバックは**呼び出しが戻る前に**
呼ばれることがあります。呼び出しの次の行が先に実行されると仮定しないでください。

イベントコールバック(`onZoneEnter`、`onPosition` など)は `fun interface` のため、
Kotlin の SAM 変換(`ZoneListener { zone -> … }`)と Java のラムダ
(`session.setOnZoneEnter(zone -> …)`)のどちらも自然に使えます。`SdkError`・
`ApiError` は `Exception` のサブクラスなので、Java で `instanceof` により分岐
できます。

---

## 付録

### データの流れ

```
initialize ─→ begin ─→ [UWB 座標] ─┬─→ onPosition            (アプリ)
                                    ├─→ バッファ → サーバー   (バッチ)
                                    └─→ ゾーン判定 ─┬─→ onZoneEnter/Exit
                                                    └─→ サーバー → onTriggers
```

`onZoneEnter` は端末上の判定直後に発火します。`onTriggers` はサーバー応答後に届くため、
ネットワークが切断されている場合は前者のみ届きます。

### バッチ送信

| トリガー | 値 |
|---|---|
| 件数 | 300 件 |
| 間隔 | 60 秒 |
| バックグラウンド移行 | 測位停止 + 残りを送信 |
| `end()` | 残りを送信 |

⚠️ Android の UWB ・ BLE 測位も**フォアグラウンド専用**です。バックグラウンドでは測位が停止し、
復帰時に再開されます — iOS と同じプラットフォームの制約です。

⚠️ バッファはメモリ上にあります。アプリが強制終了されると未送信の座標は失われます。

---

## トラブルシューティング

すべての失敗にはコードが付きます。お問い合わせの際に併せてお知らせください。

| 症状 | コード | 最初に確認すること |
|---|---|---|
| アプリは動くが座標が出ない | `E3007` · `E2004` · `E2003` · `E4002` | BLE でフロアを検出できたか(付近のデバイス許可・Bluetooth オン) → ロケーター配置 |
| ゾーンイベントが発火しない | `E3009` · `E3004` | フロア指定(`setFloorMap`)の有無、コンソールのゾーン名が現場の領域と一致するか |
| データが別のフロアに記録される | `E3008` | アプリで指定したフロアとエンジンが検出したフロア |
| 特定の端末でのみ動作しない | `E2001` · `E2002` | Android 17 / UWB DL-TDoA 対応端末か、そうでなければコンソールに BLE デバイスが登録されているか |
| BLE 測位が `begin()` 直後に閉じる | `E2003` · `E2004` · `E2005` | 位置情報 ・ 付近のデバイスの権限、Bluetooth ・ 端末の位置情報サービスがオンか |
| BLE 測位でフロアだけ出て座標が出ない | `E3010` | そのフロアの電波マップ(コンソールのスペーススタジオ → BLE タブ) |
| 権限ダイアログが再表示されない | `E2003` | 既に拒否済み — 設定アプリへ誘導 |
| Bluetooth オフのまま開始した | `E2004` | クイック設定で Bluetooth をオン → 測位を再開始 |
| 連携直後に 401 | `E1002` | キーの状態・環境(production/development) |
| コンソールにデータが表示されない | `E5001` · `E5006` | ネットワーク → バッチ間隔 |

| コード | 意味 |
|---|---|
| `E1001` | SDK が未初期化 |
| `E1002` | SDK キーが無効または失効 |
| `E1003` | テナントで測位が無効 |
| `E1004` | プロフィール未連携 |
| `E1007` | コンソールから測位キーを取得できない — または測位エンジンがそのキーを拒否(文脈 `engine=1`·`engine=10`) |
| `E2001` | Android バージョン不足 |
| `E2002` | UWB 非対応端末(Bluetooth のない端末を含む — 文脈 `engine=3 … unsupported`) |
| `E2003` | 測位権限が拒否された |
| `E2004` | Bluetooth がオフ |
| `E2005` | 端末の位置情報サービスがオフ — BLE 測位を開始できない |
| `E3001` | `setFloorMap(floor)` の建物がない(`SdkError.BuildingNotSet`) — フロアなしの `begin()` は正常なので記録されない |
| `E3002` | フロアにロケーターがない |
| `E3003` | フロアに UWB セッションがない |
| `E3004` | フロアにゾーンがない |
| `E3006` | ロケーター取得失敗(地図は正常) |
| `E3007` | 20 秒以内に BLE でフロアを検出できない — 端末が BLE スキャン開始回数を制限した場合にも記録(コンテキスト `engine=13`、少し待って再開すると解消) |
| `E3008` | エンジンが検出したフロアがアプリで指定したフロアと異なる |
| `E3009` | エンジンの領域名に一致するコンソールゾーンがない — イベントを送らない |
| `E3010` | フロアに使える BLE 電波マップがない — フロアのみ通知(コンテキスト `reason`) |
| `E3011` | BLE デバイスを確認できない — 登録デバイスと同じデバイス名で、登録 MAC と異なるアドレスから受信(コンテキスト `reason=mac_mismatch`)。その信号は使わない |
| `E4001` | UWB セッション失敗 |
| `E4002` | 座標が算出されない |
| `E4003` | 一部のロケーターが受信できない — **WARN、測位は継続します** |
| `E4004` | 測位エンジンのゾーン判定失敗 |
| `E5001` | ネットワーク失敗 |
| `E5002` | サーバーエラー |
| `E5003` | リクエスト形式の不一致 |
| `E5004` | 権限のないリソースへのアクセス |
| `E5005` | レスポンスの解析失敗 |
| `E5006` | 未送信の座標が失われた |

エラーはコンソールのログ分析にも送られるため、テナント管理者はアプリを介さずに確認
できます。

### 開発中に SDK ログを見る

```kotlin
OneS1ght.onDebugLog = DebugLogListener { level, message -> Log.d("OneS1ght", "[$level] $message") }
```

⚠️ 本番環境では登録しないことを推奨します。

---

## ライセンス

OneS1ght SDK は、OneCheck Inc. とサービス契約を締結した OneS1ght のお客様に使用が許諾される
プロプライエタリソフトウェアです。全文は [LICENSE](LICENSE) をご覧ください。SDK に同梱される、
または SDK が利用するサードパーティ製コンポーネントは、それぞれのライセンスに従います。

---

## お問い合わせ

onesight-support@onecheck.co.kr
