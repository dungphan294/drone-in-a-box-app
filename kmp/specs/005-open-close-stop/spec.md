# Spec: Open, Close and Stop

**Status:** Implemented; validated on the mock dock (2026-12-15); bench on the dock pending (AC-6)
**Created:** 2026-12-15
**Builds on:** `specs/004-open-close-interlock` (the interlock and its state diagram), firmware spec 007 (the dock enforces the same interlock)

## Problem statement

Opening the box takes four taps today, in an order the operator has to remember:
Extend, wait for the top, Clockwise, wait for the switch. Closing takes Counter,
wait for the park switch, Retract. The interlock (spec 004) greys out the wrong
order, but the operator still drives every step by hand.

The operator wants three buttons:

- **Open:** extend the roof to the top, then turn the stepper out (clockwise) to its GPIO11 end.
- **Close:** turn the stepper back (counter-clockwise) to its GPIO10 park switch, then retract the roof to GPIO9.
- **Stop:** stop everything, now.

This is the only order the interlock allows. The stepper may turn only with the
roof at the top, and the roof may close only with the stepper parked.

The manual buttons (Extend, Retract, CW, CCW, stepper Off, speed) move to a
Manual page behind Settings, for recovery and testing.

## Sequences

The app runs the sequence. It sends one command per step and waits for the dock
to report the end of that step. The dock still enforces the interlock and the
dead-man switch, so the app's sequencer can never move anything the dock would
refuse.

```mermaid
stateDiagram-v2
    direction LR
    state "Open" as Open {
        [*] --> RaiseRoof : roof not at the top
        [*] --> TurnOut : roof at the top
        RaiseRoof --> TurnOut : dock reports the top (blockedUp)
        TurnOut --> [*] : GPIO11 stops the stepper
    }
    state "Close" as Close {
        [*] --> Park : stepper not parked
        [*] --> Lower : stepper parked
        Park --> Lower : GPIO10 stops the stepper
        Lower --> [*] : GPIO9 stops the roof
    }
```

Each step starts only if its end is not already reached, so Open and Close
resume from wherever the box is, such as after a Stop part way.

| Step | Command | Done when | Fails when |
| --- | --- | --- | --- |
| Raise roof | `e` | `blockedUp` (current sensing saw the top) | the drive stops without it: up-timer, dead-man, fault, refusal |
| Turn out | `c` | GPIO11 pressed or latched (`limitCw` / `blockedCw`) | the stepper stops anywhere else |
| Park | `w` | GPIO10 pressed (`limitCcw`) | the stepper stops anywhere else |
| Lower roof | `r` | GPIO9 pressed or latched (`limitActuator` / `blockedActuator`) | the drive stops anywhere else |

## User scenarios

### Scenario 1: open and close
- **Given** the box is closed (roof down, stepper parked) and the app is live
- **When** the operator taps Open
- **Then** the roof rises; at the top the stepper turns clockwise; GPIO11 stops it; the app shows "Open"
- **When** the operator taps Close
- **Then** the stepper turns counter-clockwise; GPIO10 stops it; the roof retracts; GPIO9 stops it; the app shows "Closed"

### Scenario 2: Stop part way, then carry on
- **Given** Open is running and the stepper is turning out
- **When** the operator taps Stop
- **Then** both motors stop and the sequence is cancelled
- **When** the operator taps Close
- **Then** the stepper parks, then the roof lowers. Tapping Open instead would continue turning the stepper out.

### Scenario 3: a step does not finish
- **Given** Open is running and the up-timer stops the roof before current sensing sees the top
- **Then** the sequence stops with "Open stopped: the roof did not reach the top" plus the dock's own line, and does not start the stepper

### Scenario 4: the phone goes away
- **Given** a sequence is running
- **When** the app goes to the background or loses the link
- **Then** the sequence is cancelled; the dock stops the motor by its dead-man switch, as today. Nothing restarts when the app comes back.

## Functional requirements

