package com.dronebox.app

/** How a session reaches the dock. */
enum class LinkKind(val label: String) { Wifi("Wi-Fi"), Bluetooth("Bluetooth") }

/**
 * One way of talking to one dock. The session and every screen work through
 * this, so the control screen behaves identically over Wi-Fi and Bluetooth
 * (spec 002, FR-1).
 *
 * [status] is the liveness tick as well as the read. Over HTTP an authorised
 * poll pets the dock's dead-man; over BLE only an authorised *write* does, so
 * the BLE link writes a signed no-op before it reads. Either way: stop
 * calling it and the dock stops a running motor ~1.5 s later, by design.
 */
interface DockLink {
    val kind: LinkKind

    /** Whether [scan] exists on this link. The dock has no network scan over BLE. */
    val canScan: Boolean

    suspend fun status(): DockStatus

    suspend fun send(command: Char): DockStatus

    /** Where the dock is on the network, or null where the link cannot ask. */
    suspend fun net(): DockNet?

    suspend fun scan(): List<DockNetwork>

    suspend fun joinWifi(ssid: String, password: String)

    fun close()
}
