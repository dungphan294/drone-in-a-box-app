# Dock remote

A remote control for the drone-in-a-box dock, built with Compose Multiplatform.
One shared UI runs on **Android, iOS, desktop (macOS/Windows/Linux) and the
web**. It reaches the dock over **Wi-Fi** (below) or, on Android and iOS,
over **Bluetooth** (see [Bluetooth](#bluetooth)). Over Wi-Fi it talks to the
dock's own webserver (`firmware/drone_box/components/webserver` in
drone-in-a-box), the same API the board's built-in page uses:

| Endpoint | Used for |
| --- | --- |
| `GET /api/status` | polled every 400 ms. **This poll is the dead-man switch.** |
| `POST /api/cmd?c=X` | Extend `e` (roof up), Retract `r` (roof down), STOP `s` (both motors), stepper clockwise `c` / counter `w` / off `f`, speed `5 7 9 0`, decay `d` |
| `GET /api/net` | where the dock is on the network |
| `GET /api/scan`, `POST /api/wifi` | find and join a hotspot, from Settings |
| `GET /api/pair`, `GET /api/nonce` | the device key and signing, for when the dock's auth check is back on |

## Screens

* **Control**: Roof (where the roof is, the auto-stop countdown and the
  roof-up drive current), Stepper (Counter / Off / Clockwise), Speed, Limits
  (each end: clear, pressed or blocked), Activity, and Retract / STOP / Extend
  pinned to the bottom on phones.

There is **no position control**: the firmware dropped it. The roof runs
until its down switch (GPIO9) or, going up, until the drive current drops at
the top, with a timer as the fallback. The app only shows an end the dock has
confirmed. Between the two it says the position is unknown. Buttons the dock
would refuse are greyed out with the reason: a pressed or blocked switch, or
the interlock (actuator *or* stepper, never both). That is advisory. The dock
decides, and STOP is never disabled. The rules are in
`client/.../DockControls.kt` and are unit tested. The spec is in
[`specs/001-limits-and-current-sense`](specs/001-limits-and-current-sense/spec.md).
* **Connect**: Wi-Fi (an address, optional key) or Bluetooth (paired docks,
  and Find docks to pair a new one). The choice is remembered.
* **Settings** (gear, top right): connection details and Disconnect, Dock Wi-Fi
  (scan and join; over Bluetooth, join only), motor readings with the decay toggle, and Appearance
  (System, Light or Dark, remembered between launches). STOP stays pinned here
  too, and the dead-man poll keeps running while Settings is open.

## Layout

| Module | What it holds |
| --- | --- |
| [`wire`](./wire) | canonical form, HMAC, BLE framing. No dependencies; pinned by shared test vectors |
| [`client`](./client) | `DockLink`, the one interface the app uses; `DockClient` (HTTP, a Ktor engine per platform) and `BleDockLink` (Bluetooth, over Kable) implement it |
| [`shared`](./shared) | the app: `DockSession` (polling, commands, scan, Wi-Fi join) and the Compose screens |
| [`androidApp`](./androidApp), [`desktopApp`](./desktopApp), [`webApp`](./webApp), [`iosApp`](./iosApp) | thin entry points that host `App()` |

`iosApp/DockApp` is the earlier SwiftUI diagnostic screen over the `DockKit`
framework. It is kept, but `iosApp/iosApp` is the app that matches the others.

## Running

Join the dock's Wi-Fi (`drone-in-a-box`), or a network the dock has joined.
The app connects to `192.168.4.1` by default; `dock.local` works when you
share a network with the dock.

```bash
./gradlew :androidApp:installDebug
```

```bash
./gradlew :desktopApp:run
```

```bash
DOCK_URL=http://192.168.4.1 ./gradlew :webApp:wasmJsBrowserDevelopmentRun
```

iOS: open `iosApp/iosApp.xcodeproj` in Xcode and run the `iosApp` scheme.

### Without the board

`tools/mock_dock.py` copies the firmware's API, its timings and its dead-man,
using only the Python standard library:

```bash
python3 tools/mock_dock.py
```

It simulates the mechanism, so the ends come by themselves: the roof starts at
its down switch, takes 9 s to go up and stops on the current drop, and the
stepper has a switch at each end. To reach other states:

```bash
curl -X POST "localhost:8000/mock/press?sw=cw"     # hold a switch: actuator, ccw or cw
curl -X POST "localhost:8000/mock/release?sw=cw"
curl -X POST localhost:8000/mock/fault             # driver fault (IS high)
```

Then point the app at it: `localhost:8000` from desktop or the iOS simulator,
`10.0.2.2:8000` from the Android emulator. For the browser, run the web app
with `DOCK_URL=http://localhost:8000`.

## Platform notes

* **Web.** The dock sends no CORS headers, so a browser can only read its
  answers from the same origin. The dev server proxies `/api` to `DOCK_URL`
  (see `webApp/webpack.config.d/dock-proxy.js`), and the app defaults to the
  page's own origin. To use the web app against a dock directly, serve the
  built bundle from the dock, or add CORS to the firmware.
* **Android 17.** The app targets SDK 37, so it needs `ACCESS_LOCAL_NETWORK`
  to reach any LAN address. The app asks for it at launch. Without it, every
  poll times out silently.
* **iOS.** `NSAllowsLocalNetworking` lets plain HTTP through ATS. iOS asks
  for local-network access the first time the app connects, and for Bluetooth
  the first time it looks for docks (`NSBluetoothAlwaysUsageDescription`).
* **Android Bluetooth.** Android 12+ asks for Nearby devices
  (`BLUETOOTH_SCAN` with `neverForLocation`, plus `BLUETOOTH_CONNECT`).
  Android 8–11 needs location instead. All of these are requested at launch.
* **Backgrounding stops the poll**, and so, by design, the dock stops both
  motors about 1.5 s later.

## Bluetooth

Android and iOS can drive the dock with no Wi-Fi at all, so the phone keeps
its mobile data. The firmware's BLE service (`components/ble_link`) always
checks signatures, so Bluetooth needs the device key. The spec is in
[`specs/002-ble-transport`](specs/002-ble-transport/spec.md).

1. **Pair once.** Press BOOT on the dock (the pairing window opens for 60 s).
   In the app, choose Bluetooth, tap Find docks, then Pair on `dock-xxxx`.
   Accept the phone's pairing prompt. The app reads the key and keeps it per
   dock in the Android Keystore or the iOS Keychain. It is never in plain
   preferences.
2. **Reconnect** from Paired docks on any later day. No BOOT press needed.
3. **Forget** deletes the key and everything else the app knows about that
   dock. To pair it again, also remove it in the phone's Bluetooth settings.

How it works, briefly:

* Every 400 ms the app sends a signed no-op (byte `0x00`) and then reads
  status. Over BLE only a signed *write* pets the dock's dead-man; a read
  does not. Backgrounding the app stops this, and so the dock stops the
  motors, the same as over Wi-Fi.
* There is no nonce endpoint over BLE. The app keeps the last nonce each dock
  accepted and restarts 257 past it, which clears the jump the dock makes on
  reboot. With nothing stored, or after a refusal, it guesses higher in
  growing steps until one lands. The command itself is the guess, and only the
  accepted one acts. See `client/.../ble/BleNonce.kt`.
* Status is read, not taken from notifications. The dock only notifies after
  a command, and cuts the notification at the MTU.

Known limits, each a candidate firmware change:

* Each heartbeat prints `BLE: ignored byte 0x00` on the dock's console and
  moves the nonce mark, so NVS commits about every 100 s while connected.
* The status JSON is longer than one packet, and the dock renders it afresh
  for each piece. A read can mix two moments. The app re-reads when the result
  does not parse.
* A refused signature comes back as ATT `0x80`, an application error (dock
  firmware spec 005). Older firmware answered `0x05` "insufficient
  authentication", which made iOS start a pairing on every refusal and
  stalled the link after a dock reboot. The app accepts both.
* Desktop and the browser builds have no Bluetooth. Their connect screen says
  so.

## Tests

```bash
./gradlew :wire:allTests :client:jvmTest :shared:jvmTest
```
