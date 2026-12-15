package com.dronebox.app

import io.ktor.client.engine.mock.*
import io.ktor.http.*
import io.ktor.utils.io.*
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Wi-Fi Connect decision (spec 003, AC-1, AC-2). */
class WifiConnectTest {

    private val status = """{"dir":"s","speed":100,"event":"ready"}"""

    /** A dock answering every request with [code]; [fail] makes it unreachable instead. */
    private fun dock(code: HttpStatusCode, fail: Boolean = false, key: ByteArray? = null) = DockClient(
        key, "dock.local",
        MockEngine { request ->
            if (fail) error("no route to host")
            if (request.url.encodedPath == "/api/nonce") {
                respond(ByteReadChannel("""{"nonce":5}"""), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            } else {
                respond(ByteReadChannel(if (code == HttpStatusCode.OK) status else """{"error":"unauthorized"}"""),
                    code, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        },
    )

    @Test
    fun signingOffOpensTheSessionWithNoKeyPanel() {
        val step = wifiConnectStep(ProbeOutcome.Ok, keyHeld = false)
        assertTrue(step.openSession)
        assertNull(step.prompt)
        assertFalse(step.clearKey)
    }

    @Test
    fun aRefusalWithNoKeyAsksForTheKeyAndStays() {
        val step = wifiConnectStep(ProbeOutcome.Unauthorized, keyHeld = false)
        assertFalse(step.openSession)
        assertEquals(KeyPrompt.NeedsKey, step.prompt)
        assertFalse(step.clearKey)
        assertTrue("BOOT" in step.prompt!!.text && "Pair" in step.prompt!!.text)
    }

    @Test
    fun aRefusedKeyIsClearedAndSaysSo() {
        val step = wifiConnectStep(ProbeOutcome.Unauthorized, keyHeld = true)
        assertFalse(step.openSession)
        assertEquals(KeyPrompt.KeyRefused, step.prompt)
        assertTrue(step.clearKey)
    }

    @Test
    fun anUnreachableDockStillOpensTheSessionAsBefore() {
        val step = wifiConnectStep(ProbeOutcome.Failed(IllegalStateException("timeout")), keyHeld = false)
        assertTrue(step.openSession, "the session shows Lost and retries, as before")
        assertNull(step.prompt)
    }

    @Test
    fun theProbeClassifiesWhatTheDockSays() = runTest {
        assertEquals(ProbeOutcome.Ok, probeDock(dock(HttpStatusCode.OK)))
        assertEquals(ProbeOutcome.Unauthorized, probeDock(dock(HttpStatusCode.Unauthorized)))
        assertEquals(ProbeOutcome.Unauthorized, probeDock(dock(HttpStatusCode.Unauthorized, key = ByteArray(32))))
        assertIs<ProbeOutcome.Failed>(probeDock(dock(HttpStatusCode.OK, fail = true)))
    }

    @Test
    fun anUnsignedSessionRefusedMidwayPointsToTheConnectScreen() = runTest {
        // On the test scheduler, so runCurrent() drives the HTTP call too.
        val config = MockEngineConfig()
        config.dispatcher = StandardTestDispatcher(testScheduler)
        config.addHandler {
            respond(
                ByteReadChannel("""{"error":"unauthorized"}"""), HttpStatusCode.Unauthorized,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val client = DockClient(null, "dock.local", MockEngine(config))
        val s = DockSession(client, "dock.local", signed = false, parent = backgroundScope)
        s.start()
        runCurrent()
        assertEquals(LinkState.Lost, s.state.value.link)
        assertTrue("Connect screen" in s.state.value.message, s.state.value.message)
    }
}
