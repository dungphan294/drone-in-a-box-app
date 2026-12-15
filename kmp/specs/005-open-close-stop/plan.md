# Plan: Open, Close and Stop

**Status:** Implemented
**Spec:** `spec.md`

## Approach

The sequence is a pure reducer in `client`, next to the spec 004 rules, and
`DockSession` drives it from the statuses it already receives. The screens only
read state and call `open()`, `close()` and `stop()`. Nothing changes on the dock.

## Components

### `client/.../DockRoutine.kt` (new, pure, JVM-tested)

- `enum class Goal { Open, Close }`
- `enum class Step(val command: Char) { RaiseRoof('e'), TurnOut('c'), Park('w'), LowerRoof('r') }`
- `data class Routine(val goal: Goal, val issued: Step? = null)`: `issued` is the
  last step the app commanded. It tells "not started" apart from "started and
  stopped short".
- `sealed interface Next { Send(step), Wait, Done, Failed(why) }`
- `fun Routine.next(s: DockStatus): Pair<Routine, Next>`:
  1. `needed` = the first step of the goal whose end is not reached (FR-2), or Done.
  2. If `needed`'s own motion is running → Wait.
  3. If another motion is running → Wait (a step just ending, or another client).
  4. If `needed == issued` and it is not running → Failed: it stopped short (FR-3).
  5. Otherwise → Send(`needed`) and remember it as `issued`.
  - Close with the roof not up and the stepper not parked → Failed (FR-6).
- `fun DockStatus.box(): BoxState`, one of Closed, Open, Opening, Closing,
  PartOpen, Fault: the headline on the control page.
- `fun openClose(status, frozen, live, routine): OpenClose` with `open`, `close`,
  `openWhy`, `closeWhy`, and `stop = true` (FR-4, FR-5, FR-6).

### `shared/.../DockSession.kt`

- `DockState.routine: Routine?`, so the screen can show "Opening · raising the roof".
- `openBox()` / `closeBox()`: start a routine if `openClose` allows it, then drive it once.
- `stop()`: cancel the routine, then send `s`.
- `send(c)` (the manual buttons): cancels a routine first (FR-7), then sends as today.
- `drive(status)`: called with every fresh status (poll or command reply) while a
  routine runs and no routine command is in flight. Send → the command goes out
  through the same path as `send`, and its reply feeds `drive` again. Done →
  "Open complete." Failed → "Open stopped: …" with the dock's event.
- Cancel on `pause()`, on a run of missed polls (Lost), on `DockNotBonded` and `DockUnauthorized` (FR-7).
- **Stale polls (FR-8):** a counter `replies` goes up when a command's reply
  arrives. A poll remembers the counter when it starts and drops its status if
  the counter moved. It still counts as an answer for the link state.

### Screens (`shared`)

- `ControlScreen`: a new `Page.Manual`. The control page shows the box state, the
  roof and limits readouts, activity, and Open / Stop / Close (a panel when wide,
  the bottom bar on a phone).
- The current Drive, Stepper and Speed panels move as they are into `ManualPage`,
  with the existing `DriveBar` at the bottom (FR-9).
- `SettingsScreen` gets a "Manual controls" row that opens the Manual page; back from Manual returns to Settings.

### Mock dock

No change: it already simulates the roof, current sensing, the stepper switches
and the interlock.

## Tests

- `client` `DockRoutineTest`: each steps-table row, skipping, resume after Stop,
  FR-6, and `openClose` rules (AC-1, AC-2).
- `shared` `DockSessionRoutineTest` with a scripted fake `DockLink`: full Open and
  Close, the four cancels, stale-poll drop, shown failing without the fix (AC-3).

## Risks

- **A poll and a command race.** Covered by FR-8 and by not driving while a routine command is in flight.
- **Over BLE**, commands and polls share one link. The same rules hold; a slower reply only delays the next step.
- **Constitution: anything that moves needs a dead-man.** Unchanged: the poll is the heartbeat, and a sequence never runs while the app is paused.
