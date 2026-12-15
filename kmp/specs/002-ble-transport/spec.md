# Spec: Bluetooth (BLE) transport in the app

**Status:** Implemented. Unit-tested on JVM, iOS simulator, JS and wasm; bench check (AC-7) pending.
**Created:** 2026-12-14
**Firmware reference:** `drone-in-a-box/firmware/drone_box` at `cd4adef`, `components/ble_link/ble_link.c`. Rechecked 2026-12-15 against firmware specs 005 (`3cd09da`) and 006 BLE hardening (working tree): frames the app signs verify in the firmware's `auth.c`.
**Closes:** firmware spec 001, tasks T19 and T24 (the "KMP BLE transport and `DockBle` actuals" left open).

## Problem statement

The app talks to the dock only over HTTP. That means the phone must be on the
dock's own access point, which costs it its mobile data, or on a network the
dock has already joined. Joining one needs credentials the dock can only get
from the serial console or from an app that already reaches it.

The firmware has had a BLE service since Phase 3: pairing, Wi-Fi provisioning,
signed commands and status. Nothing in the app uses it. The wire format is
already in `wire/DockGatt.kt` and `DockCrypto.bleFrame()`, and it is under test.
The transport itself was never written.

## What the firmware offers (and demands)

| Fact | Consequence for the app |
| --- | --- |
| Advertises `dock-xxxx` with service `…5e01` | Scan filtered by the service UUID |
| Pairing `…5e02`: read with encryption, **only while the pairing window is open** (BOOT button or `P`), one-shot | The app bonds ("just works"), reads 32 bytes, and has the key |
| Command `…5e04` and provision `…5e03`: write with encryption, **always signed**. There is no auth-off switch on BLE, unlike HTTP | **BLE needs the device key.** No key means no BLE control |
| A refused signature or nonce answers ATT `0x80` (firmware spec 005, FR-8); firmware before it answered `0x05` | Both mean "refused write". `0x05` made iOS start a pairing on every refusal and stalled the link; `0x80` carries no security meaning |
| Frame = `nonce (8 B LE) ‖ HMAC (32 B) ‖ payload`, canonical `BLE` + `/ble/cmd` or `/ble/provision` | Already in `DockCrypto.bleFrame` and `DockGatt` |
| Nonce must be > the dock's high-water mark and ≤ that mark + 1 000 000. The mark is shared with HTTP. After a reboot it is the persisted value + 256 | There is no nonce endpoint over BLE, so the app has to find a usable nonce by itself (FR-9) |
| **Only an authorised write pets the dead-man.** Reading status does not | While connected, the app must send a signed write at least every 1.5 s. The only side-effect-free payload is an ignored byte (`0x00`) |
| Status `…5e05`: read (long read) and notify. Notify is sent **only after a command write**, never on a limit stop, and is cut to MTU − 3 = 253 B, while the JSON is ~360–540 B | The app reads status; it cannot rely on notify |
| Two connections at most; disconnect does not disarm the dead-man | Losing BLE mid-move stops the motor ~1.5 s later, which is the right outcome |
| A bond is stored only while the pairing window is open (firmware 006, FR-1) | Pairing must happen after BOOT, which FR-5 already asks for |
| Status is read only by a **bonded** link; an encrypted link with no bond gets ATT `0x02` (006, FR-2). Signed writes are not gated on the bond | A refused status read means "no bond", not a missed tick (FR-16) |
| A link with no authorised write for 10 s is dropped, unless the window is open (006, FR-4) | The 400 ms heartbeat keeps it; in the background the dock drops it and FR-12 reconnects |

## User scenarios

### Scenario 1: pair over Bluetooth, no Wi-Fi at all
- **Given** a phone on mobile data, near the dock, with the app installed and never paired
- **When** the operator presses BOOT on the dock, then taps **Bluetooth → Find docks**, picks `dock-3f8a` and taps **Pair**
- **Then** the phone shows the system's pairing prompt (just works), the app reads the key, saves it for `dock-3f8a`, and opens the control screen over Bluetooth

### Scenario 2: drive over Bluetooth
- **Given** a paired dock, connected over Bluetooth
- **When** the operator taps Extend
- **Then** the roof goes up and the status refreshes at least twice a second, exactly as over Wi-Fi. All of spec 001's cards, reasons and STOP behave the same. The top bar says **Bluetooth**

### Scenario 3: reconnect next time without pairing
- **Given** the dock was paired on an earlier day
- **When** the operator opens the app and taps the remembered `dock-3f8a`
- **Then** it connects over Bluetooth with no BOOT press and no pairing prompt

