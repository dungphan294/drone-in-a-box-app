package com.dronebox.app.ble

import com.dronebox.app.DockGatt
import kotlinx.coroutines.flow.Flow

/** A dock heard advertising the dock service. [id] is what [BleCentral.open] takes back. */
data class BleDock(val id: String, val name: String, val rssi: Int) {
    /** Same buckets as Wi-Fi networks, so both lists read alike. */
    val bars: Int get() = when {
        rssi >= -55 -> 4
        rssi >= -67 -> 3
        rssi >= -78 -> 2
        else -> 1
    }
}

/** This phone's Bluetooth, as far as finding and opening docks goes. */
interface BleCentral {
    /** Docks as they are heard, repeatedly; collect and cancel. Fails with [BleUnavailable]. */
    fun scan(): Flow<BleDock>

    /** A port to the dock with this [BleDock.id], found by scanning if it was not heard recently. */
    suspend fun open(id: String): GattPort
}

/** Android and iOS have one; desktop and the browser builds return null (spec 002, FR-14). */
expect fun platformBle(): BleCentral?

/** The pairing window is shut on the dock. */
class BlePairingClosed :
    Exception("The dock is not pairing. Press BOOT on the dock, then pair within 60 seconds.")

/**
 * Bond with the dock and read its device key (spec 002, FR-5).
 *
 * The pairing characteristic needs an encrypted link, so the read itself
 * makes the phone bond (the system shows its prompt). The dock answers only
 * while its pairing window is open, and closes the window after one read.
 */
suspend fun readPairingKey(port: GattPort): ByteArray {
    port.connect()
    val key = try {
        port.read(DockGatt.PAIRING)
    } catch (_: BleReadRefused) {
        throw BlePairingClosed()
    }
    if (key.size != 32) throw IllegalStateException("The dock sent a ${key.size}-byte key; expected 32.")
    return key
}
