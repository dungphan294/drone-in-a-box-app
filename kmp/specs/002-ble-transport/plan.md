# Plan: Bluetooth (BLE) transport in the app

**Spec:** ./spec.md
**Status:** Implemented (see "Changes during implementation")

## Approach

Put a `DockLink` interface between `DockSession` and the wire.

- `DockClient` (HTTP) implements it unchanged.
- A new `BleDockLink` implements it over a tiny `GattPort` abstraction: connect, read, write with response.

Everything that can be got wrong by reasoning lives in plain common code and is tested against a fake `GattPort`, with no radio:

- framing;
- nonce selection and probing;
- serialising writes so nonces arrive in order;
- the heartbeat + read tick;
- error classification.

Only the thin Kable adapter (`KableCentral`, `KableGattPort`) touches Bluetooth. This is the same split as `DockCrypto` (pure, tested) versus the platform.

Ruled out:
- **Subscribing to status notify.** The firmware truncates it at 253 B and only sends it after a command write, so it carries nothing that a read after each write doesn't.
- **Per-platform `expect` BLE code.** Kable covers both platforms from common code (user decision).

## Architecture / components

```
client/commonMain
  DockLink.kt          NEW  interface DockLink + enum LinkKind; DockClient : DockLink
  ble/GattPort.kt      NEW  interface GattPort, BleRefused/BleAuthRefused/BleUnavailable
  ble/BleNonce.kt      NEW  pure nonce policy (start, probe sequence, floor)
  ble/BleDockLink.kt   NEW  DockLink over GattPort: mutex-serialised signed writes,
                            heartbeat+read tick, probe-on-refusal, provision
  ble/BleCentral.kt    NEW  interface BleCentral (scan, open) + data class BleDock(id, name, rssi);
                            readPairingKey(port); expect fun platformBle(): BleCentral?
  ble/KableCentral.kt  NEW  Kable implementation (commonMain: Kable publishes every target)
client/{android,ios}Main   actual platformBle() = KableCentral
client/{jvm,js,wasmJs}Main actual platformBle() = null
client/commonTest
  BleDockLinkTest.kt   NEW  fake GattPort that implements the dock's nonce window
shared/commonMain
  DockSession.kt       takes DockLink; net/scan only when link supports them; state.link kind
  KeyStore.kt          NEW  interface DockKeys (key per dock); KnownDocks (names + last nonce, prefs)
                            expect fun platformDockKeys(): DockKeys
  BleConnect.kt        NEW  BleConnector (pair / connect / forget, no UI) + BluetoothPane
  ConnectScreen.kt     Wi-Fi | Bluetooth segmented choice; Bluetooth pane: remembered docks,
                            Find docks list, Pair / Connect / Forget, BOOT hint
  ControlScreen.kt     transport pill in the top bar
  SettingsScreen.kt    Wi-Fi panel: hide Scan when !link.canScan; Join uses link.joinWifi
  App.kt               builds the session from either link
shared/androidMain     AndroidKeystore-backed DockKeys
shared/iosMain         Keychain-backed DockKeys (Security framework)
shared/{jvm,js,wasmJs}Main  in-memory DockKeys
androidApp             manifest permissions; MainActivity requests scan/connect at launch
iosApp/iosApp/Info.plist  NSBluetoothAlwaysUsageDescription
```

## Data model / interfaces

```kotlin
enum class LinkKind { Wifi, Bluetooth }

interface DockLink {
    val kind: LinkKind
    val canScan: Boolean                 // Wi-Fi scan needs /api/scan; BLE has none
    suspend fun status(): DockStatus     // BLE: heartbeat write, then read -- the liveness tick
    suspend fun send(command: Char): DockStatus
    suspend fun net(): DockNet?          // null over BLE
    suspend fun scan(): List<DockNetwork>
    suspend fun joinWifi(ssid: String, password: String)
    fun close()
}

interface GattPort {
    suspend fun connect()                                  // idempotent
    suspend fun read(characteristic: String): ByteArray    // DockGatt UUID strings
    suspend fun write(characteristic: String, value: ByteArray)   // with response
    fun close()
}
class BleAuthRefused : Exception      // ATT 0x80 (firmware spec 005) / 0x05 (older) / 0x89(137)
class BleReadRefused : Exception      // ATT 0x02: pairing window closed
```

**Nonce policy** (`NonceCursor` in `BleNonce.kt`, superseding the fixed probe list first planned):

