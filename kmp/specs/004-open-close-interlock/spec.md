# Spec: Safe open and close: roof and stepper interlock

**Status:** Implemented in the app and the firmware; app validated on the dock (2026-12-15); firmware console S22–S24 passed, reboot cases pending (its AC-4)
**Firmware side:** `drone-in-a-box/specs/007-open-close-interlock` (the dock enforces the same rules and remembers the top across a reboot)
**Created:** 2026-12-15
**Firmware reference:** `drone-in-a-box/firmware/drone_box`, `components/controller/controller.c`
and `board_config.h` (limit switches GPIO9, GPIO10, GPIO11; roof-up detection, specs 003–004).

## Problem statement

The dock has one actuator (the roof: extend = up/open, retract = down/close) and
one stepper (inside the box). Today the only rule between them, in the firmware
and in the app, is "one motor at a time". That allows two unsafe sequences:

1. **The stepper turns while the roof is not fully up**: closed, half open, or
   moving. Whatever the stepper moves can hit the roof.
2. **The roof comes down while the stepper is not parked.** The stepper's park
   position is its counter-clockwise end, the GPIO10 switch. Closing with the
   stepper anywhere else can crush what it moved.

The operator's rules:

- While the roof is retracting or down, CW and CCW are disabled. The stepper may
  be used only once the roof is at the top.
- At the top, Retract is enabled only while the GPIO10 switch is pressed (stepper
  parked). Otherwise Retract is disabled too.

## What the dock reports (status JSON)

| Field | Meaning | Used for |
| --- | --- | --- |
| `blockedUp` | **Current sensing** saw the roof reach the top (the motor current ran, then dropped when the actuator's own end switch opened) and latched it. Clears when the roof starts down. With firmware 007 it survives a reboot | "Roof at the top" |
| `limitActuator` / `blockedActuator` | GPIO9, the down switch, pressed / latched | "Roof down" |
| `limitCcw` | GPIO10, the stepper's CCW end, pressed **now** | "Stepper parked" |
| `limitCw` / `blockedCw`, `blockedCcw` | GPIO11, and the latches | Existing per-direction blocks |
| `dir`, `dutyA`, `dutyB` | Roof moving (or raw hold) | "Roof moving" |
| `stepper`, `stepperDir` | Stepper turning | Existing interlock |

## State diagram

States are what the app derives from one status. The labels on arrows are the
operator's buttons (Extend `e`, Retract `r`, CW `c`, CCW `w`, Stepper off `f`,
STOP `s`) or what the dock reports.

```mermaid
stateDiagram-v2
    direction TB
    [*] --> Unknown : app connects / dock reboots

    state "Closed\nroof down (GPIO9)\nstepper parked (GPIO10)" as Closed
    state "Opening\nroof going up" as Opening
    state "Open, parked\nroof up (blockedUp)\nstepper parked" as OpenParked
    state "Stepper turning\nroof up" as Turning
    state "Open, stepper out\nroof up, GPIO10 not pressed" as OpenOut
    state "Closing\nroof going down" as Closing
    state "Between\nstopped mid-travel,\nup-timer stop, or unknown" as Between
    state "Unknown\nno status yet" as Unknown

    Unknown --> Closed : status, GPIO9 pressed
    Unknown --> Between : status, roof not at an end

    Closed --> Opening : Extend
    Opening --> OpenParked : current drop at the top
    Opening --> Between : STOP, dead-man, or up-timer
    Opening --> Closing : Retract [parked]

    OpenParked --> Turning : CW
    Turning --> OpenParked : CCW reaches GPIO10 (dock stops it)
    Turning --> OpenOut : Stepper off, STOP, dead-man, or GPIO11 (CW end)
    OpenOut --> Turning : CW or CCW
    OpenParked --> Closing : Retract [parked]

    Closing --> Closed : GPIO9 pressed (dock stops it)
    Closing --> Opening : Extend
    Closing --> Between : STOP or dead-man

    Between --> Opening : Extend
    Between --> Closing : Retract [parked]
```

Which buttons are live in each state (STOP is live in every state, always):

| State | Extend | Retract | CW | CCW | Stepper off |
| --- | --- | --- | --- | --- | --- |
| Unknown (no status) | yes | no | no | no | no |
| Closed | yes | no (at the down switch) | no | no | no |
| Opening | yes (restarts the up-timer, as today) | if parked | no | no | no |
| Open, parked | no (roof is up) | **yes** | yes | no (at the CCW switch) | no |
| Stepper turning | no | no | the other way only | the other way only | yes |
| Open, stepper out | no (roof is up) | **no: park the stepper first** | unless at GPIO11 | yes | no |
| Closing | yes (reverse) | if parked (as today, a repeat) | no | no | no |
| Between | yes | if parked | no | no | no |
| Fault | yes | if parked | no | no | no |

