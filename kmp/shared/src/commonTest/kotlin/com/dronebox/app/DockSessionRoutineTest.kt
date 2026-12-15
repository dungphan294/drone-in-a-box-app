package com.dronebox.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Spec 005: DockSession runs Open and Close against a simulated dock (AC-3). */
@OptIn(ExperimentalCoroutinesApi::class)
class DockSessionRoutineTest {

    /**
     * Just enough of the dock: the commands and the interlock refusals. The
     * test decides when a motion reaches its end, with [arrive].
     */
    private class SimDock(var s: DockStatus) : DockLink {
        override val kind = LinkKind.Wifi
        override val canScan = true
        val commands = mutableListOf<Char>()
        var up = true
        /** Holds the next poll after it has taken its view of the dock. */
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun status(): DockStatus {
            if (!up) error("no route to host")
            val view = s
            gate?.let { gate = null; it.await() }
            return view
        }

        override suspend fun send(command: Char): DockStatus {
            commands += command
            s = when (command) {
                's' -> s.copy(dir = "s", dutyA = 0, dutyB = 0, stepper = false, event = "Stopped")
                'e' -> if (s.blockedUp) s.copy(event = "Blocked: roof-up reached")
                       else s.copy(dir = "e", dutyA = 900, limitActuator = false, blockedActuator = false, event = "Extending")
                'r' -> if (!s.limitCcw) s.copy(event = "Blocked: stepper not parked")
                       else s.copy(dir = "r", dutyB = 900, blockedUp = false, event = "Retracting")
                'c', 'w' -> if (!s.blockedUp) s.copy(event = "Blocked: roof not up")
                       else if (command == 'c') s.copy(stepper = true, stepperDir = "cw", limitCcw = false, blockedCcw = false, event = "Stepper: on cw")
                       else s.copy(stepper = true, stepperDir = "ccw", limitCw = false, blockedCw = false, event = "Stepper: on ccw")
                else -> s.copy(event = "ok $command")
            }
            return s
        }

        /** Whatever is moving reaches its end, and the dock stops it there. */
        fun arrive() {
            s = when {
                s.dir == "e" -> s.copy(dir = "s", dutyA = 0, blockedUp = true, event = "Limit: roof up (current dropped)")
                s.dir == "r" -> s.copy(dir = "s", dutyB = 0, limitActuator = true, blockedActuator = true, event = "Limit: actuator switch pressed")
                s.stepper && s.stepperDir == "cw" -> s.copy(stepper = false, limitCw = true, blockedCw = true, event = "Limit: stepper-cw")
                s.stepper && s.stepperDir == "ccw" -> s.copy(stepper = false, limitCcw = true, blockedCcw = true, event = "Limit: stepper-ccw")
                else -> s
            }
        }

        override suspend fun net(): DockNet? = null
        override suspend fun scan(): List<DockNetwork> = emptyList()
        override suspend fun joinWifi(ssid: String, password: String) = Unit
        override fun close() = Unit
    }

    private val closed = DockStatus(limitActuator = true, blockedActuator = true, limitCcw = true, event = "ready")
    private val open = DockStatus(blockedUp = true, limitCw = true, blockedCw = true, event = "ready")

    private fun TestScope.live(dock: SimDock): DockSession {
        val session = DockSession(dock, "dock.local", signed = false, parent = backgroundScope)
        session.start()
        runCurrent()
        assertEquals(LinkState.Live, session.state.value.link)
        return session
    }

    private fun TestScope.poll() = advanceTimeBy(DockSession.POLL_MS + 1)

    @Test
    fun openRaisesTheRoofThenTurnsTheStepperOut() = runTest {
        val dock = SimDock(closed)
        val s = live(dock)

        s.openBox()
        runCurrent()
        assertEquals(listOf('e'), dock.commands)
        assertEquals(Goal.Open, s.state.value.routine?.goal)

        poll()                                      // still rising: nothing new
        assertEquals(listOf('e'), dock.commands)

        dock.arrive()                               // the top
        poll()
        assertEquals(listOf('e', 'c'), dock.commands)

        dock.arrive()                               // GPIO11
        poll()
        assertNull(s.state.value.routine)
        assertEquals(listOf('e', 'c'), dock.commands)
        assertTrue("Open: done." in s.state.value.log)
        assertEquals(BoxState.Open, s.state.value.status?.box())
    }

