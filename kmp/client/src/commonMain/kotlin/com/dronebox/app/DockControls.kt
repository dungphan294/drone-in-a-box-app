package com.dronebox.app

/*
 * Everything the control screen decides about a status, as plain functions.
 *
 * Kept free of Compose so it runs under client:jvmTest: the interlock and the
 * "STOP is never disabled" rule are exactly what needs a unit test, and a rule
 * buried in a composable only gets one through a UI test. The same split the
 * firmware makes with its hardware-free `command` component.
 *
 * All of it is advisory. The dock refuses a blocked or interlocked motion
 * whatever the app shows, and its refusal arrives as the event -- greying a
 * button only saves the operator a round trip. Nothing here may stop a motor,
 * and nothing here may take STOP away.
 *
 * The open/close interlock (spec 004, firmware spec 007) is the one rule a
 * dock older than firmware 007 does not enforce; there these buttons are the
 * only guard. The states and the table of live buttons are in
 * specs/004-open-close-interlock/spec.md.
 */

/** Where the roof is, as far as the dock can tell. It has no position sensor. */
enum class RoofState {
    /** The dock's last word is a driver fault (IS high) and the actuator is idle. */
    Fault,
    GoingUp,
    GoingDown,
    /** At the GPIO9 switch, the retract end. */
    Down,
    /** The roof-up current drop stopped the drive. */
    Up,
    /** Stopped mid-travel, or stopped by the up-timer fallback: position unknown. */
    Between,
}

/**
 * Any actuator input driven. The duties, not [DockStatus.dir]: a raw hold
 * (A/B) drives a pin while dir still reads "s" -- the reason the dock itself
 * tests actuator_is_driving() rather than the direction.
 */
val DockStatus.actuatorBusy: Boolean get() = dutyA != 0L || dutyB != 0L

/**
 * The roof is at the top, as the dock's current sensing detected it (spec 004 of
 * the firmware) or as the dock restored it after a reboot (firmware 007). The
 * up-timer stop does not count.
 */
val DockStatus.roofUp: Boolean get() = blockedUp

/** The stepper is parked: its counter-clockwise end switch, GPIO10, reads pressed now. */
val DockStatus.stepperParked: Boolean get() = limitCcw

/** A diagnostic raw hold: a pin driven with the direction reading "s". */
val DockStatus.rawHold: Boolean get() = actuatorBusy && dir != "e" && dir != "r"

fun DockStatus.roofState(): RoofState = when {
    dir == "e" -> RoofState.GoingUp
    dir == "r" -> RoofState.GoingDown
    // A raw hold: the driven input is the one with the larger duty (firmware
    // U21). Input A is GPIO5, extend, roof up.
    actuatorBusy && dutyA > dutyB -> RoofState.GoingUp
    actuatorBusy && dutyB > dutyA -> RoofState.GoingDown
    // The firmware has no fault flag; the event is the only signal, and it is
    // replaced by the next command's reply.
    !actuatorBusy && event.startsWith(FAULT_PREFIX) -> RoofState.Fault
    limitActuator || blockedActuator -> RoofState.Down
    blockedUp -> RoofState.Up
    else -> RoofState.Between
}

/** Whole seconds left on the roof-up auto-stop, rounded up; null when there is no countdown to show. */
fun DockStatus.upStopSeconds(): Int? =
    if (upStopInMs > 0 && roofState() == RoofState.GoingUp) ((upStopInMs + 999) / 1000).toInt() else null

enum class EndState { Clear, Pressed, Blocked }

/** The four ends of travel. Roof-up has no switch, so it is only ever clear or blocked. */
data class Ends(val up: EndState, val down: EndState, val ccw: EndState, val cw: EndState)

private fun end(pressed: Boolean, blocked: Boolean) = when {
    blocked -> EndState.Blocked
    pressed -> EndState.Pressed
    else -> EndState.Clear
}

fun DockStatus.ends(): Ends = Ends(
    up = end(pressed = false, blocked = blockedUp),
    down = end(limitActuator, blockedActuator),
    ccw = end(limitCcw, blockedCcw),
    cw = end(limitCw, blockedCw),
)

/**
 * Which controls are live, and, for a motion that is held off, why -- in the
 * operator's words. A null reason on a disabled control means "already doing
 * that", which needs no explanation.
 */
data class Controls(
    val extend: Boolean,
    val retract: Boolean,
    val cw: Boolean,
    val ccw: Boolean,
    val stepperOff: Boolean,
    val speed: Boolean,
    val extendWhy: String? = null,
    val retractWhy: String? = null,
    val cwWhy: String? = null,
    val ccwWhy: String? = null,
) {
    /** STOP stops both motors and is never disabled, by any rule. */
    val stop: Boolean get() = true
}

