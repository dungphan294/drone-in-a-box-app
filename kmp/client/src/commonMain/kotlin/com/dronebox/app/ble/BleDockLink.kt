package com.dronebox.app.ble

import com.dronebox.app.DockGatt
import com.dronebox.app.DockLink
import com.dronebox.app.DockNet
import com.dronebox.app.DockNetwork
import com.dronebox.app.DockStatus
import com.dronebox.app.DockUnauthorized
import com.dronebox.app.LinkKind
import com.dronebox.app.dockJson
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.SerializationException
import kotlinx.coroutines.sync.withLock

/**
 * The dock refused a status read on an encrypted link: it holds no bond for
 * this phone (firmware spec 006, FR-2). Signed writes would still be accepted
 * -- the key is right -- so the link stops writing: no heartbeat holds the
 * dead-man, and no command runs that the operator cannot see. STOP still goes.
 */
class DockNotBonded : DockUnauthorized(
    "The dock no longer has a bond for this phone, so it will not show status. " +
        "Press BOOT on the dock, then Pair again.",
)

/** The last nonce the dock accepted from this app, per dock. Not a secret. */
interface NonceStore {
    fun load(): Long?
    fun save(nonce: Long)
}

/**
 * The dock over Bluetooth (spec 002).
 *
 * Every write is signed -- the firmware has no unsigned BLE path -- and every
 * signed write goes out under one lock, in nonce order. Without the lock a
 * STOP and a heartbeat could take nonces n and n+1 and land the other way
 * round, and the dock would refuse the STOP as a replay. With it, STOP waits
 * for at most the one write already on the air.
 *
 * [status] is the liveness tick: a signed no-op (0x00, which the dock's parser
 * ignores) pets the dead-man, because over BLE only an authorised write does,
 * then a read fetches the state. The status notify is not used: the dock sends
 * it only after a command write, and cuts it at MTU - 3 bytes, shorter than
 * the JSON.
 */
class BleDockLink(
    private val port: GattPort,
    private val key: ByteArray,
    private val nonces: NonceStore,
) : DockLink {
    override val kind: LinkKind get() = LinkKind.Bluetooth
    override val canScan: Boolean get() = false

    private val lock = Mutex()

    /** Where the next nonce comes from; outlives each call, so a probe cut short resumes. */
    private val cursor = NonceCursor(nonces.load())

    /** Set by the first refused status read; only a new pairing (a new link) clears it. */
    private var notBonded = false

    override suspend fun status(): DockStatus {
        signed(DockGatt.COMMAND) { heartbeat(it) }
        return readStatus()
    }

    override suspend fun send(command: Char): DockStatus {
        signed(DockGatt.COMMAND, stop = command == STOP) { DockGatt.commandFrame(key, command, it) }
        return readStatus()
    }

    override suspend fun net(): DockNet? = null

    override suspend fun scan(): List<DockNetwork> =
        throw UnsupportedOperationException("The dock cannot scan for networks over Bluetooth. Type the network's name.")

    override suspend fun joinWifi(ssid: String, password: String) {
        signed(DockGatt.PROVISION) { DockGatt.provisionFrame(key, ssid, password, it) }
    }

    override fun close() = port.close()

    /**
     * The JSON is longer than one packet, so the phone reads it in pieces, and
     * the dock renders it afresh for each piece. A value that changed between
     * pieces (the current, a countdown) can tear the text. A torn read nearly
     * always fails to parse, so read once more before giving up.
     */
    private suspend fun readStatus(): DockStatus {
        repeat(STATUS_TRIES - 1) {
            try {
                return decode(readStatusBytes())
            } catch (_: SerializationException) {
                // torn; read again
            }
        }
        return decode(readStatusBytes())
    }

    /**
     * ATT 0x02 on status means the link is encrypted but the dock holds no
     * bond for it (firmware 006, FR-2): not a missed tick, and it does not
     * clear by itself. Before the link is encrypted the dock answers 0x05 or
     * 0x0F instead, which the phone handles by encrypting.
     */
    private suspend fun readStatusBytes(): ByteArray = try {
        port.read(DockGatt.STATUS)
    } catch (_: BleReadRefused) {
        notBonded = true
        throw DockNotBonded()
    }

    private fun decode(bytes: ByteArray): DockStatus =
        dockJson.decodeFromString(DockStatus.serializer(), bytes.decodeToString())

    private fun heartbeat(nonce: Long): ByteArray = DockGatt.commandFrame(key, HEARTBEAT, nonce)

    /**
     * Writes [frame] at the cursor's nonce until the dock accepts it. A
     * refusal means the nonce was at or below the dock's mark, so the cursor
     * tries higher (see [NonceCursor]). The refused writes did nothing; the
     * accepted one acts once.
     */
    private suspend fun signed(
        characteristic: String,
        stop: Boolean = false,
        frame: (Long) -> ByteArray,
    ) = lock.withLock {
        if (cursor.gaveUp) throw DockUnauthorized(REFUSED)
        if (notBonded && !stop) throw DockNotBonded()
        port.connect()
        while (true) {
            val n = cursor.next()
            try {
                port.write(characteristic, frame(n))
            } catch (_: BleAuthRefused) {
                cursor.refused(n)
                if (cursor.gaveUp) throw DockUnauthorized(REFUSED)
                continue
            } catch (e: Throwable) {
                // Cancelled, or the link dropped: it may have landed.
                cursor.uncertain(n)
                throw e
            }
            cursor.accepted(n)
            nonces.save(n)
            return@withLock
        }
    }

    companion object {
        /** A byte the dock's command parser ignores: the write pets the dead-man and changes nothing. */
        const val HEARTBEAT = '\u0000'

        /** The one command still written once the dock has refused status: stopping is always safe. */
        const val STOP = 's'

        const val STATUS_TRIES = 2

        const val REFUSED = "the dock refused every signed write -- wrong key, or the dock was erased"
    }
}
