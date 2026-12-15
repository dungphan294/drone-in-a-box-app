# Spec: Wi-Fi device key only when the dock asks for it

**Status:** Implemented and validated on the mock (2026-12-15)
**Created:** 2026-12-15
**Firmware reference:** `drone-in-a-box/firmware/drone_box`, `components/webserver/webserver.c`
(`DOCK_REQUIRE_AUTH 0`: HTTP signing is switched off at compile time, "temporarily").

## Problem statement

The Wi-Fi tab of the Connect screen has a "Device key" panel: a 64-hex field and
a "Pair with the dock" button. On the current firmware it does nothing: HTTP
signing is compiled out, so every request is accepted with or without a key, and
the panel itself says no key is needed. Bluetooth now has its own pairing on its
own tab. The panel is noise on the first screen.

It cannot simply be deleted:

- Wi-Fi and Bluetooth use **one** device key per dock. When the firmware turns
  signing back on (`DOCK_REQUIRE_AUTH 1`), a Wi-Fi connection needs that key.
  A key paired over Bluetooth is stored under the dock's Bluetooth id; a Wi-Fi
  connection knows only an address, so it cannot find it.
- Desktop and the browser builds have no Bluetooth. For them, Wi-Fi pairing
  (`/api/pair`: BOOT pressed, phone on the dock's own access point) is the only
  way to get the key.

So the panel goes, and the same pairing comes back exactly when the dock
refuses an unsigned request.

## User scenarios

### Scenario 1: the dock's signing is off (today)
- **Given** a dock with `DOCK_REQUIRE_AUTH 0`
- **When** the operator opens the Wi-Fi tab, picks an address and taps Connect
- **Then** there is no key field or Pair button anywhere on the screen, and the control screen opens as today

### Scenario 2: the dock's signing is on, no key yet
- **Given** a dock with `DOCK_REQUIRE_AUTH 1` and an app holding no key
- **When** the operator taps Connect
- **Then** the app stays on the Connect screen and shows "This dock needs its key", with the steps (press BOOT, join the dock's own Wi-Fi, tap Pair) and a Pair button
- **And** after a successful Pair, Connect opens the control screen with signed requests

### Scenario 3: the dock's signing is on, the key is wrong
- **Given** an app holding a key the dock refuses (the dock was re-keyed)
- **When** the operator taps Connect
- **Then** the same panel appears, saying the dock refused the key, and the key is cleared

### Scenario 4: manual key entry (bench)
- **Given** the key panel is showing
- **When** the operator taps "Enter key manually" and pastes the 64-hex key from the serial console (`K`)
- **Then** it is checked as today (`keyProblem`) and used on Connect

### Scenario 5: signing turned on mid-session
- **Given** a session connected unsigned
- **When** the dock starts answering 401
- **Then** the session shows Lost with "The dock now asks for its key. Disconnect, then pair on the Connect screen.", and after Disconnect the Connect screen shows the key panel

## Functional requirements

1. FR-1: The Wi-Fi tab shows no "Device key" panel by default: address, Connect, and the bench warning only.
2. FR-2: Connect over Wi-Fi first makes one status request with the key the app holds (blank: unsigned). A 401 (`DockUnauthorized`) keeps the operator on the Connect screen and shows the key panel (FR-3). Any other outcome, success or failure, opens the session exactly as today, so an unreachable dock still shows Lost and retries.
3. FR-3: The key panel explains the steps, offers Pair (`/api/pair`, unchanged) and, behind "Enter key manually", the 64-hex field with today's validation. A key that was refused is cleared and the panel says so.
4. FR-4: The key stays in memory for the app's run only, as today. Nothing about where it is stored changes.
5. FR-5: The decision "what does the Connect screen show after the probe" is a plain function with unit tests, not logic inside a composable.
6. FR-6: The mid-session 401 message for an unsigned session points to the Connect screen (Scenario 5).
7. FR-7: README and the dock-app README describe the new flow; nothing still says the key is on the Connect screen.

## Acceptance criteria

- [x] AC-1 *(WifiConnectTest, 6 tests; the decision and the message each fail when broken.)* Unit tests for the probe decision: success → session; 401 with no key → panel "needs its key"; 401 with a key → panel "refused this key", key cleared; timeout or unreachable → session (today's behaviour).
- [x] AC-2: Unit test: the mid-session unsigned 401 message names the Connect screen.
- [x] AC-3 *(web build: no key field; Connect → Live.)* Against the mock dock with auth off: no key field is visible on the Wi-Fi tab, and Connect reaches Live (checked in the web build).
- [x] AC-4 *(web build, `mock_dock.py --auth --pairing`: an unsigned session showed the new message; Connect showed the panel; Pair → Connect → Live, nonce mark advancing, unsigned still 401.)* Against the mock dock with auth on (`/api/status` answering 401): Connect shows the key panel; Pair fills the key; Connect then reaches Live with signed requests.
- [x] AC-5 *(81 tests on each of JVM, iOS simulator, JS, wasm; Android, desktop build.)* All existing app tests pass on every target.

## Edge cases

- **The probe request pets nothing it should not.** An unsigned request never pets the dock's watchdog (firmware: only an authorised poll does), so the probe cannot keep a motor alive.
- **A slow dock:** the probe uses the normal poll timeout; a timeout is "not a 401", so the session opens and handles it as today.
- **Key held from an earlier pair in the same run, auth off:** the probe succeeds; requests are signed but the dock ignores the signature. Same as today.
- **The browser build:** requests go through the page's server; a 401 from the dock reaches the app the same way.

## Non-goals

- Turning HTTP signing back on in the firmware.
- Sharing the Bluetooth-paired key with Wi-Fi (would need a dock identity both transports see). A candidate for later.
- Storing the Wi-Fi key between runs.
