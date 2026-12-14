# Plan: App support for limit switches, current sensing and the stepper

**Spec:** ./spec.md
**Status:** Implemented

## Approach

Replace the status model with the firmware's current field set. Put every
decision the screen makes in one place: the roof state, the countdown, which
buttons are enabled and how an event is coloured. That place is a set of plain
Kotlin functions in `client`'s commonMain, next to `DockStatus`, with no Compose
in them, so `client:jvmTest` can cover all of it. The Compose screen then only
lays out what those functions return. This mirrors the firmware's own split,
where the rule lives in a hardware-free `command` component and the hardware
code calls it.

Ruled out: computing the enable rules inside the composables. They would only
be testable through UI tests, and the interlock and STOP rules are exactly what
needs a unit test.

## Architecture / components

```
client/commonMain
  DockClient.kt      DockStatus: new fields; level/levels/moving/levelText removed
  DockControls.kt    NEW. Pure: RoofState, roofState(), upStopSeconds(), actuatorBusy,
                     Controls (enable flags plus reasons), controls(status, frozen),
                     EndState, ends(status), EventKind, eventKind(text)
client/commonTest
  DockControlsTest.kt NEW. AC-1..AC-5
shared/commonMain
  LiftGauge.kt  ->   RoofView.kt: a two-ended roof graphic (up / down / between)
                     with a travel pulse, plus the current readout. The level
                     gauge and LevelReadout are removed
  ControlScreen.kt   HeroPanel -> Roof panel; PositionPanel removed; new
                     StepperPanel and LimitsPanel; DriveButtons use controls();
                     speed panel no longer gated on `moving`; Activity colours
                     lines by eventKind
  Glyphs.kt          + RotateCw, RotateCcw
  SettingsScreen.kt  scan warning counts the stepper; "moving" uses actuatorBusy || stepper
shared/commonTest
  DockSessionTest.kt the 't' fixtures become 'e'; the status fixture is current firmware JSON
iosApp/DockApp/Sources/ContentView.swift
                     POSITION row -> STEPPER row; level text -> roof line + limits + current
README.md            command table and screen description
```

## Data model

```kotlin
@Serializable
data class DockStatus(
    val dir: String = "s", val speed: Int = 0,
    val dutyA: Long = 0, val dutyB: Long = 0, val slowDecay: Boolean = true,
    val stepper: Boolean = false, val stepperDir: String = "cw",
    val stepperRpm: Int = 0, val stepperSteps: Long = 0,
    val limitActuator: Boolean = false, val limitCcw: Boolean = false, val limitCw: Boolean = false,
    val blockedActuator: Boolean = false, val blockedCcw: Boolean = false, val blockedCw: Boolean = false,
    val upStopInMs: Long = 0, val blockedUp: Boolean = false,
    val currentMa: Long = 0, val isMv: Long = 0,
    val event: String = "",
)
```

`stepperSteps` is an unsigned 64-bit value on the wire (`%llu`). `Long` covers
it for any real run. At 667 steps/s it would take 438 million years to
overflow.

## Interfaces / APIs

```kotlin
enum class RoofState { Fault, GoingUp, GoingDown, Down, Up, Between }
fun DockStatus.roofState(): RoofState
val DockStatus.actuatorBusy: Boolean          // dutyA != 0 || dutyB != 0
val DockStatus.rawHold: Boolean               // busy while dir == "s"
fun DockStatus.upStopSeconds(): Int?          // ceil(ms/1000) while going up and > 0, else null

enum class EndState { Clear, Pressed, Blocked }
data class Ends(val up: EndState, val down: EndState, val ccw: EndState, val cw: EndState)
fun DockStatus.ends(): Ends                   // up: Blocked if blockedUp, else Clear (no switch there)

data class Controls(
    val extend: Boolean, val retract: Boolean,
    val cw: Boolean, val ccw: Boolean, val stepperOff: Boolean,
    val speed: Boolean,               // val stop get() = true: never false
    val extendWhy: String?, val retractWhy: String?, val cwWhy: String?, val ccwWhy: String?,
)
fun controls(status: DockStatus?, frozen: Boolean): Controls

enum class EventKind { Fault, Warn, Normal }
fun eventKind(text: String): EventKind
```

How the roof state is decided. A fault is the dock's last event starting with
`Driver fault` while the actuator is idle. The firmware has no fault flag in
the status, so the event text is the only signal. Once any later command
replaces the event, the state goes back to normal. If the actuator is busy,
the motion wins over a stale fault event.

`controls(null, …)` covers the case where nothing has been received yet. Every
motion is enabled except Stepper off, which is disabled, and STOP is enabled.
The dock decides anyway.

Freezing (a scan in progress) disables everything except STOP, the same as
today.

## Dependencies

- None new. kotlinx.serialization is already configured with `ignoreUnknownKeys = true`, so an old-firmware status with `level` still parses (AC-2).

## Risks & tradeoffs

- **Event-text coupling.** The fault and limit colouring match on the firmware's message prefixes (`Driver fault`, `Limit:`, `Up:`, `Blocked:`). If the firmware rewords them, the colours fall back to normal and nothing breaks. Tests pin the current strings.
- **Advisory greying can lag by one poll (400 ms).** The firmware is the authority, and its refusal shows in the log. This is accepted.
- **iOS Swift screen** is checked by reading it, not by building it: there is no Xcode build step in this task. The Kotlin `DockStatus` property names exposed to Swift follow from the data class.

## Constitution check

- *Firmware is authoritative:* every rule here is advisory UI. No stop or limit logic moves into the app.
- *Dead-man:* the poll loop and pause behaviour are untouched.
- *Secrets:* untouched.
- No conflicts.
