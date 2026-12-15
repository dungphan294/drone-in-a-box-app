package com.dronebox.app

import io.ktor.client.engine.mock.*
import io.ktor.http.*
import io.ktor.utils.io.*
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The status model and the screen's rules, against the firmware at cd4adef
 * (drone_box "Add limit stops and roof-up detection"). Spec
 * kmp/specs/001-limits-and-current-sense, AC-1..AC-5.
 */
class DockControlsTest {

    /** Exactly the shape controller_status_json() writes, field order and all. */
    private val firmwareJson =
        """{"dir":"e","speed":100,"dutyA":256,"dutyB":0,"slowDecay":true,""" +
            """"stepper":false,"stepperDir":"ccw","stepperRpm":200,"stepperSteps":4521,""" +
            """"limitActuator":false,"limitCcw":true,"limitCw":false,""" +
            """"blockedActuator":false,"blockedCcw":true,"blockedCw":false,""" +
            """"upStopInMs":7001,"blockedUp":false,""" +
            """"currentMa":612,"isMv":49,"event":"Direction: e, speed: 100%  [A=256 B=0]"}"""

    private suspend fun parse(body: String): DockStatus {
        val engine = MockEngine {
            respond(ByteReadChannel(body), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        return DockClient(null, "dock.local", engine).status()
    }

    private val idle = DockStatus(stepperRpm = 200)

    /** Roof at the top (current sensing), stepper parked at GPIO10: where the stepper may run. */
    private val top = idle.copy(blockedUp = true, limitCcw = true)

    // AC-1 ---------------------------------------------------------------

    @Test
    fun everyFirmwareFieldLands() = runTest {
        val s = parse(firmwareJson)
        assertEquals("e", s.dir)
        assertEquals(100, s.speed)
        assertEquals(256, s.dutyA)
        assertEquals(0, s.dutyB)
        assertTrue(s.slowDecay)
        assertFalse(s.stepper)
        assertEquals("ccw", s.stepperDir)
        assertEquals(200, s.stepperRpm)
        assertEquals(4521, s.stepperSteps)
        assertFalse(s.limitActuator)
        assertTrue(s.limitCcw)
        assertFalse(s.limitCw)
        assertFalse(s.blockedActuator)
        assertTrue(s.blockedCcw)
        assertFalse(s.blockedCw)
        assertEquals(7001, s.upStopInMs)
        assertFalse(s.blockedUp)
        assertEquals(612, s.currentMa)
        assertEquals(49, s.isMv)
        assertEquals("Direction: e, speed: 100%  [A=256 B=0]", s.event)
    }

    // AC-2 ---------------------------------------------------------------

    @Test
    fun emptyAndOldFirmwareStatusesFallBackToSafeDefaults() = runTest {
        val empty = parse("{}")
        val old = parse("""{"dir":"s","speed":70,"level":2,"levels":5,"moving":false,"levelText":"2/5","event":"ready"}""")
        for (s in listOf(empty, old)) {
            assertFalse(s.stepper)
            assertFalse(s.actuatorBusy)
            assertEquals(Ends(EndState.Clear, EndState.Clear, EndState.Clear, EndState.Clear), s.ends())
            assertEquals(RoofState.Between, s.roofState())
            assertNull(s.upStopSeconds())
        }
        assertEquals(70, old.speed)
    }

    // AC-3 ---------------------------------------------------------------

    @Test
    fun roofStateTable() {
        assertEquals(RoofState.GoingUp, idle.copy(dir = "e", dutyA = 256, dutyB = 129).roofState())
        assertEquals(RoofState.GoingDown, idle.copy(dir = "r", dutyA = 129, dutyB = 256).roofState())
        assertEquals(RoofState.Down, idle.copy(limitActuator = true).roofState())
        assertEquals(RoofState.Down, idle.copy(blockedActuator = true).roofState())
        assertEquals(RoofState.Up, idle.copy(blockedUp = true).roofState())
        assertEquals(RoofState.Between, idle.roofState())
        // The up-timer fallback stops without latching anything: honest "between".
        assertEquals(
            RoofState.Between,
            idle.copy(event = "Up: auto-stop after 12000 ms -- roof assumed up, actuator stopped").roofState(),
        )
    }

    @Test
    fun rawHoldIsMotionByDutyEvenThoughDirReadsStop() {
        val rawA = idle.copy(dir = "s", dutyA = 256, dutyB = 0)
        val rawB = idle.copy(dir = "s", dutyA = 0, dutyB = 256)
        assertTrue(rawA.rawHold)
        assertEquals(RoofState.GoingUp, rawA.roofState())
        assertEquals(RoofState.GoingDown, rawB.roofState())
    }

    @Test
    fun faultWinsOverEveryIdleRowButNotOverMotion() {
        val fault = "Driver fault (IS high) -- actuator stopped"
        for (s in listOf(idle, idle.copy(limitActuator = true), idle.copy(blockedUp = true), idle.copy(blockedActuator = true))) {
            assertEquals(RoofState.Fault, s.copy(event = fault).roofState())
        }
        // A new move replaces a stale fault event's meaning.
        assertEquals(RoofState.GoingDown, idle.copy(dir = "r", dutyB = 256, event = fault).roofState())
    }

    // AC-4 ---------------------------------------------------------------

    @Test
    fun countdownRoundsUpAndOnlyShowsGoingUp() {
        val up = idle.copy(dir = "e", dutyA = 256)
        assertEquals(8, up.copy(upStopInMs = 7001).upStopSeconds())
        assertEquals(7, up.copy(upStopInMs = 7000).upStopSeconds())
        assertEquals(1, up.copy(upStopInMs = 1).upStopSeconds())
        assertNull(up.copy(upStopInMs = 0).upStopSeconds())
        assertNull(idle.copy(dir = "r", dutyB = 256, upStopInMs = 5000).upStopSeconds())
    }

    // AC-5 ---------------------------------------------------------------

    @Test
    fun aPressedOrBlockedSwitchHoldsOffOnlyItsOwnMotion() {
        for (s in listOf(idle.copy(limitActuator = true), idle.copy(blockedActuator = true))) {
            val c = controls(s, frozen = false)
            assertFalse(c.retract)
            assertEquals(WHY_AT_DOWN_SWITCH, c.retractWhy)
            assertTrue(c.extend, "the way off the switch stays open")
        }
        val up = controls(top, frozen = false)
        assertFalse(up.extend)
        assertEquals(WHY_ROOF_UP, up.extendWhy)
        assertTrue(up.retract)

        val out = top.copy(limitCcw = false)
        for (s in listOf(out.copy(limitCw = true), out.copy(blockedCw = true))) {
            val c = controls(s, frozen = false)
            assertFalse(c.cw)
            assertEquals(WHY_AT_CW_SWITCH, c.cwWhy)
            assertTrue(c.ccw)
        }
        for (s in listOf(top, out.copy(blockedCcw = true))) {
            val c = controls(s, frozen = false)
            assertFalse(c.ccw)
            assertEquals(WHY_AT_CCW_SWITCH, c.ccwWhy)
            assertTrue(c.cw)
        }
    }

    @Test
    fun interlockBothWays() {
        val stepping = controls(top.copy(stepper = true, stepperDir = "cw"), frozen = false)
        assertFalse(stepping.extend)
        assertFalse(stepping.retract)
        assertEquals(WHY_STEPPER_RUNNING, stepping.extendWhy)
        assertEquals(WHY_STEPPER_RUNNING, stepping.retractWhy)

        // A moving roof is not at the top: that reason comes first (spec 004).
        val driving = controls(idle.copy(dir = "e", dutyA = 256), frozen = false)
        assertFalse(driving.cw)
        assertFalse(driving.ccw)
        assertEquals(WHY_ROOF_NOT_UP, driving.cwWhy)

        // A raw hold reads dir "s" but is still driving -- the duties decide.
        val raw = controls(top.copy(dir = "s", dutyA = 0, dutyB = 256), frozen = false)
        assertEquals(WHY_ACTUATOR_BUSY, raw.cwWhy)
        assertFalse(raw.cw)
        assertFalse(raw.ccw)
    }

    @Test
    fun onlyTheRunningDirectionIsHeldSoTheOtherReverses() {
        val cw = controls(top.copy(limitCcw = false, stepper = true, stepperDir = "cw"), frozen = false)
        assertFalse(cw.cw)
        assertNull(cw.cwWhy, "already turning that way needs no excuse")
        assertTrue(cw.ccw)
        assertTrue(cw.stepperOff)

        val ccw = controls(top.copy(limitCcw = false, stepper = true, stepperDir = "ccw"), frozen = false)
        assertTrue(ccw.cw)
        assertFalse(ccw.ccw)

        assertFalse(controls(idle, frozen = false).stepperOff, "nothing to turn off")
    }

    @Test
    fun speedStaysLiveWhileMoving() {
        assertTrue(controls(idle.copy(dir = "e", dutyA = 256, dutyB = 129), frozen = false).speed)
    }

    @Test
    fun freezingHoldsEverythingButStop() {
        val c = controls(idle, frozen = true)
        assertFalse(c.extend || c.retract || c.cw || c.ccw || c.stepperOff || c.speed)
        assertTrue(c.stop)
    }

    // Open/close interlock (spec 004): one test per row of the button table ---

    @Test
    fun unknownOffersOnlyExtendAndStop() {
        val c = controls(null, frozen = false)
        assertTrue(c.extend && c.speed && c.stop)
        assertFalse(c.retract || c.cw || c.ccw || c.stepperOff)
        assertEquals(WHY_NO_STATUS, c.retractWhy)
        assertEquals(WHY_NO_STATUS, c.cwWhy)
    }

    @Test
    fun closedOffersOnlyExtend() {
        val c = controls(idle.copy(limitActuator = true, limitCcw = true), frozen = false)
        assertTrue(c.extend)
        assertFalse(c.retract)
        assertEquals(WHY_AT_DOWN_SWITCH, c.retractWhy)
        assertFalse(c.cw || c.ccw)
        assertEquals(WHY_ROOF_NOT_UP, c.cwWhy)
        assertEquals(WHY_ROOF_NOT_UP, c.ccwWhy)
    }

    @Test
    fun openingLocksTheStepperAndReversesOnlyIfParked() {
        val parked = controls(idle.copy(dir = "e", dutyA = 256, limitCcw = true), frozen = false)
        assertFalse(parked.cw || parked.ccw)
        assertEquals(WHY_ROOF_NOT_UP, parked.ccwWhy)
        assertTrue(parked.retract, "reversal with the stepper parked")

        val out = controls(idle.copy(dir = "e", dutyA = 256), frozen = false)
        assertFalse(out.retract)
        assertEquals(WHY_STEPPER_NOT_PARKED, out.retractWhy)
    }

    @Test
    fun openAndParkedOffersRetractAndClockwise() {
        val c = controls(top.copy(blockedCcw = true), frozen = false)
        assertFalse(c.extend)
        assertEquals(WHY_ROOF_UP, c.extendWhy)
        assertTrue(c.retract)
        assertTrue(c.cw)
        assertFalse(c.ccw)
        assertEquals(WHY_AT_CCW_SWITCH, c.ccwWhy)
    }

    @Test
    fun stepperTurningHoldsTheRoof() {
        val c = controls(top.copy(limitCcw = false, stepper = true, stepperDir = "cw"), frozen = false)
        assertFalse(c.extend || c.retract)
        assertEquals(WHY_STEPPER_RUNNING, c.retractWhy)
        assertFalse(c.cw)
        assertTrue(c.ccw, "the other way, to park")
        assertTrue(c.stepperOff)
    }

    @Test
    fun openWithTheStepperOutCannotClose() {
        val c = controls(top.copy(limitCcw = false), frozen = false)
        assertFalse(c.retract)
        assertEquals(WHY_STEPPER_NOT_PARKED, c.retractWhy)
        assertTrue(c.cw && c.ccw)
        assertFalse(c.extend)
    }

    @Test
    fun closingLocksTheStepperAndCanReverse() {
        val c = controls(idle.copy(dir = "r", dutyB = 256, limitCcw = true), frozen = false)
        assertTrue(c.extend)
        assertFalse(c.cw || c.ccw)
        assertEquals(WHY_ROOF_NOT_UP, c.cwWhy)
    }

    @Test
    fun betweenOrAfterATimerStopTheStepperStaysLocked() {
        // Stopped half way, or the up-timer stopped the drive: not at the top.
        for (event in listOf("Direction: s", "Up: auto-stop after 12000 ms -- roof assumed up, actuator stopped")) {
            val parked = controls(idle.copy(limitCcw = true, event = event), frozen = false)
            assertTrue(parked.extend && parked.retract)
            assertFalse(parked.cw || parked.ccw)
            val out = controls(idle.copy(event = event), frozen = false)
            assertFalse(out.retract)
            assertEquals(WHY_STEPPER_NOT_PARKED, out.retractWhy)
        }
    }

    @Test
    fun faultBehavesLikeBetween() {
        val fault = idle.copy(event = "Driver fault (IS high) -- actuator stopped")
        assertEquals(RoofState.Fault, fault.roofState())
        val c = controls(fault.copy(limitCcw = true), frozen = false)
        assertTrue(c.extend && c.retract)
        assertFalse(c.cw || c.ccw)
        assertFalse(controls(fault, frozen = false).retract)
    }

    @Test
    fun stopIsEnabledInEveryGeneratedState() {
        // Every combination of the flags that gate a motion, in both freeze states.
        val bools = listOf(false, true)
        var checked = 0
        for (stepper in bools) for (dir in listOf("s", "e", "r")) for (raw in bools)
        for (la in bools) for (ba in bools) for (bu in bools) for (lcw in bools) for (lccw in bools)
        for (frozen in bools) {
            val s = DockStatus(
                dir = dir, stepper = stepper, stepperDir = if (lcw) "cw" else "ccw",
                dutyA = if (dir == "e" || raw) 256 else 0, dutyB = if (dir == "r") 256 else 0,
                limitActuator = la, blockedActuator = ba, blockedUp = bu,
                limitCw = lcw, blockedCcw = lccw,
                event = if (raw) "Driver fault (IS high) -- actuator stopped" else "",
            )
            assertTrue(controls(s, frozen).stop, "STOP disabled for $s frozen=$frozen")
            checked++
        }
        assertEquals(768, checked)   // 2^8 flag combinations x 3 directions
    }

    @Test
    fun endsReportBlockedOverPressed() {
        val e = idle.copy(limitActuator = true, blockedActuator = true, limitCcw = true, blockedUp = true).ends()
        assertEquals(EndState.Blocked, e.down)
        assertEquals(EndState.Pressed, e.ccw)
        assertEquals(EndState.Clear, e.cw)
        assertEquals(EndState.Blocked, e.up)
    }

    // FR-14 ----------------------------------------------------------------

    @Test
    fun eventKindsMatchTheFirmwaresWording() {
        assertEquals(EventKind.Fault, eventKind("Driver fault (IS high) -- actuator stopped"))
        assertEquals(EventKind.Fault, eventKind("web client stopped responding"))
        assertEquals(EventKind.Warn, eventKind("Limit: roof up (current dropped) -- actuator stopped"))
        assertEquals(EventKind.Warn, eventKind("Limit: actuator switch pressed -- actuator stopped"))
        assertEquals(EventKind.Warn, eventKind("Up: auto-stop after 12000 ms -- roof assumed up, actuator stopped"))
        assertEquals(EventKind.Warn, eventKind("Blocked: roof-up reached -- retract (r) to move off it"))
        assertEquals(EventKind.Warn, eventKind("Stepper is running -- press f to stop it first"))
        assertEquals(EventKind.Warn, eventKind("Actuator is energised (e, A=256 B=0) -- press s first"))
        assertEquals(EventKind.Normal, eventKind("Direction: e, speed: 100%  [A=256 B=0]"))
        assertEquals(EventKind.Normal, eventKind("ready"))
    }
}
