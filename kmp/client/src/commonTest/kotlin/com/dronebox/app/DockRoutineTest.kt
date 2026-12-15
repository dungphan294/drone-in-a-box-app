package com.dronebox.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Spec 005: the Open and Close sequences, and when their buttons are live. */
class DockRoutineTest {

    // The box at its rests and in motion, as the dock reports it.
    private val closed = DockStatus(limitActuator = true, blockedActuator = true, limitCcw = true)
    private val raising = DockStatus(dir = "e", dutyA = 900, limitCcw = true)
    private val upParked = DockStatus(blockedUp = true, limitCcw = true)
    private val turningOut = DockStatus(blockedUp = true, stepper = true, stepperDir = "cw")
    private val open = DockStatus(blockedUp = true, limitCw = true, blockedCw = true)
    private val parking = DockStatus(blockedUp = true, stepper = true, stepperDir = "ccw")
    private val upOut = DockStatus(blockedUp = true)
    private val lowering = DockStatus(dir = "r", dutyB = 900, limitCcw = true)
    private val between = DockStatus(limitCcw = true)

    private fun Routine.step(s: DockStatus): Next = next(s).second

    // -- Open ------------------------------------------------------------------

    @Test
    fun openFromClosedRaisesTheRoofFirst() {
        val (r, next) = Routine(Goal.Open).next(closed)
        assertEquals(Next.Send(Step.RaiseRoof), next)
        assertEquals(Step.RaiseRoof, r.issued)
        assertEquals('e', Step.RaiseRoof.command)
    }

    @Test
    fun openWaitsWhileTheRoofRises() {
        assertEquals(Next.Wait, Routine(Goal.Open, Step.RaiseRoof).step(raising))
    }

    @Test
    fun openTurnsTheStepperOutOnceTheTopIsReported() {
        val (r, next) = Routine(Goal.Open, Step.RaiseRoof).next(upParked)
        assertEquals(Next.Send(Step.TurnOut), next)
        assertEquals(Step.TurnOut, r.issued)
        assertEquals('c', Step.TurnOut.command)
    }

    @Test
    fun openWaitsWhileTheStepperTurnsOut() {
        assertEquals(Next.Wait, Routine(Goal.Open, Step.TurnOut).step(turningOut))
    }

    @Test
    fun openIsDoneAtTheClockwiseEnd() {
        assertEquals(Next.Done, Routine(Goal.Open, Step.TurnOut).step(open))
        // Pressed without the latch counts too.
        assertEquals(Next.Done, Routine(Goal.Open, Step.TurnOut).step(DockStatus(blockedUp = true, limitCw = true)))
    }

    @Test
    fun openFailsWhenTheRoofStopsShortOfTheTop() {
        // The up-timer, a STOP from elsewhere, the dead-man: idle, no top.
        val next = Routine(Goal.Open, Step.RaiseRoof).step(between)
        assertEquals(Next.Failed(Step.RaiseRoof.shortOf), next)
    }

    @Test
    fun openFailsWhenTheDockRefusesTheFirstStep() {
        // The command's reply shows nothing moving: refused.
        assertEquals(Next.Failed(Step.RaiseRoof.shortOf), Routine(Goal.Open, Step.RaiseRoof).step(closed))
    }

    @Test
    fun openFailsWhenTheStepperStopsShortOfItsEnd() {
        assertEquals(Next.Failed(Step.TurnOut.shortOf), Routine(Goal.Open, Step.TurnOut).step(upOut))
    }

    @Test
    fun openSkipsTheRoofWhenItIsAlreadyUp() {
        assertEquals(Next.Send(Step.TurnOut), Routine(Goal.Open).step(upParked))
        // After a Stop part way out, Open carries on turning out.
        assertEquals(Next.Send(Step.TurnOut), Routine(Goal.Open).step(upOut))
    }

    @Test
    fun openFromOpenIsDoneAtOnce() {
        assertEquals(Next.Done, Routine(Goal.Open).step(open))
    }

    // -- Close -----------------------------------------------------------------

    @Test
    fun closeFromOpenParksTheStepperFirst() {
        val (r, next) = Routine(Goal.Close).next(open)
        assertEquals(Next.Send(Step.Park), next)
        assertEquals(Step.Park, r.issued)
        assertEquals('w', Step.Park.command)
    }

    @Test
    fun closeWaitsWhileTheStepperParks() {
        assertEquals(Next.Wait, Routine(Goal.Close, Step.Park).step(parking))
    }

    @Test
    fun closeLowersTheRoofOnceParked() {
        val (r, next) = Routine(Goal.Close, Step.Park).next(upParked)
        assertEquals(Next.Send(Step.LowerRoof), next)
        assertEquals(Step.LowerRoof, r.issued)
        assertEquals('r', Step.LowerRoof.command)
    }

    @Test
    fun closeWaitsWhileTheRoofLowers() {
        assertEquals(Next.Wait, Routine(Goal.Close, Step.LowerRoof).step(lowering))
    }

    @Test
    fun closeIsDoneAtTheDownSwitch() {
        assertEquals(Next.Done, Routine(Goal.Close, Step.LowerRoof).step(closed))
        assertEquals(Next.Done, Routine(Goal.Close, Step.LowerRoof).step(DockStatus(limitActuator = true, limitCcw = true)))
    }