- Keep a `floor` (the highest nonce known to be at or below the dock's mark) and a `gap`.
- The next guess is `floor + gap`.
- On accept: floor = n, gap = 1.
- On refusal: floor = n, and gap grows 256, ×4, … capped at 999 999.
- On no answer: in step, treat it as accepted; while probing, retry the same n.
- Start: `stored + 257`, or 1 with nothing stored.
- Give up after 64 refusals in a row.
- The cursor lives as long as the link, so a probe spans ticks.

**Write path** (`BleDockLink.signed(char, frame)`), under a `Mutex`:

1. Write the real frame at `cursor.next()`.
2. If it is refused, step the cursor and write again.
3. If the cursor gives up, throw `DockUnauthorized`, which the session already reports as "Pair again".

The mutex keeps nonces in arrival order when STOP races a heartbeat; STOP waits at most for the one write in flight.

`status()` is `signedWrite(COMMAND, [0x00])`, then `read(STATUS)` and decode. `send(c)` is `signedWrite(COMMAND, [c])`, then read and decode. Decoding uses the same `Json { ignoreUnknownKeys = true }` as HTTP.

**Keys:**

```kotlin
interface DockKeys { fun load(id: String): ByteArray?; fun save(id: String, key: ByteArray); fun forget(id: String) }
```

- Android: an AES-256-GCM key `dock-device-keys` held in `AndroidKeyStore`. Each device key is stored as `base64(iv‖ciphertext)` in `SharedPreferences("dock-keys")`.
- iOS: a `kSecClassGenericPassword` item, service `com.dronebox.app.dockkey`, account = dock id.

`KnownDocks` (id → name) and `DockNonces` (id → last nonce) are not secret and live in the existing prefs.

**Dock identity:** Kable's `identifier.toString()`. On Android that is the MAC; the dock uses a static public address. On iOS it is the CBPeripheral UUID, which is stable per phone. To reconnect, the app scans for the service until that identifier is seen (≤ 10 s), because `Peripheral(identifier)` is not common API in Kable.

## Dependencies

- `com.juul.kable:kable-core:0.45.0`, in `client` commonMain. It publishes android, iOS, jvm, js and wasm, so every target still compiles. Only Android and iOS return a central.

## Risks & tradeoffs

- **Android's reaction to ATT 0x05.** The firmware answers a bad signature or a replayed nonce with *Insufficient Authentication*. On an already bonded, encrypted link, Android normally just reports the status. If a phone tries to re-bond instead, probing would show pairing prompts. Mitigation: probing is bounded, and that phone behaviour is recorded in the bench check. Firmware follow-up: answer with an application error (0x80+) instead.
- **Serial noise and NVS writes.** A heartbeat every 400 ms prints one line on the dock's console and moves the nonce mark 2.5 times a second, which means an NVS commit every ~100 s. The same would apply to signed HTTP polling. Firmware follow-up: a silent heartbeat.
- **iOS identifier reuse** after a Bluetooth settings reset. The remembered dock is not found, and the operator pairs again.
- **No simulator coverage.** The iOS Simulator and the Android emulator have no BLE, so everything past the fake `GattPort` is bench-only (AC-7).

## Constitution check

- *Firmware is authoritative:* the app only frames and signs. The dead-man stays on the dock, and the app's heartbeat stops when it is backgrounded.
- *Dead-man for anything that moves:* FR-10 keeps the guarantee over BLE.
- *Secrets never enter git:* keys are generated on the dock and stored only in the platform secure stores.
- *Hardware-free logic is testable:* nonce, framing, ordering and the tick are tested with a fake port.
- No conflicts.

## Changes during implementation

- **`BleCentral` is smaller than planned:** `scan()` and `open(id)` only. Pairing is
  `readPairingKey(port)`, plain common code, so it is tested. The planned
  `availability` flow was dropped: Kable deprecated it as inconsistent across
  platforms. Bluetooth off and missing permissions surface as `BleUnavailable`
  from the scan, with the operator's next step in the message.
- **`DockNonces` folded into `KnownDocks`.** Both are non-secret prefs per dock, and
  Forget clears both.
- **Torn status reads (new risk, found in `ble_link.c`).** `on_status_read`
  re-renders the JSON on every ATT Read Blob, so a long read can splice two
  moments. The link re-reads once when the text does not parse. A splice
  that still parses (a digit boundary) gives one odd reading for one tick.
  That is display only, because the dock enforces every limit itself.
  Firmware follow-up: serve blobs from one snapshot.
- **The nonce moves on before the write, not after.** A write that times out or
  is cancelled may still have reached the dock. Reusing its nonce would be
  refused as a replay and cost a probe.
- **Session ticks are bounded (2.5 s).** A Kable connect to a dock out of range
  can hang far longer than the dead-man. Without a bound, the session would
  never count the misses or show "No contact". The bound is above the HTTP
  client's own 2 s, so Wi-Fi behaves as before.
- **Android asks for a 256-byte MTU** on connect, matching the dock's preferred
  MTU. A status read then takes 2 packets instead of ~20.
- **Android Keystore and backups:** `allowBackup` stays on. A restored blob
  cannot be unwrapped on another phone, so it reads as "no key, pair again".
- The SwiftUI diagnostic app (`iosApp/DockApp`) is not given Bluetooth. It is
  kept for HTTP diagnostics only; `iosApp/iosApp` is the product app.
- **Refused writes are ATT `0x80` (2026-12-14, bench).** The plan's risk about
  ATT `0x05` came true on iOS, not Android: iOS started a pairing on every
  refused write, which first cost the dock its bond and then, once the dock
  kept the bond, stalled the link after every dock reboot. The firmware now
  answers `0x80` (its spec 005, FR-8); `AttError.isAuth` accepts it and keeps
  `0x05` for older firmware.
- **Status needs a bond (2026-12-15, firmware 006).** The dock now answers a
  status read on an encrypted link with no bond with ATT `0x02`, but still
  accepts signed writes there. Treated as a missed tick, the app would keep
  the dead-man held and run commands while showing "Lost contact". The link
  now latches `DockNotBonded` (a `DockUnauthorized`) on the first refused
  status read and writes nothing more except STOP (FR-16). The latch lives in
  the link, so a new pairing, which builds a new link, clears it.
  `DockUnauthorized` became `open` for this.
