# Tasks: Bluetooth (BLE) transport in the app

**Plan:** ./plan.md
**Spec:** ./spec.md

- [x] **T1: `DockLink` seam**
      Add `DockLink`/`LinkKind`; make `DockClient` implement it; `DockSession` takes a `DockLink`, polls `net()` only when non-null, and exposes the kind. Existing tests stay green (AC-4). Implements FR-1 and FR-3 (model).

- [x] **T2: Pure BLE core, tests first**
      `GattPort`, `BleNonce` and `BleDockLink`, with a fake port that enforces the dock's high-water window. Covers AC-1 to AC-3: frames, nonce start/probe/floor, ordering under a STOP race, tick, refusal → pair-again. Implements FR-8 to FR-11 and FR-13 (link side).

- [x] **T3: Kable central**
      `BleCentral` + `KableCentral`: availability, a service-filtered scan, connect by identifier, and pairing read with the 32-byte check and the window-closed message. `platformBle()` actuals. Add the Kable dependency. Implements FR-4, FR-5, FR-12 and FR-14.

- [x] **T4: Key, nonce and known-dock stores**
      `DockKeys` with Android Keystore, iOS Keychain and in-memory implementations; `DockNonces` and `KnownDocks` on prefs. Implements FR-6, FR-7 and AC-6.

- [x] **T5: Connect screen**
      Wi-Fi | Bluetooth choice; remembered docks; Find docks; Pair / Connect / Forget; clear messages for Bluetooth off, permission denied and a closed window. Implements FR-2, FR-4, FR-5 and FR-7.

- [x] **T6: Control and settings screens**
      Transport pill in the top bar. The Wi-Fi panel hides Scan over BLE and joins through the link. Implements FR-3 and FR-13.

- [x] **T7: Platform wiring**
      Android manifest permissions, plus the launch request in `MainActivity`; iOS `NSBluetoothAlwaysUsageDescription`. Implements FR-15.

- [x] **T8: Docs**
      `kmp/README.md` (Bluetooth section) and `README-dock-app.md` (remove the "`DockBle` has no actual" note). Record the firmware follow-ups.

- [x] **T9: Validate**
      Tests, all-target builds (AC-5), and the checklist; report AC-7 as bench-pending.

- [x] **T10: Accept ATT 0x80 as a refused write** (FR-8 amended, AC-8)
      `AttError.SIGNED_WRITE_REFUSED = 0x80` in `isAuth`, keeping `0x05` and `137`. Test from an Android status and an iOS error description. Matches firmware spec 005, FR-8.

- [x] **T11: No bond on the dock's side** (FR-16, AC-9)
      `DockNotBonded` latched on a status read refused with `0x02`; only STOP is written after it. Session shows BOOT + Pair again. Spec table updated for firmware 006 (bond only in the window, status only to a bonded link, 10 s idle drop).