### Scenario 4: dead-man over Bluetooth
- **Given** the roof is going up under Bluetooth control
- **When** the phone walks out of range, or the app goes to the background
- **Then** the dock stops the actuator within ~1.5 s (`BLE client stopped responding`), and the app shows the link as lost or paused

### Scenario 5: give the dock the hotspot over Bluetooth
- **Given** a connection over Bluetooth
- **When** the operator opens Settings → Dock Wi-Fi, types the hotspot's name and password and taps Join
- **Then** the dock joins the hotspot (signed provision write), and the app says so. Network scanning is not offered over Bluetooth, because the dock has no BLE scan

### Scenario 6: dock rebooted, or app reinstalled
- **Given** the dock's nonce high-water mark is ahead of anything this app has stored, after a reboot or with a fresh install and a key typed in
- **When** the app connects over Bluetooth
- **Then** it finds a usable nonce on its own within a few refused writes and carries on, with no action from the operator

## Functional requirements

**Transport**

1. FR-1: The control and settings screens must work unchanged over either transport. The session talks to a transport interface; HTTP and BLE both implement it.
2. FR-2: The operator chooses the transport on the connect screen: **Wi-Fi** (address) or **Bluetooth** (nearby docks). There is no automatic switch between transports mid-session.
3. FR-3: The top bar must show which transport the session uses.

**Discovery and pairing**

4. FR-4: Bluetooth discovery must list docks advertising the `…5e01` service, by name and signal strength, and refresh while the list is open.
5. FR-5: Pairing must bond, read the pairing characteristic, and accept the result only if it is exactly 32 bytes. A refused read ("window closed") must tell the operator to press BOOT on the dock and try within 60 s.
6. FR-6: The key must be stored per dock so that it survives an app restart, in the platform's secure store: Android Keystore-backed and iOS Keychain. It must never go in plain preferences.
7. FR-7: The operator must be able to forget a dock, which deletes its key and its nonce.

**Signed writes and liveness**

8. FR-8: Every command goes out as `DockGatt.commandFrame(key, c, nonce)`, written with response. A write refused for authentication must surface as "Refused: wrong key, or the dock was erased. Pair again." A refused write is ATT `0x80` (current firmware) or `0x05` (older firmware), reported by Android as the status number and by iOS as `CBATTErrorDomain` with that code; Android's `137` is also accepted. *(Amended 2026-12-14 after the bench: see firmware spec 005, G9.)*
9. FR-9: Nonce handling:
   - The app persists the last nonce each dock accepted.
   - On connect, it starts at `last + 257`, which clears the dock's post-reboot jump of +256.
   - With nothing stored, or when a write is refused for authentication, it guesses higher with gaps that grow 256, 1 K, 4 K, … up to 999 999. That gap is one less than the dock's window, so no guess can skip past it.
   - The real command is the probe. Refused writes do nothing; the accepted one acts once.
   - Progress survives a timed-out tick.
   - After 64 refusals in a row it gives up: the key is wrong.
10. FR-10: While connected and in the foreground, the session must send a signed heartbeat (payload `0x00`, which the dock ignores) and then read status, every 400 ms, which is the same period as the HTTP poll. Going to the background stops both, so the dock's dead-man stops a running motor, as over Wi-Fi.
11. FR-11: STOP is never held back by the in-flight de-duplication or by the heartbeat. It is written as soon as it is tapped.
12. FR-12: Link states (Connecting, Live, Lost after 3 missed ticks, Paused) mean the same as over HTTP. A dropped connection is retried automatically while the app is in the foreground.

**Provisioning**

13. FR-13: Over Bluetooth, the Wi-Fi panel offers name + password + Join (a signed provision frame) and hides Scan.

**Platforms**

14. FR-14: Bluetooth works on Android and iOS. Desktop (JVM) and other browser builds show the Bluetooth option as unavailable rather than failing.
15. FR-15: Android asks for `BLUETOOTH_SCAN` (with `neverForLocation`) and `BLUETOOTH_CONNECT` at launch, alongside the local-network permission it already asks for. Android 8–11 needs the legacy `BLUETOOTH`/`BLUETOOTH_ADMIN` and fine location to scan instead. iOS declares `NSBluetoothAlwaysUsageDescription`.

16. FR-16: A status read refused with ATT `0x02` means the dock holds no bond for this phone (firmware 006, FR-2). The link then stops writing (no heartbeat, command or provision), except STOP, and the session shows Lost with "Press BOOT on the dock, then Pair again". The key is right, so the dock would still accept the writes; going quiet is what lets the dead-man stop the motors rather than run them unseen.

## Acceptance criteria

