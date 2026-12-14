# Spec: App support for limit switches, current sensing and the stepper

**Status:** Implemented. Validated on the mock; bench check pending.
**Created:** 2026-12-14
**Firmware reference:** `drone-in-a-box/firmware/drone_box` at `cd4adef`
("Add limit stops and roof-up detection"), and its specs 002–004.

## Problem statement

The dock firmware no longer has position control. The `positioner` component
and its commands (`h` home, `t` top, `+`/`-` step, `p`) are gone, and so are the
`level`, `levels`, `moving` and `levelText` status fields. Ends of travel now
come from three NC limit switches and from the BTS7960's current sense. The
firmware also drives a stepper that shares the mechanism with the actuator,
behind an interlock.

The app was built for the old firmware. It still shows a level gauge that
always reads "not homed" and sends position commands the dock now ignores. It
cannot see the limit switches, the current or the stepper, and it cannot drive
the stepper either. So the operator gets refusals ("Stepper is running -- press
f to stop it first") that the screen gives no reason for.

## Terms

| Term | Firmware meaning |
| --- | --- |
| Extend (`e`) | Roof **up**. Drive on GPIO5. That end has no GPIO switch: it is detected by a current drop (`blockedUp`), with a timer fallback (`upStopInMs`) |
| Retract (`r`) | Roof **down**. Drive on GPIO4, guarded by the GPIO9 switch (`limitActuator` / `blockedActuator`) |
| Pressed | `limit*`: the switch reads pressed right now (a broken NC wire reads the same) |
| Blocked | `blocked*`: a switch or the current drop stopped that motion, and it stays refused until the motor has moved the other way |
| Busy actuator | `dutyA != 0 \|\| dutyB != 0`. The duties, not `dir`, because a raw hold leaves `dir` at `s` |

## User scenarios

### Scenario 1: roof goes up and stops on its own
- **Given** the app is connected and the roof is down
- **When** the operator taps Extend
- **Then** the roof card shows "Going up" with a live current reading and the auto-stop countdown
- **And** when the dock stops on the current drop, the card shows "Roof up", the activity log shows `Limit: roof up (current dropped) -- actuator stopped`, and Extend is greyed out with "Retract to move off it"

### Scenario 2: roof goes down onto its switch
- **Given** the roof is up
- **When** the operator taps Retract and the GPIO9 switch is reached
- **Then** the card shows "Roof down", the log shows the dock's `Limit: actuator switch pressed` line, and Retract is greyed out until Extend has run

### Scenario 3: no position, honestly shown
- **Given** the actuator was stopped mid-travel, or the timer fallback stopped it
- **When** the operator looks at the roof card
- **Then** it says the position is unknown ("Between ends") and never shows a level number or a "not homed / press Home" prompt

### Scenario 4: stepper, with the interlock shown up front
- **Given** the actuator is idle
- **When** the operator taps Clockwise
- **Then** the stepper turns, the stepper card shows "↻ clockwise · 200 rpm · N steps", Clockwise greys out, Counter stays live so it can reverse, and Extend/Retract grey out
- **And** STOP stays enabled and stops both motors

### Scenario 5: stepper reaches its switch
- **Given** the stepper turns counter-clockwise
- **When** the GPIO10 switch is pressed
- **Then** the stepper stops, the card shows "CCW blocked", and Counter is greyed out until the stepper has turned clockwise

### Scenario 6: driver fault
- **Given** the actuator is moving
- **When** the dock reports `Driver fault (IS high) -- actuator stopped`
- **Then** the activity log shows it highlighted as a fault, not as a normal event

## Functional requirements

**Protocol**

1. FR-1: `DockStatus` must parse every field of the current `/api/status` JSON: `dir`, `speed`, `dutyA`, `dutyB`, `slowDecay`, `stepper`, `stepperDir`, `stepperRpm`, `stepperSteps`, `limitActuator`, `limitCcw`, `limitCw`, `blockedActuator`, `blockedCcw`, `blockedCw`, `upStopInMs`, `blockedUp`, `currentMa`, `isMv`, `event`. A field that is missing falls back to a safe default ("not pressed, not blocked, not running, 0").
2. FR-2: The app must not send `h`, `t`, `+`, `-` or `p`, and must not read or show `level`, `levels`, `moving` or `levelText`.

**Roof (actuator)**

3. FR-3: The app must work out one roof state from the status, in this order: *Fault*, then *Going up* (`dir == e` or raw `A`), *Going down* (`dir == r` or raw `B`), *Down* (`limitActuator || blockedActuator`), *Up* (`blockedUp`), and otherwise *Between ends / unknown*.
4. FR-4: While the roof goes up and `upStopInMs > 0`, the app must show the countdown ("auto-stop in N s", rounded up).
5. FR-5: The app must show the motor current as `currentMa` in mA, with `isMv` as a secondary figure, whenever it has a status.
6. FR-6: The Retract button must be disabled while `limitActuator || blockedActuator`. The Extend button must be disabled while `blockedUp`. Either one must say why ("At the down switch — extend to move off it" / "Roof up — retract to move off it").

**Stepper**

7. FR-7: The app must offer Clockwise (`c`), Counter-clockwise (`w`) and Stepper off (`f`).
8. FR-8: The app must show whether the stepper is running, which way, the rpm and the step count. The step count is labelled as a count, never as a position.
9. FR-9: Clockwise must be disabled while it already turns clockwise, or while `limitCw || blockedCw`. Counter must follow the same rule for CCW. Stepper off must be disabled while the stepper is off.

**Interlock (advisory; the firmware decides)**

10. FR-10: Extend and Retract must be disabled while `stepper` is true. Clockwise and Counter must be disabled while the actuator is busy (non-zero duty).
11. FR-11: STOP must never be disabled by any rule in this spec. It stays the `s` byte, which stops both motors.

**Limits overview**

12. FR-12: The app must show each of the four ends (roof up, roof down, stepper CCW, stepper CW) as *clear*, *pressed* or *blocked*.

**Speed**

13. FR-13: Speed presets must stay usable while the actuator moves, because the firmware applies them live and restarts the up-timer. The hint text must drop its references to Home, Top and steps.

**Activity**

14. FR-14: Dock events that begin with `Driver fault`, or that end with `stopped responding` (the dead-man), must be shown in the stop/fault colour. Events that begin with `Limit:`, `Up:`, `Blocked:`, `Stepper is running` or `Actuator is energised` (the interlock refusals) must be shown in the warning colour.

**iOS diagnostic screen (`iosApp/DockApp`)**

15. FR-15: The SwiftUI diagnostic screen must lose its POSITION row and level text, and gain a STEPPER row (`c`, `w`, `f`) and one line each for the limits and the current.

## Acceptance criteria

- [x] AC-1: A unit test parses the exact JSON that `controller_status_json()` emits at `cd4adef`, and every field lands (FR-1).
- [x] AC-2: A unit test parses `{}` and an old-firmware status with `level` in it, and both come back as defaults with no crash (FR-1, FR-2).
- [x] AC-3: Unit tests cover the roof state table: each row of FR-3, and fault winning over every other row (FR-3).
- [x] AC-4: Unit tests cover the countdown: 7001 ms → 8 s, 0 → hidden, and hidden while not going up (FR-4).
- [x] AC-5: Unit tests cover the enable rules: a pressed or blocked switch, the interlock both ways, the stepper's own direction, and STOP enabled in every generated state (FR-6, FR-9, FR-10, FR-11).
- [x] AC-6: A grep of `kmp/shared`, `kmp/client` and `kmp/iosApp` finds no `'h'`, `'t'`, `'+'`, `'-'` command sends and no `level`/`moving` reads (FR-2, FR-15). The one `send('+')` left is the client's URL-encoding test (`%2B`), which tests transport, not a command.
- [x] AC-7: `./gradlew :shared:jvmTest :client:jvmTest` (or the project's equivalent `allTests`) passes, and the desktop app compiles.
- [x] AC-8: Desktop or web app checked against a fake status: the roof card, the stepper card, the limits row and the current all render for the down, up, going-up-with-countdown, stepper-running and fault states (Scenarios 1–6). This is the same view the phone uses. *Checked on the web build against `tools/mock_dock.py` (rewritten to mirror the firmware), wide and 375 px phone layouts.*
- [ ] AC-9: Bench check against real hardware: Scenarios 1, 2, 4 and 5. **Needs the operator.** It is listed here so it is not forgotten, and Validate reports it as not run. **Not run.**

## Edge cases & error handling

- **Stale status.** Disabled buttons are advisory only. If the app's state lags, the dock's refusal (`Blocked: …`, `Stepper is running …`) still arrives as the event and shows in the log. Nothing here hides it.
- **Raw hold (`A`/`B`).** `dir` reads `s` but the duty is non-zero. The interlock uses the duties, so the stepper stays disabled, and the roof state reads "Going up/down (raw)".
- **Dead R_IS wire.** Current reads 0. The app shows 0 mA and does not claim "Roof up". Only the firmware's `blockedUp` flag does.
- **Broken NC wire.** It reads as pressed. The app shows "pressed" and disables that direction, which matches what the dock does.
- **Lost link.** Cards keep the last status, and the existing "Lost contact" banner is enough. Nothing here changes the dead-man or the poll.
- **Settings while moving.** The scan warning in Settings must count the stepper as moving too, because the dock refuses a scan while either motor runs.

## Non-goals

- Position control or any position estimate of the actuator, including inferring one from time × speed.
- Showing a stepper position. The firmware's step count is a run counter.
- Changing the firmware, the wire format, signing or pairing.
- Tuning `RUN_MA`/`STOP_MA` from the app, or any calibration UI.
- BLE transport changes (BLE status JSON is identical, so it inherits the model for free).

## Decisions (clarified 2026-12-14)

- The app gains **stepper controls** (FR-7, FR-9), not just a read-only view.
- **App only.** This repo's firmware copy (`esp-idf/firmware/drone_box`) is not synced in this change.
- `tools/mock_dock.py` is rewritten to mirror the new firmware, so the app can be exercised without the board. It was not in the original task list; it was found during Validate, because it still simulated the positioner.
- Specs live in `kmp/specs/`, because this feature only touches the app. The non-negotiables in `esp-idf/specs/constitution.md` still apply: the firmware decides, and nothing weakens the dead-man.
