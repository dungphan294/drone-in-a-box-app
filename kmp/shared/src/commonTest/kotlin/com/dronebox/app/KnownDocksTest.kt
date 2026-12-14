package com.dronebox.app

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Spec 002, AC-6: what is remembered per dock, and that Forget removes all of it. */
class KnownDocksTest {
    private val prefs = mutableMapOf<String, String>()
    private val docks = KnownDocks(read = { prefs[it] }, write = { k, v -> prefs[k] = v })

    @Test
    fun remembersRenamesAndForgets() {
        docks.remember(KnownDock("AA:BB", "dock-3f8a"))
        docks.remember(KnownDock("CC:DD", "dock-91c0"))
        docks.remember(KnownDock("AA:BB", "dock-3f8a\troof"))         // same id: replaced, tab made safe
        assertEquals(listOf(KnownDock("CC:DD", "dock-91c0"), KnownDock("AA:BB", "dock-3f8a roof")), docks.list())

        docks.nonces("AA:BB").save(4242)
        assertEquals(4242, docks.nonces("AA:BB").load())
        assertNull(docks.nonces("CC:DD").load())

        docks.forget("AA:BB")
        assertEquals(listOf(KnownDock("CC:DD", "dock-91c0")), docks.list())
        assertNull(docks.nonces("AA:BB").load(), "a forgotten dock starts from a probe")
    }

    @Test
    fun memoryKeysRoundTripAndForget() {
        val keys = MemoryDockKeys()
        val k = ByteArray(32) { it.toByte() }
        keys.save("AA:BB", k)
        k[0] = 99                                                      // caller's copy, not ours
        assertContentEquals(ByteArray(32) { it.toByte() }, keys.load("AA:BB"))
        keys.forget("AA:BB")
        assertNull(keys.load("AA:BB"))
    }
}
