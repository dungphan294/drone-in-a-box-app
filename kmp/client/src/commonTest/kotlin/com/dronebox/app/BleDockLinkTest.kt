package com.dronebox.app

import com.dronebox.app.ble.AttError
import com.dronebox.app.ble.BleAuthRefused
import com.dronebox.app.ble.BleDockLink
import com.dronebox.app.ble.DockNotBonded
import com.dronebox.app.ble.NonceCursor
import com.dronebox.app.ble.BlePairingClosed
import com.dronebox.app.ble.BleReadRefused
import com.dronebox.app.ble.classify
import com.dronebox.app.ble.readPairingKey
import com.dronebox.app.ble.GattPort
import com.dronebox.app.ble.NonceStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The BLE link against a fake dock that verifies signatures and enforces the
 * firmware's nonce window exactly as auth_verify_blob() does. Spec 002, AC-1..AC-3.
 */
class BleDockLinkTest {

    private val key = ByteArray(32) { (it * 7 + 3).toByte() }

    /** The dock's side of the GATT service, minus the radio. */
    private class FakeDock(val key: ByteArray, var highWater: Long = 256) : GattPort {
        val accepted = mutableListOf<Pair<Long, ByteArray>>()     // nonce, payload, in arrival order
        val frames = mutableListOf<ByteArray>()                   // every frame written, accepted or not
        val provisioned = mutableListOf<String>()
        var connects = 0
        var pairing: ByteArray? = null
        var dropNextReply = false
        var bonded = true                                         // firmware 006 FR-2: status only to a bonded link
        var writeDelayMs = 0L
        var statusJson = """{"dir":"s","speed":100,"event":"ready"}"""
        val tornReads = ArrayDeque<String>()

        override suspend fun connect() { connects++ }

        override suspend fun read(characteristic: String): ByteArray {
            if (characteristic == DockGatt.PAIRING) return pairing ?: throw BleReadRefused("ATT 0x02")
            check(characteristic == DockGatt.STATUS)
            if (!bonded) throw BleReadRefused("ATT 0x02")
            return (tornReads.removeFirstOrNull() ?: statusJson).encodeToByteArray()
        }

        override suspend fun write(characteristic: String, value: ByteArray) {
            if (writeDelayMs > 0) delay(writeDelayMs)
            frames += value
            val nonce = (7 downTo 0).fold(0L) { acc, i -> (acc shl 8) or (value[i].toLong() and 0xFF) }
            val sig = value.copyOfRange(8, 40)
            val payload = value.copyOfRange(40, value.size)
            val path = when (characteristic) {
                DockGatt.COMMAND -> "/ble/cmd"
                DockGatt.PROVISION -> "/ble/provision"
                else -> error("no such characteristic")
            }
            val good = DockCrypto.hmacSha256(key, DockCrypto.canonicalBlob("BLE", path, payload, nonce))
            // auth_nonce_acceptable(): above the mark, and within the window.
            if (!sig.contentEquals(good) || nonce <= highWater || nonce - highWater > NonceCursor.WINDOW) {
                throw BleAuthRefused("ATT 0x05")
            }
            highWater = nonce
            accepted += nonce to payload
            if (characteristic == DockGatt.PROVISION) provisioned += payload.decodeToString()
            if (dropNextReply) { dropNextReply = false; error("connection dropped before the response") }
        }

        override fun close() {}

        val commands: List<Char> get() = accepted.map { it.second[0].toInt().toChar() }.filter { it != '\u0000' }
    }

    private class MemoryNonces(var value: Long? = null) : NonceStore {
        override fun load() = value
        override fun save(nonce: Long) { value = nonce }
    }

    // AC-1 ---------------------------------------------------------------

    @Test
    fun framesAreExactlyWhatDockGattBuilds() = runTest {
        val dock = FakeDock(key, highWater = 100)
        val link = BleDockLink(dock, key, MemoryNonces(100))

        link.status()
        link.send('e')
        link.joinWifi("hotspot", "secret")

        val first = 100 + NonceCursor.REBOOT_MARGIN
        assertContentEquals(DockGatt.commandFrame(key, '\u0000', first), dock.frames[0])
        assertContentEquals(DockGatt.commandFrame(key, 'e', first + 1), dock.frames[1])
        assertContentEquals(DockGatt.provisionFrame(key, "hotspot", "secret", first + 2), dock.frames[2])
        assertEquals(41, dock.frames[1].size, "the firmware's 41-byte command frame")
        assertEquals("hotspot\u0000secret", dock.provisioned.single())
    }

