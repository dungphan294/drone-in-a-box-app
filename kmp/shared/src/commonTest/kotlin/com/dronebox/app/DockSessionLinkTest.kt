package com.dronebox.app

import com.dronebox.app.ble.DockNotBonded
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The session over a Bluetooth-shaped link (spec 002, AC-3, session side).
 * The link's own framing, nonces and ordering are covered in BleDockLinkTest.
 */
class DockSessionLinkTest {

    private class FakeLink : DockLink {
        override val kind = LinkKind.Bluetooth
        override val canScan = false
        var ticks = 0
        var scans = 0
        var hang = false
        var refuse = false
        var notBonded = false
        val sent = mutableListOf<Char>()
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun status(): DockStatus {
            ticks++
            if (hang) awaitCancellation()
            if (refuse) throw DockUnauthorized("refused")
            if (notBonded) throw DockNotBonded()
            return DockStatus(event = "ready")
        }

        override suspend fun send(command: Char): DockStatus {
            gate?.await()
            sent += command
            return DockStatus(event = "cmd $command")
        }

        override suspend fun net(): DockNet? = null
        override suspend fun scan(): List<DockNetwork> { scans++; return emptyList() }
        override suspend fun joinWifi(ssid: String, password: String) {}
        override fun close() {}
    }

    private fun TestScope.session(link: FakeLink) =
        DockSession(link, "dock-3f8a", signed = true, parent = backgroundScope)

    @Test
    fun aBluetoothSessionSaysSoAndHasNoScan() = runTest {
        val link = FakeLink()
        val s = session(link)
        s.start()
        runCurrent()
        assertEquals(LinkKind.Bluetooth, s.state.value.kind)
        assertFalse(s.state.value.canScan)
        assertEquals(LinkState.Live, s.state.value.link, "net() is null over BLE and that is fine")

        s.scan()
        runCurrent()
        assertEquals(0, link.scans)
        assertFalse(s.state.value.scanning, "never freezes the controls for a scan that cannot happen")
    }

    @Test
    fun aHungLinkCountsAsMissedTicksAndReadsAsLost() = runTest {
        val link = FakeLink()
        val s = session(link)
        s.start()
        runCurrent()
        link.hang = true

        advanceTimeBy((DockSession.TICK_TIMEOUT_MS + DockSession.POLL_MS) * DockSession.LOST_AFTER + 1)

        assertEquals(LinkState.Lost, s.state.value.link)
        assertTrue("Lost contact" in s.state.value.message)
        assertTrue(link.ticks >= 1 + DockSession.LOST_AFTER, "it kept retrying")
    }

    @Test
    fun pausedMeansNoHeartbeatsSoTheDockStopsTheMotor() = runTest {
        val link = FakeLink()
        val s = session(link)
        s.start()
        advanceTimeBy(DockSession.POLL_MS * 5 + 1)
        assertTrue(link.ticks >= 5, "one heartbeat per 400 ms")
        s.pause()
        val before = link.ticks
        advanceTimeBy(DockSession.POLL_MS * 10)
        assertEquals(before, link.ticks)
    }

    @Test
    fun aRefusedKeySaysPairAgain() = runTest {
        val link = FakeLink().apply { refuse = true }
        val s = session(link)
        s.start()
        runCurrent()
        assertEquals(LinkState.Lost, s.state.value.link)
        assertTrue("Pair again" in s.state.value.message)
    }

    @Test
    fun aDockWithNoBondForThePhoneSaysPressBootAndPairAgain() = runTest {
        val link = FakeLink().apply { notBonded = true }
        val s = session(link)
        s.start()
        runCurrent()
        assertEquals(LinkState.Lost, s.state.value.link)
        val message = s.state.value.message
        assertTrue("BOOT" in message && "Pair again" in message, message)
        assertFalse("wrong key" in message, "the key is right; the bond is what is missing")
    }

    @Test
    fun stopIsNeverDroppedEvenWhileAnotherIsInFlight() = runTest {
        val link = FakeLink().apply { gate = CompletableDeferred() }
        val s = session(link)
        s.send('e')
        s.send('e')                      // stutter: dropped
        s.send('s')
        s.send('s')                      // STOP twice: both go
        runCurrent()
        link.gate!!.complete(Unit)
        runCurrent()
        assertEquals(2, link.sent.count { it == 's' })
        assertEquals(1, link.sent.count { it == 'e' })
    }
}
