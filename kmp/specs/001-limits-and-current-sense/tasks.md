# Tasks: App support for limit switches, current sensing and the stepper

**Plan:** ./plan.md
**Spec:** ./spec.md

- [x] **T1: Status model**
      Replace the `DockStatus` fields with the plan's data model and remove the level fields. Implements FR-1 and FR-2.

- [x] **T2: Pure control logic, with tests first**
      `DockControls.kt` covers the roof state, the countdown, the ends, the controls and the event kind. `DockControlsTest.kt` covers AC-1 to AC-5, including the exact firmware JSON from `cd4adef`. Show that the STOP and interlock tests fail against a broken rule. Implements FR-3, FR-4, FR-6, FR-9 to FR-12 and FR-14.

- [x] **T3: Roof view**
      Replace `LiftGauge.kt` with `RoofView.kt`: the up/down/between graphic, the motion pulse, the countdown and the current readout. Implements FR-3 to FR-5.

- [x] **T4: Control screen**
      Remove the Position panel. Add the Stepper panel, with Clockwise / Counter / Off, its readout and the reasons. Add the Limits panel. Drive the buttons from `controls()`. Ungate the speed presets and update their hint. Colour the activity log by event kind. Add the rotate glyphs. Implements FR-6 to FR-14.

- [x] **T5: Settings**
      The scan warning counts the stepper and uses `actuatorBusy`. Covers the "Settings while moving" edge case.

- [x] **T6: Session test fixtures**
      Update `DockSessionTest` to the current JSON and to `e` in place of `t`. Keeps AC-7 green.

- [x] **T7: iOS diagnostic screen**
      Change `iosApp/DockApp/Sources/ContentView.swift` as FR-15 describes.

- [x] **T8: Docs**
      Update the command table and screen description in `kmp/README.md`.

- [x] **T8b: Mock dock**
      Rewrite `tools/mock_dock.py` to match the firmware: limit switches, the current drop, the up-timer, the stepper, the interlock, latches, a fault, and the dead-man on both motors. Mock-only `/mock/press`, `/mock/release` and `/mock/fault` cover hard-to-reach states. Added during T9.

- [x] **T9: Validate**
      Run the tests (AC-7), the grep (AC-6) and a desktop or web render against fake states (AC-8). Report AC-9 as needing the bench.