    @Test
    fun statusIsHeartbeatThenReadAndDecodes() = runTest {
        val dock = FakeDock(key)
        dock.statusJson = """{"dir":"e","dutyA":256,"blockedUp":false,"currentMa":612,"unknownField":1,"event":"x"}"""
        val s = BleDockLink(dock, key, MemoryNonces(256)).status()
        assertEquals("e", s.dir)
        assertEquals(612, s.currentMa)
        assertEquals(listOf('\u0000'.code.toByte()), dock.accepted.map { it.second[0] }, "one no-op write per tick")
        assertTrue(dock.connects >= 1)
    }

    // AC-2 ---------------------------------------------------------------

    @Test
    fun storedNonceStartsPastTheRebootJump() = runTest {
        // The dock rebooted: its mark is the persisted value + 256, at most our last + 256.
        val dock = FakeDock(key, highWater = 5_000 + 256)
        val nonces = MemoryNonces(5_000)
        BleDockLink(dock, key, nonces).status()
        assertEquals(1, dock.frames.size, "no probing needed")
        assertEquals(5_000 + 257, dock.highWater)
        assertEquals(5_000 + 257, nonces.value)
    }

    @Test
    fun withNothingStoredItFindsTheMarkInAFewWrites() = runTest {
        val dock = FakeDock(key, highWater = 2_500_000)
        val nonces = MemoryNonces(null)
        BleDockLink(dock, key, nonces).status()

        val n = dock.accepted.single().first
        assertTrue(n > 2_500_000 && n - 2_500_000 <= NonceCursor.STEP)
        assertEquals(n, nonces.value)
        assertTrue(dock.frames.size <= 12, "${dock.frames.size} writes")
    }

    @Test
    fun aSmallDriftIsFoundCheaplyAndBarelyMovesTheMark() = runTest {
        // Another client sent a few hundred signed requests since we last spoke.
        val dock = FakeDock(key, highWater = 5_000 + 900)
        BleDockLink(dock, key, MemoryNonces(5_000)).status()
        val n = dock.accepted.single().first
        assertTrue(n - 5_900 <= 4 * 1_024, "overshoot ${n - 5_900}")
        assertTrue(dock.frames.size <= 4)
    }

    @Test
    fun aRefusalMidSessionReprobesAndRecovers() = runTest {
        val dock = FakeDock(key, highWater = 256)
        val link = BleDockLink(dock, key, MemoryNonces(0))
        link.status()

        dock.highWater += 3_000_000                          // another phone, busy for a while
        link.send('s')

        assertEquals('s', dock.commands.single(), "the STOP itself was the probe, and ran once")
    }

    @Test
    fun theProbeAlwaysLandsInsideTheWindow() = runTest {
        val rnd = Random(42)
        repeat(500) {
            val stored = if (rnd.nextBoolean()) null else rnd.nextLong(0, 5_000_000)
            val mark = (stored ?: 0) + rnd.nextLong(0, 40_000_000)
            val dock = FakeDock(key, highWater = mark)
            BleDockLink(dock, key, MemoryNonces(stored)).status()
            val first = dock.accepted.first().first
            assertTrue(first > mark && first - mark <= NonceCursor.WINDOW, "mark $mark accepted $first")
        }
    }

    @Test
    fun aProbeCutShortResumesWhereItStopped() = runTest {
        val dock = FakeDock(key, highWater = 20_000_000)
        dock.writeDelayMs = 50
        val link = BleDockLink(dock, key, MemoryNonces(null))

        withTimeoutOrNull(300) { link.status() }             // the session's tick limit, scaled down
        val tried = dock.frames.size
        assertTrue(dock.accepted.isEmpty() && tried in 3..8)

        link.status()
        val total = dock.frames.size
        val fresh = FakeDock(key, highWater = 20_000_000).also { BleDockLink(it, key, MemoryNonces(null)).status() }
        assertEquals(fresh.frames.size, total, "the two halves add up to one probe, not two")
    }

    @Test
    fun aWriteWithNoAnswerIsAssumedToHaveLanded() = runTest {
        val dock = FakeDock(key, highWater = 256)
        val link = BleDockLink(dock, key, MemoryNonces(0))
        link.status()

        dock.dropNextReply = true                            // the write lands, its response is lost
        assertFailsWith<IllegalStateException> { link.send('e') }
        val refusedBefore = dock.frames.size - dock.accepted.size

        link.status()
        assertEquals(refusedBefore, dock.frames.size - dock.accepted.size, "no replayed nonce")
    }