const val WHY_STEPPER_RUNNING = "The stepper is running. Turn it off first."
const val WHY_ACTUATOR_BUSY = "The actuator is driving. STOP it first."
const val WHY_ROOF_UP = "Roof is up. Retract to move off it."
const val WHY_AT_DOWN_SWITCH = "At the down switch. Extend to move off it."
const val WHY_AT_CW_SWITCH = "At the clockwise switch. Turn counter-clockwise to move off it."
const val WHY_AT_CCW_SWITCH = "At the counter-clockwise switch. Turn clockwise to move off it."
const val WHY_FROZEN = "Scanning for networks."
const val WHY_ROOF_NOT_UP = "Open the roof fully first. The stepper works only with the roof up."
const val WHY_STEPPER_NOT_PARKED = "Park the stepper first: turn counter-clockwise until it stops at its switch."
const val WHY_NO_STATUS = "Waiting for the dock's status."

/**
 * @param frozen a network scan has the dock's radio off channel; everything but
 *   STOP waits, as before.
 */
fun controls(status: DockStatus?, frozen: Boolean): Controls {
    if (frozen) {
        return Controls(
            extend = false, retract = false, cw = false, ccw = false, stepperOff = false, speed = false,
            extendWhy = WHY_FROZEN, retractWhy = WHY_FROZEN, cwWhy = WHY_FROZEN, ccwWhy = WHY_FROZEN,
        )
    }
    // Nothing heard yet: the open/close interlock cannot be judged, so only
    // opening (and STOP) is offered. Opening never needs the stepper parked.
    val s = status ?: return Controls(
        extend = true, retract = false, cw = false, ccw = false, stepperOff = false, speed = true,
        retractWhy = WHY_NO_STATUS, cwWhy = WHY_NO_STATUS, ccwWhy = WHY_NO_STATUS,
    )

    val atDown = s.limitActuator || s.blockedActuator
    val atCw = s.limitCw || s.blockedCw
    val atCcw = s.limitCcw || s.blockedCcw
    val busy = s.actuatorBusy
    val turningCw = s.stepper && s.stepperDir == "cw"
    val turningCcw = s.stepper && s.stepperDir == "ccw"

    // The first reason that applies is the one shown: the interlock first,
    // because clearing it is the operator's next step.
    fun why(vararg checks: Pair<Boolean, String>): String? = checks.firstOrNull { it.first }?.second

    val extendWhy = why(s.stepper to WHY_STEPPER_RUNNING, s.blockedUp to WHY_ROOF_UP)
    // Closing needs the stepper parked (spec 004 FR-2). At the down switch is
    // said first: with the roof down it is the useful word.
    val retractWhy = why(
        s.stepper to WHY_STEPPER_RUNNING,
        atDown to WHY_AT_DOWN_SWITCH,
        !s.stepperParked to WHY_STEPPER_NOT_PARKED,
    )
    // The stepper only with the roof up (FR-1), said first: while the roof
    // moves, STOP would not unlock it, the top would. Reversal is allowed: the
    // button for the other direction stays live.
    val cwWhy = why(!s.roofUp to WHY_ROOF_NOT_UP, busy to WHY_ACTUATOR_BUSY, atCw to WHY_AT_CW_SWITCH)
    val ccwWhy = why(!s.roofUp to WHY_ROOF_NOT_UP, busy to WHY_ACTUATOR_BUSY, atCcw to WHY_AT_CCW_SWITCH)

    return Controls(
        extend = extendWhy == null,
        retract = retractWhy == null,
        cw = cwWhy == null && !turningCw,
        ccw = ccwWhy == null && !turningCcw,
        stepperOff = s.stepper,
        // The dock applies a speed change live and restarts the up-timer.
        speed = true,
        extendWhy = extendWhy,
        retractWhy = retractWhy,
        cwWhy = cwWhy,
        ccwWhy = ccwWhy,
    )
}

enum class EventKind { Fault, Warn, Normal }

private const val FAULT_PREFIX = "Driver fault"

/**
 * Prefixes of the dock's own messages (controller.c, session.c). If the
 * firmware rewords one, that line falls back to Normal and nothing else breaks.
 */
private val WARN_PREFIXES = listOf(
    "Limit:",                   // a switch or the current drop stopped a motor
    "Up:",                      // the roof-up timer fallback stopped the drive
    "Blocked:",                 // a start refused by a limit
    "Stepper is running",       // interlock refusals
    "Actuator is energised",
)

fun eventKind(text: String): EventKind = when {
    text.startsWith(FAULT_PREFIX) -> EventKind.Fault
    // The dead-man: "<link> stopped responding" -- a stop the operator did not ask for.
    text.endsWith("stopped responding") -> EventKind.Fault
    WARN_PREFIXES.any { text.startsWith(it) } -> EventKind.Warn
    else -> EventKind.Normal
}
