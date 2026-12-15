package com.dronebox.app

/*
 * Open and Close as sequences of the dock's own commands (spec 005).
 *
 * Open:  raise the roof to the top, then turn the stepper out to GPIO11.
 * Close: park the stepper at GPIO10, then lower the roof to GPIO9.
 *
 * Plain functions, like DockControls.kt, so every rule runs under a JVM test.
 * The app only decides the next command; the dock still refuses anything the
 * interlock (spec 004, firmware 007) forbids, and its dead-man still stops a
 * motor when the app goes quiet.
 */

enum class Goal(val label: String) { Open("Open"), Close("Close") }

enum class Step(val command: Char, val doing: String, val shortOf: String) {
    RaiseRoof('e', "raising the roof", "the roof did not reach the top"),
    TurnOut('c', "turning the stepper out", "the stepper did not reach its clockwise end (GPIO11)"),
    Park('w', "parking the stepper", "the stepper did not reach its park switch (GPIO10)"),
    LowerRoof('r', "lowering the roof", "the roof did not reach the down switch (GPIO9)"),
}

/** One run of Open or Close. [issued] is the last step the app commanded. */
data class Routine(val goal: Goal, val issued: Step? = null)

sealed interface Next {
    data class Send(val step: Step) : Next
    data object Wait : Next
    data object Done : Next
    data class Failed(val why: String) : Next
}

const val WHY_STEPPER_OUT_ROOF_DOWN = "The stepper is out with the roof down. Use the Manual page."

/** Each end, as the dock reports it. */
private val DockStatus.atTop: Boolean get() = roofUp
private val DockStatus.atCwEnd: Boolean get() = limitCw || blockedCw
private val DockStatus.atDown: Boolean get() = limitActuator || blockedActuator

/** Either motor turning, or the actuator driven in any way. */
val DockStatus.moving: Boolean get() = actuatorBusy || stepper

private fun DockStatus.running(step: Step): Boolean = when (step) {
    Step.RaiseRoof -> roofState() == RoofState.GoingUp
    Step.LowerRoof -> roofState() == RoofState.GoingDown
    Step.TurnOut -> stepper && stepperDir == "cw"
    Step.Park -> stepper && stepperDir == "ccw"
}

/** The first step of [goal] whose end is not reached yet; null when there is none. */
private fun DockStatus.needed(goal: Goal): Step? = when (goal) {
    Goal.Open -> when {
        !atTop -> Step.RaiseRoof
        !atCwEnd -> Step.TurnOut
        else -> null
    }
    Goal.Close -> when {
        !stepperParked -> Step.Park
        !atDown -> Step.LowerRoof
        else -> null
    }
}

/**
 * What to do with this status. Each step starts only if its end is not
 * reached, so a routine resumes from wherever the box is (spec 005, FR-2).
 */
fun Routine.next(s: DockStatus): Pair<Routine, Next> {
    val step = s.needed(goal) ?: return this to Next.Done
    // Parking needs the roof up; the dock would refuse it (FR-6).
    if (step == Step.Park && !s.atTop && !s.running(Step.Park)) return this to Next.Failed(WHY_STEPPER_OUT_ROOF_DOWN)
    if (s.running(step)) return this to Next.Wait
    // A step that just ended, or another client driving: let it settle.
    if (s.moving) return this to Next.Wait
    // Commanded, now idle, and its end not reached: it stopped short (FR-3).
    if (issued == step) return this to Next.Failed(step.shortOf)
    return copy(issued = step) to Next.Send(step)
}

/** The box as a whole: the headline on the control page. */
enum class BoxState(val label: String) {
    Closed("Closed"),
    Open("Open"),
    Moving("Moving"),
    PartOpen("Part open"),
    Fault("Fault"),
}

fun DockStatus.box(): BoxState = when {
    roofState() == RoofState.Fault -> BoxState.Fault
    moving -> BoxState.Moving
    atDown && stepperParked -> BoxState.Closed
    atTop && atCwEnd -> BoxState.Open
    else -> BoxState.PartOpen
}

/** Open and Close: live or not, and why not. Stop has no rule; it is always live. */
data class OpenClose(
    val open: Boolean,
    val close: Boolean,
    val openWhy: String? = null,
    val closeWhy: String? = null,
) {
    val stop: Boolean get() = true
}

const val WHY_NOT_LIVE = "No contact with the dock."
const val WHY_MOVING = "Something is moving. Stop it first."
const val WHY_ALREADY_OPEN = "Already open."
const val WHY_ALREADY_CLOSED = "Already closed."

/**
 * @param live the link is live; a sequence needs the poll that holds the dead-man.
 * @param routine the sequence running now, if any; its button shows it, both wait.
 */
fun openClose(status: DockStatus?, frozen: Boolean, live: Boolean, routine: Routine?): OpenClose {
    if (routine != null) return OpenClose(open = false, close = false)
    val shared = when {
        frozen -> WHY_FROZEN
        !live -> WHY_NOT_LIVE
        status == null -> WHY_NO_STATUS
        status.moving -> WHY_MOVING
        else -> null
    }
    if (shared != null || status == null) return OpenClose(false, false, shared, shared)
    val openWhy = if (status.needed(Goal.Open) == null) WHY_ALREADY_OPEN else null
    val closeWhy = when {
        status.needed(Goal.Close) == null -> WHY_ALREADY_CLOSED
        !status.stepperParked && !status.atTop -> WHY_STEPPER_OUT_ROOF_DOWN
        else -> null
    }
    return OpenClose(open = openWhy == null, close = closeWhy == null, openWhy = openWhy, closeWhy = closeWhy)
}