## User scenarios

### Scenario 1: open, use the stepper, close
- **Given** the roof is down and the stepper parked
- **When** the operator taps Extend
- **Then** CW and CCW stay disabled ("Open the roof fully first") until the dock reports the roof at the top
- **And** at the top, CW is enabled; Retract is enabled while GPIO10 is pressed
- **When** the operator turns the stepper CW and stops it
- **Then** Retract is disabled ("Park the stepper: turn CCW until it stops at its switch")
- **When** the operator turns CCW and the dock stops it at GPIO10
- **Then** Retract is enabled; tapping it closes the roof, and CW/CCW are disabled again

### Scenario 2: roof stopped half way
- **Given** the operator stopped the roof mid-travel
- **Then** CW and CCW are disabled; Extend is enabled; Retract is enabled only if GPIO10 is pressed

### Scenario 3: the dock reboots with the roof up and the stepper out
- **Given** current sensing had detected the top, the stepper is off its park switch, and the dock reboots
- **Then** the dock restores "roof up" from flash (firmware 007), the app shows "Open, stepper out", CCW is enabled to park the stepper, and Retract is enabled once GPIO10 is pressed

### Scenario 4: the up-timer stopped the roof
- **Given** current sensing did not see the drop and the up-timer stopped the drive ("Up: auto-stop … roof assumed up")
- **Then** the roof does **not** count as at the top: the state is Between and CW/CCW stay disabled. Only current sensing unlocks the stepper. The operator retracts a little and extends again so current sensing can see the top

## Functional requirements

1. FR-1: CW and CCW are enabled only when the roof is at the top (`blockedUp`) and the actuator is not driving. Otherwise each shows "Open the roof fully first. The stepper works only with the roof up."
2. FR-2: Retract is enabled only when the stepper is parked: GPIO10 pressed (`limitCcw`) and the stepper is off, on top of today's rules (not at the down switch). Otherwise it shows "Park the stepper first: turn counter-clockwise until it stops at its switch."
3. FR-3: With no status yet, only Extend and STOP are enabled (today every button is offered and the dock decides; the dock does not decide these two rules).
4. FR-4: STOP is enabled in every state, by every rule, as today.
5. FR-5: The rules are plain functions in `DockControls.kt`, unit tested against every row of the table above.
6. FR-6: The state diagram above is the reference; the README links it.
7. FR-7: The dock refuses the same motions (firmware 007). The app also recognises the dock's refusal lines (`Blocked: roof not up`, `Blocked: stepper not parked`) as warnings.

## Acceptance criteria

- [x] AC-1 *(DockControlsTest, 23 tests, 9 for the table rows and FR-3.)* Unit tests: one per row of the buttons table, plus FR-3 (no status) and FR-4 (STOP in every state).
- [x] AC-2 *(with the two rules disabled, 8 of 23 fail.)* Unit tests show each new rule failing against today's `controls()` before the change.
- [x] AC-3 *(web build against the mock: Closed → Extend → Open, parked → CW → Off (Retract greyed: park first) → CCW to the switch → Retract → Closing, buttons as the table.)* Mock dock in the web build: walk Scenario 1 and see the buttons follow the table.
- [x] AC-4: All existing app tests pass on every target.
- [x] AC-5 *(2026-12-15: walked from the app on the phone, on the dock; buttons followed the table.)* Bench: Scenario 1 on the dock.

## Edge cases

- **GPIO10 is normally closed.** A cut or unplugged GPIO10 wire reads "pressed", which is safe for stopping the stepper but *allows* Retract with the stepper anywhere. Neither the app nor the dock can tell a cut wire from a parked stepper. Accepted (decision below); checking that wire is a bench item.
- **Status is up to 400 ms old.** A button state can lag the dock by one tick; the dock's own refusal (FR-7) makes the rule exact.
- **Other clients:** the dock's own web page and the serial console do not go through the app's rules; the dock's refusal covers them.
- **Reversing mid-travel** (Retract while opening, Extend while closing) stays allowed, Retract only with the stepper parked.

## Non-goals

- Position control of the roof or the stepper.
- Moving the stepper to park automatically before closing.

## Decisions (clarified 2026-12-15)

- **Enforced in the app and in the firmware** (FR-7, firmware spec 007). Firmware is authoritative; the app's buttons save a round trip.
- **"At the top" is current sensing only** (`blockedUp`). The up-timer stop does not count (Scenario 4).
- **GPIO10 pressed now is enough** to allow Retract. The cut-wire risk is documented, not designed out.
- **The dock remembers "roof up" in flash** across a reboot, so a reboot with the stepper out cannot lock the box (Scenario 3).