1. FR-1: The control page shows Open, Close and Stop, and the status readouts (roof, limits, activity). On a phone the three buttons sit in the bottom bar, as Retract / STOP / Extend do today.
2. FR-2: Open runs Raise roof then Turn out; Close runs Park then Lower roof. Each skips a step whose end is already reached.
3. FR-3: A step that ends without reaching its end cancels the sequence and logs "Open stopped:" or "Close stopped:", with the reason and the dock's event.
4. FR-4: Stop sends `s` (both motors) and cancels any sequence. It is enabled in every state.
5. FR-5: Open and Close are enabled only when the link is live, a status has arrived, no scan is running, nothing is moving and no sequence is running. Open is disabled when the box is already open (roof up, stepper at GPIO11), Close when already closed (roof down, stepper parked). Each disabled button gives its reason.
6. FR-6: Close with the roof not at the top and the stepper not parked is refused in the app ("The stepper is out with the roof down. Use the Manual page."). The dock would refuse the park anyway.
7. FR-7: The sequence is cancelled by Stop, by any manual command, by a network scan, when the app pauses (background), when the link is lost, and on an auth or bond error.
8. FR-8: A poll that was sent before the latest command's reply arrived does not update the status, so an old poll cannot make a running step look stopped.
9. FR-9: The Manual page, reached from Settings, holds today's Drive, Stepper and Speed panels with the spec 004 rules unchanged, and STOP in its bottom bar.
10. FR-10: The step logic and the button rules are plain functions in the `client` module, unit tested on the JVM.

## Acceptance criteria

- [x] AC-1 *(DockRoutineTest, 30 tests: 21 on the steps, 1 on the headline.)* Unit tests for the step logic: every row of the steps table (done, fails), skipping a finished step, and resuming after a Stop.
- [x] AC-2 *(DockRoutineTest, 8 on the buttons.)* Unit tests for the Open/Close button rules (FR-5, FR-6); Stop is enabled in every state.
- [x] AC-3 *(DockSessionRoutineTest, 10 tests; with the FR-8 check removed, the stale-poll test fails: "an old poll ended the sequence".)* DockSession tests: a full Open and a full Close against a fake dock; Stop, pause, lost link and a manual command each cancel; a stale poll is ignored (FR-8), and that test fails without the fix.
- [x] AC-4 *(phone and wide layouts: Open from Closed ran e then c to GPIO11; Close ran w then r to GPIO9; Stop while turning out, then Open resumed at the stepper; Manual page drove `w` and kept the spec 004 rules.)* Web build against the mock dock: Scenario 1 and Scenario 2 run, and the Manual page still works.
- [x] AC-5 *(121 tests each on iOS simulator, JVM, JS and wasm; 33 on Android host; desktop and Android builds compile.)* All existing app tests pass on every target.
- [ ] AC-6: Bench: Scenario 1 and Scenario 2 from the app on the phone, on the dock.

## Edge cases

- **A stepper end switch that never trips.** The stepper turns until Stop or the dead-man, as it does with the manual buttons today. The app adds no timeout of its own.
- **The up-timer stop** does not count as the top (spec 004, Scenario 4). Open fails there. The operator lowers the roof a little on the Manual page and taps Open again.
- **Other clients** (the dock's web page, the serial console) can move a motor during a sequence. The app sees an unexpected motion or end and fails the sequence instead of fighting it.
- **Status lag.** A status is up to 400 ms old. The sequencer waits for the command's own reply before it acts on later polls, and ignores polls sent before that reply (FR-8).

## Non-goals

- Running the sequence on the dock. The dock gets no new command; every client other than the app still drives step by step.
- Position control, or stopping the stepper anywhere but its end switches.
- Changing the interlock. Spec 004's non-goal "moving the stepper to park automatically before closing" is lifted for the Close button only; the manual Retract still requires parking by hand.

## Decisions (clarified 2026-12-15)

- **Directions:** Open turns the stepper clockwise to GPIO11; Close turns it counter-clockwise to GPIO10, then retracts.
- **Manual buttons** move to a Manual page behind Settings.
- **The sequence runs in the app.** The dock's interlock and dead-man stay the safety; no firmware change.