- [x] AC-1: Unit tests: the frames the BLE transport writes match `DockGatt`'s, byte for byte, for a command, a heartbeat and a provision. The firmware's existing 41-byte vector is reused.
- [x] AC-2: Unit tests for nonce selection:
  - stored → start at last + 257;
  - none stored → the mark is found in a few writes;
  - a small drift costs a few writes and a small jump;
  - an auth refusal mid-session re-probes with the command itself, which runs once;
  - a probe cut short resumes;
  - a write with no answer is not replayed;
  - a wrong key gives up after 64 writes and then stops writing;
  - for 500 random marks up to 45 M, the accepted nonce is always inside the window.
- [x] AC-3: Unit tests on `DockSession` over a fake BLE transport. The heartbeat and status read run every 400 ms; pause stops both; 3 missed ticks → Lost; STOP is never dropped; a refused write shows the pair-again message.
- [x] AC-4: Existing HTTP tests still pass unchanged (FR-1 did not regress Wi-Fi).
- [x] AC-5: Android and iOS builds compile with the BLE transport. Desktop, js and wasm compile and show Bluetooth as unavailable.
- [x] AC-6: The key store round-trips a key per dock and forgets it. This is a unit test on the in-memory fake, plus a manual check on each platform. *(The unit part passes. The Keystore and Keychain stores compile and link, but have not been run on a device: that is part of AC-7.)*
- [x] AC-8 *Fails against the old `isAuth`; client 42/42 (JVM, iOS simulator), shared 16/16. Bench 2026-12-14, iPhone with dock firmware spec 005: dock rebooted with the app open, one refused write, no pairing prompt, back to Live by itself.* Unit test: ATT `0x80` is classified as a refused write, from an Android status and from an iOS `CBATTErrorDomain Code=128` error, and `0x05` still is. Bench: reboot the dock with the app open over Bluetooth; it stays Live with no pairing prompt.
- [x] AC-9 *(2026-12-15: client 16/16 BleDockLinkTest, shared 6/6 DockSessionLinkTest; each test fails with its half of the fix reverted.)* Unit tests: against a fake dock that refuses status with `0x02`, the link writes nothing after the refused read except STOP, and the session says BOOT and Pair again, not "wrong key". iOS `CBATTErrorDomain Code=2` classifies as a refused read.
- [ ] AC-7: *(not run: needs a phone and a dock)* **Bench, needs the operator and a dock:** Scenarios 1–6 on an Android phone, and 1–4 on an iPhone. Firmware cases B13–B18 pass driven from the app instead of nRF Connect.

## Edge cases & error handling

- **Bluetooth off / permission denied:** a clear message with the system setting to change; never a silent empty list.
- **Bond lost on one side** (dock erased, or the phone forgot the device): an encrypted read fails. The app says "Forget this dock in the phone's Bluetooth settings, then pair again".
- **Encrypted but not bonded** (the dock dropped this phone's bond, its store keeps 3, and the phone then paired again outside the window): status is refused with `0x02` while signed writes would still land. FR-16 stops writing and asks for BOOT and Pair again; with the window open the dock replaces the bond (006, FR-3).
- **Two phones connected:** the firmware allows 2 connections and shares one nonce space. A second phone's writes move the high-water mark, the first phone's next write is refused, and FR-9's re-probe recovers it. One tick is lost, and that is acceptable.
- **Truncated notify:** the app does not subscribe, so it never sees one.
- **Out of range mid-move:** the dock stops (dead-man), the app shows Lost and keeps retrying.
- **Serial noise:** every heartbeat makes the dock print `BLE: ignored byte 0x00`, 2.5 times a second. Accepted for now; see Non-goals.

## Non-goals

- Firmware changes. Each of the following is a firmware follow-up, not part of this spec:
  - a silent heartbeat;
  - a nonce characteristic;
  - notify on asynchronous events;
  - a status small enough for one notify, or a larger MTU.
- Automatic failover between Wi-Fi and Bluetooth in one session.
- Desktop (JVM) Bluetooth.
- Opening the pairing window from the app. The firmware forbids it by design.
- Passkey or authenticated pairing. The dock has no display, so it stays just works, as the firmware spec decided.

## Decisions (clarified 2026-12-14)

- **Key persisted per dock in the secure store** (FR-6): Android Keystore AES-GCM wrapping, and the iOS Keychain (`AfterFirstUnlockThisDeviceOnly`). Desktop and web keep today's memory-only key.
- **Android + iOS** (FR-14). No Web Bluetooth.
- **Kable 0.45.0**: the newest release built on Kotlin 2.4.x (0.46.x needs a newer stdlib than the project's 2.4.20).
