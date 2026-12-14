package com.dronebox.app

import com.dronebox.app.ble.BleCentral
import com.dronebox.app.ble.BleDock
import com.dronebox.app.ble.BlePairingClosed
import com.dronebox.app.ble.BleReadRefused
import com.dronebox.app.ble.GattPort
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Spec 002, FR-5..FR-7: pair once, reconnect without BOOT, forget everything. */
class BleConnectorTest {
    private val dockKey = ByteArray(32) { (it + 1).toByte() }
    private val dock = BleDock("AA:BB", "dock-3f8a", -60)

    private class Port(var window: ByteArray?) : GattPort {
        var closed = false
        override suspend fun connect() {}
        override suspend fun read(characteristic: String): ByteArray {
            check(characteristic == DockGatt.PAIRING)
            return window?.also { window = null } ?: throw BleReadRefused()   // one-shot, like the dock
        }
        override suspend fun write(characteristic: String, value: ByteArray) {}
        override fun close() { closed = true }
    }

    private class Central(val port: Port) : BleCentral {
        override fun scan(): Flow<BleDock> = flowOf()
        override suspend fun open(id: String): GattPort = port
    }

    private val prefs = mutableMapOf<String, String>()
    private val known = KnownDocks(read = { prefs[it] }, write = { k, v -> prefs[k] = v })
    private val keys = MemoryDockKeys()

    @Test
    fun pairStoresTheKeyAndRemembersTheDock() = runTest {
        val link = BleConnector(Central(Port(dockKey)), keys, known).pair(dock)
        assertEquals(LinkKind.Bluetooth, link.kind)
        assertContentEquals(dockKey, keys.load("AA:BB"))
        assertEquals(listOf(KnownDock("AA:BB", "dock-3f8a")), known.list())
    }

    @Test
    fun aClosedWindowSaysPressBootAndKeepsNothing() = runTest {
        val port = Port(null)
        assertFailsWith<BlePairingClosed> { BleConnector(Central(port), keys, known).pair(dock) }
        assertTrue(port.closed)
        assertNull(keys.load("AA:BB"))
        assertTrue(known.list().isEmpty())
    }

    @Test
    fun reconnectNeedsNoWindowButNeedsTheKey() = runTest {
        val port = Port(dockKey)
        val connector = BleConnector(Central(port), keys, known)
        connector.pair(dock)                                      // the window is now shut

        assertEquals(LinkKind.Bluetooth, connector.connect(KnownDock("AA:BB", "dock-3f8a")).kind)

        connector.forget("AA:BB")
        assertNull(keys.load("AA:BB"))
        assertTrue(known.list().isEmpty())
        assertFailsWith<BleConnector.NoKey> { connector.connect(KnownDock("AA:BB", "dock-3f8a")) }
    }
}