    @Test
    fun closeFailsWhenTheStepperStopsShortOfPark() {
        assertEquals(Next.Failed(Step.Park.shortOf), Routine(Goal.Close, Step.Park).step(upOut))
    }

    @Test
    fun closeFailsWhenTheRoofStopsShortOfTheDownSwitch() {
        assertEquals(Next.Failed(Step.LowerRoof.shortOf), Routine(Goal.Close, Step.LowerRoof).step(between))
    }

    @Test
    fun closeSkipsParkingWhenTheStepperIsParked() {
        assertEquals(Next.Send(Step.LowerRoof), Routine(Goal.Close).step(upParked))
        // Roof stopped half way, stepper parked: straight down.
        assertEquals(Next.Send(Step.LowerRoof), Routine(Goal.Close).step(between))
    }

    @Test
    fun closeRefusesToParkWithTheRoofDown() {
        // FR-6: the dock would refuse the park; say why instead of sending it.
        val stepperOutRoofDown = DockStatus(limitActuator = true)
        assertEquals(Next.Failed(WHY_STEPPER_OUT_ROOF_DOWN), Routine(Goal.Close).step(stepperOutRoofDown))
    }

    @Test
    fun closeFromClosedIsDoneAtOnce() {
        assertEquals(Next.Done, Routine(Goal.Close).step(closed))
    }

    @Test
    fun aStepWaitsForAnotherMotionToSettle() {
        // Something else turns the stepper (another client): wait, do not fight it.
        val otherMotion = DockStatus(limitActuator = true, limitCcw = true, stepper = true, stepperDir = "cw")
        assertEquals(Next.Wait, Routine(Goal.Open).step(otherMotion))
    }

    // -- The headline ----------------------------------------------------------

    @Test
    fun boxStateNamesTheRests() {
        assertEquals(BoxState.Closed, closed.box())
        assertEquals(BoxState.Open, open.box())
        assertEquals(BoxState.Moving, raising.box())
        assertEquals(BoxState.Moving, parking.box())
        assertEquals(BoxState.PartOpen, upParked.box())
        assertEquals(BoxState.PartOpen, between.box())
        assertEquals(BoxState.Fault, DockStatus(event = "Driver fault (IS high) -- actuator stopped").box())
    }

    // -- The buttons (FR-4, FR-5, FR-6) ------------------------------------------

    @Test
    fun bothButtonsAreLiveWhenTheBoxIsPartOpen() {
        val c = openClose(upParked, frozen = false, live = true, routine = null)
        assertTrue(c.open)
        assertTrue(c.close)
        assertNull(c.openWhy)
        assertNull(c.closeWhy)
    }

    @Test
    fun closedOffersOnlyOpen() {
        val c = openClose(closed, frozen = false, live = true, routine = null)
        assertTrue(c.open)
        assertFalse(c.close)
        assertEquals(WHY_ALREADY_CLOSED, c.closeWhy)
    }

    @Test
    fun openOffersOnlyClose() {
        val c = openClose(open, frozen = false, live = true, routine = null)
        assertFalse(c.open)
        assertTrue(c.close)
        assertEquals(WHY_ALREADY_OPEN, c.openWhy)
    }

    @Test
    fun nothingStartsWhileSomethingMoves() {
        for (s in listOf(raising, turningOut, parking, lowering)) {
            val c = openClose(s, frozen = false, live = true, routine = null)
            assertFalse(c.open)
            assertFalse(c.close)
            assertEquals(WHY_MOVING, c.openWhy)
            assertEquals(WHY_MOVING, c.closeWhy)
        }
    }

    @Test
    fun nothingStartsWhileARoutineRuns() {
        val c = openClose(upParked, frozen = false, live = true, routine = Routine(Goal.Open, Step.RaiseRoof))
        assertFalse(c.open)
        assertFalse(c.close)
    }

    @Test
    fun nothingStartsWithoutALiveLinkAndAStatus() {
        assertEquals(WHY_NOT_LIVE, openClose(closed, frozen = false, live = false, routine = null).openWhy)
        assertEquals(WHY_NO_STATUS, openClose(null, frozen = false, live = true, routine = null).openWhy)
        assertEquals(WHY_FROZEN, openClose(closed, frozen = true, live = true, routine = null).openWhy)
        assertFalse(openClose(null, frozen = false, live = true, routine = null).close)
    }

    @Test
    fun closeIsRefusedWithTheStepperOutAndTheRoofDown() {
        val c = openClose(DockStatus(limitActuator = true), frozen = false, live = true, routine = null)
        assertFalse(c.close)
        assertEquals(WHY_STEPPER_OUT_ROOF_DOWN, c.closeWhy)
        assertTrue(c.open)
    }

    @Test
    fun stopIsLiveInEveryState() {
        val statuses = listOf(null, closed, raising, upParked, turningOut, open, parking, upOut, lowering, between)
        for (s in statuses) for (frozen in listOf(false, true)) for (live in listOf(false, true)) {
            for (routine in listOf(null, Routine(Goal.Open), Routine(Goal.Close, Step.Park))) {
                assertTrue(openClose(s, frozen, live, routine).stop)
            }
        }
    }
}