    @Test
    fun aWrongKeyGivesUpAndStopsWriting() = runTest {
        val dock = FakeDock(ByteArray(32) { 1 })            // the dock was re-keyed
        val link = BleDockLink(dock, key, MemoryNonces(300))

        assertFailsWith<DockUnauthorized> { link.status() }
        val written = dock.frames.size
        assertEquals(NonceCursor.MAX_REFUSALS, written)

        assertFailsWith<DockUnauthorized> { link.send('e') }
        assertEquals(written, dock.frames.size, "no more writes with a key the dock refuses")
    }

    // AC-3 (link side) -------------------------------------------------------

    @Test
    fun stopRacingAHeartbeatStillArrivesInNonceOrder() = runTest {
        val dock = FakeDock(key)
        dock.writeDelayMs = 30
        val link = BleDockLink(dock, key, MemoryNonces(256))

        val tick = launch { link.status() }
        val stop = launch { link.send('s') }
        tick.join(); stop.join()

        val nonces = dock.accepted.map { it.first }
        assertEquals(nonces.sorted(), nonces)
        assertEquals(2, nonces.size, "neither write was refused as a replay")
        assertTrue('s' in dock.commands)
    }

    @Test
    fun overBluetoothThereIsNoNetOrScan() = runTest {
        val link = BleDockLink(FakeDock(key), key, MemoryNonces(256))
        assertNull(link.net())
        assertFalse(link.canScan)
        assertEquals(LinkKind.Bluetooth, link.kind)
    }

    @Test
    fun aTornStatusReadIsReadAgain() = runTest {
        val dock = FakeDock(key)
        // Two snapshots spliced at the packet boundary: not JSON any more.
        dock.tornReads += """{"dir":"e","currentMa":61{"dir":"e","cur"""
        dock.statusJson = """{"dir":"e","currentMa":615}"""
        assertEquals(615, BleDockLink(dock, key, MemoryNonces(256)).status().currentMa)
    }

    // No bond on the dock's side (FR-16, firmware 006 FR-2) ---------------

    @Test
    fun withNoBondOnTheDockTheLinkStopsWritingButStillSendsStop() = runTest {
        // The key is right, so the dock accepts the writes; it only refuses status.
        val dock = FakeDock(key).apply { bonded = false }
        val link = BleDockLink(dock, key, MemoryNonces(256))

        val e = assertFailsWith<DockNotBonded> { link.status() }
        assertTrue("BOOT" in e.message.orEmpty() && "Pair again" in e.message.orEmpty())
        assertEquals(1, dock.accepted.size, "the one heartbeat before the refused read")

        assertFailsWith<DockNotBonded> { link.status() }
        assertFailsWith<DockNotBonded> { link.send('e') }
        assertFailsWith<DockNotBonded> { link.joinWifi("hotspot", "secret") }
        assertEquals(1, dock.frames.size, "no heartbeat holds the dead-man, no command runs unseen")

        assertFailsWith<DockNotBonded> { link.send('s') }
        assertEquals(listOf('s'), dock.commands, "STOP still goes out")
    }

    // Refusal code (FR-8 amended, AC-8) ---------------------------------------

    @Test
    fun attApplicationError0x80IsARefusedWrite() {
        // Android reports the ATT status number.
        assertTrue(AttError.isAuth(0x80), "current firmware's refusal")
        assertTrue(AttError.isAuth(0x05), "older firmware's refusal")
        assertFalse(AttError.isAuth(AttError.READ_NOT_PERMITTED))
        // iOS reports an NSError; this is the text iOS gives for 0x05 on the bench.
        fun ios(code: Int) = Exception(
            "Error Domain=CBATTErrorDomain Code=$code \"Authentication is insufficient.\""
        )
        assertTrue(classify(ios(128)) is BleAuthRefused)
        assertTrue(classify(ios(5)) is BleAuthRefused)
        assertFalse(classify(ios(2)) is BleAuthRefused)
        assertTrue(classify(ios(2)) is BleReadRefused, "006 FR-2: status refused to a link with no bond")
    }

    // Pairing (FR-5) ---------------------------------------------------------

    @Test
    fun pairingReadsThirtyTwoBytesOrSaysPressBoot() = runTest {
        val dock = FakeDock(key)
        assertFailsWith<BlePairingClosed> { readPairingKey(dock) }

        dock.pairing = key
        assertContentEquals(key, readPairingKey(dock))

        dock.pairing = ByteArray(16)
        assertFailsWith<IllegalStateException> { readPairingKey(dock) }
    }
}