    @Test
    fun closeParksTheStepperThenLowersTheRoof() = runTest {
        val dock = SimDock(open)
        val s = live(dock)

        s.closeBox()
        runCurrent()
        assertEquals(listOf('w'), dock.commands)

        dock.arrive()                               // GPIO10
        poll()
        assertEquals(listOf('w', 'r'), dock.commands)

        dock.arrive()                               // GPIO9
        poll()
        assertNull(s.state.value.routine)
        assertTrue("Close: done." in s.state.value.log)
        assertEquals(BoxState.Closed, s.state.value.status?.box())
    }

    @Test
    fun aStepThatStopsShortEndsTheSequenceWithTheDocksWord() = runTest {
        val dock = SimDock(closed)
        val s = live(dock)
        s.openBox()
        runCurrent()

        // The up-timer stops the roof before current sensing sees the top.
        dock.s = dock.s.copy(dir = "s", dutyA = 0, event = "Up: auto-stop after 13000 ms -- roof assumed up")
        poll()

        assertNull(s.state.value.routine)
        assertEquals(listOf('e'), dock.commands, "the stepper must not start")
        assertTrue(s.state.value.log.any { it.startsWith("Open stopped: the roof did not reach the top. Dock: Up: auto-stop") })
    }

    @Test
    fun stopCancelsTheSequenceAndStopsBothMotors() = runTest {
        val dock = SimDock(closed)
        val s = live(dock)
        s.openBox()
        runCurrent()

        s.stop()
        runCurrent()
        assertNull(s.state.value.routine)
        assertEquals(listOf('e', 's'), dock.commands)

        repeat(3) { poll() }
        assertEquals(listOf('e', 's'), dock.commands, "nothing restarts after Stop")
        assertTrue("Open cancelled: Stop." in s.state.value.log)
    }

    @Test
    fun closeResumesAfterAStopPartWayOut() = runTest {
        val dock = SimDock(DockStatus(blockedUp = true, limitCcw = true))
        val s = live(dock)
        s.openBox()
        runCurrent()
        assertEquals(listOf('c'), dock.commands, "roof already up: straight to the stepper")
        s.stop()
        runCurrent()
        poll()

        s.closeBox()
        runCurrent()
        assertEquals(listOf('c', 's', 'w'), dock.commands)
        dock.arrive()
        poll()
        assertEquals(listOf('c', 's', 'w', 'r'), dock.commands)
    }

    @Test
    fun aManualCommandCancelsTheSequence() = runTest {
        val dock = SimDock(closed)
        val s = live(dock)
        s.openBox()
        runCurrent()

        s.send('9')
        runCurrent()
        assertNull(s.state.value.routine)
        dock.arrive()
        poll()
        assertEquals(listOf('e', '9'), dock.commands, "the stepper must not start")
    }

    @Test
    fun pausingCancelsTheSequence() = runTest {
        val dock = SimDock(closed)
        val s = live(dock)
        s.openBox()
        runCurrent()

        s.pause()
        assertNull(s.state.value.routine)
        s.start()
        dock.arrive()
        poll()
        assertEquals(listOf('e'), dock.commands, "coming back must not restart it")
    }

    @Test
    fun losingTheLinkCancelsTheSequence() = runTest {
        val dock = SimDock(closed)
        val s = live(dock)
        s.openBox()
        runCurrent()

        dock.up = false
        repeat(DockSession.LOST_AFTER) { poll() }
        assertEquals(LinkState.Lost, s.state.value.link)
        assertNull(s.state.value.routine)

        dock.up = true
        dock.arrive()
        poll()
        assertEquals(listOf('e'), dock.commands)
    }

    @Test
    fun aPollSentBeforeTheCommandsReplyIsIgnored() = runTest {
        // FR-8: the poll takes its view of the closed box, then the Open's
        // 'e' goes out and its reply lands, then the old poll answers.
        // Driven by that old view, the sequence would see "idle, not at the
        // top" and call the roof stopped short.
        val dock = SimDock(closed)
        val s = live(dock)
        val gate = CompletableDeferred<Unit>()
        dock.gate = gate
        poll()                                      // a poll is out, holding the closed view

        s.openBox()
        runCurrent()
        assertEquals(listOf('e'), dock.commands)

        gate.complete(Unit)
        runCurrent()

        assertNotNull(s.state.value.routine, "an old poll ended the sequence")
        assertFalse(s.state.value.log.any { it.startsWith("Open stopped") })
        assertEquals("e", s.state.value.status?.dir, "an old poll overwrote the reply")
    }

    @Test
    fun openAndCloseDoNothingWhenTheirButtonIsNotLive() = runTest {
        val dock = SimDock(closed)
        val s = live(dock)
        s.closeBox()                                   // already closed
        runCurrent()
        assertNull(s.state.value.routine)
        assertEquals(emptyList(), dock.commands)
    }
}
