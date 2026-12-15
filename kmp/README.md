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

* **Control**: the box in one word (Closed, Open, Part open, Opening ·
  raising the roof, …), Roof (where the roof is, the auto-stop countdown and
  the roof-up drive current), Limits (each end: clear, pressed or blocked),
  Activity, and **Close / STOP / Open**, pinned to the bottom on phones
  ([`specs/005-open-close-stop`](specs/005-open-close-stop/spec.md)):
  * **Open** raises the roof until current sensing sees the top, then turns
    the stepper clockwise until its GPIO11 switch stops it.
  * **Close** turns the stepper counter-clockwise until its GPIO10 park switch
    stops it, then retracts the roof to the GPIO9 down switch.
  * **STOP** stops both motors and cancels the sequence. Open or Close again
    carries on from wherever the box stopped.

  The app runs the sequence one dock command at a time. If a step ends short
  of its switch (the up-timer, a refusal, another client), the sequence stops
  and the Activity log says why. Backgrounding the app, losing the link, or any
  manual command cancels it; the dock's dead-man stops the motor.
* **Manual controls** (Settings → Open manual controls): the step-by-step
  buttons for recovery and testing: Retract / STOP / Extend, Stepper (Counter /
  Off / Clockwise) and Speed, with the rules below.

There is **no position control**: the firmware dropped it. The roof runs
until its down switch (GPIO9) or, going up, until the drive current drops at
the top, with a timer as the fallback. The app only shows an end the dock has
confirmed. Between the two it says the position is unknown. Buttons the dock
would refuse are greyed out with the reason: a pressed or blocked switch, or
the interlock (actuator *or* stepper, never both). That is advisory. The dock
decides, and STOP is never disabled. The rules are in
`client/.../DockControls.kt` and are unit tested. The spec is in
[`specs/001-limits-and-current-sense`](specs/001-limits-and-current-sense/spec.md).

**Open and close safely.** Two more rules keep the stepper and the roof out
of each other's way ([`specs/004-open-close-interlock`](specs/004-open-close-interlock/spec.md),
with the state diagram and the table of live buttons):

* CW and CCW work only with the roof at the top, as the dock's current
  sensing detected it. While the roof is down, moving or stopped part way,
  they are greyed: "Open the roof fully first".
* Retract works only while the stepper is parked at its counter-clockwise
  switch (GPIO10). Otherwise: "Park the stepper first".
* Before the first status, only Extend and STOP are offered.

These are the Manual page's rules. Open and Close follow the same order by
construction, and the dock refuses anything else.

Dock firmware spec 007 enforces the same rules for every client and keeps
"roof up" across a reboot, so a reboot with the stepper out cannot lock the
box. On older firmware these buttons are the only guard.
* **Connect**: Wi-Fi (an address) or Bluetooth (paired docks, and Find docks
  to pair a new one). The choice is remembered. Over Wi-Fi there is no key
  field: the dock's HTTP signing is off in the current firmware. If a dock
  refuses a request (signing back on, or a key it no longer accepts), Connect
  stays on the screen and shows the device key panel: press BOOT, join the
  dock's own Wi-Fi, tap Pair; or enter the key from the serial console (`K`).
  The key is kept in memory while the app runs
  ([`specs/003-wifi-key-on-demand`](specs/003-wifi-key-on-demand/spec.md)).
* **Settings** (gear, top right): connection details and Disconnect, Dock Wi-Fi
  (scan and join; over Bluetooth, join only), motor readings with the decay toggle, Manual controls, and Appearance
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
stepper starts parked at its CCW switch, with a switch at each end. It applies
the open/close interlock like firmware 007. `--auth` makes it require signed
requests (with `--pairing`, `/api/pair` hands out its key) to try the Wi-Fi key
panel. To reach other states:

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

* The dock bonds a phone only while its pairing window is open, shows status
  only to a bonded phone, and drops a link that sends no signed write for
  10 s (dock firmware spec 006). If the dock answers a status read with
  "not permitted", it no longer has a bond for this phone: the app stops
  writing (STOP still goes) and asks for BOOT and Pair again.

Known limits:

* Each heartbeat moves the nonce mark, so NVS commits about every 100 s
  while connected.
* The status JSON is longer than one packet. Older dock firmware rendered it
  afresh for each piece, so a read could mix two moments; firmware spec 005
  serves one snapshot. The app still re-reads when the result does not parse.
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
