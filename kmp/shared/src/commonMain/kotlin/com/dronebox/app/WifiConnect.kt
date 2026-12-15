package com.dronebox.app

/*
 * What the Wi-Fi Connect button does after one probe of the dock (spec 003).
 *
 * The device key panel is not on the Connect screen any more: the dock's HTTP
 * signing is compiled out today, so a key does nothing. It comes back exactly
 * when the dock refuses an unsigned or wrongly signed request, so a dock with
 * signing on still gets paired. Plain functions, so the decision is unit tested.
 */

/** How the probe went: one status request with the key the app holds. */
sealed interface ProbeOutcome {
    data object Ok : ProbeOutcome
    /** HTTP 401: the dock wants a signature it did not get, or refused the one it got. */
    data object Unauthorized : ProbeOutcome
    /** Anything else: unreachable, a timeout, a bad answer. The session handles it as before. */
    data class Failed(val cause: Throwable) : ProbeOutcome
}

/** Why the key panel is showing. */
enum class KeyPrompt(val text: String) {
    NeedsKey(
        "This dock asks for its device key. Press BOOT on the dock, join the dock's own Wi-Fi " +
            "(\"drone-in-a-box\"), then tap Pair within 60 s.",
    ),
    KeyRefused(
        "The dock refused this app's key; it may have been given a new one. Press BOOT on the dock, " +
            "join its own Wi-Fi (\"drone-in-a-box\"), then Pair again.",
    ),
}

/** What to do next: open the session, or stay and show the key panel. */
data class WifiConnectStep(val openSession: Boolean, val prompt: KeyPrompt?, val clearKey: Boolean)

fun wifiConnectStep(outcome: ProbeOutcome, keyHeld: Boolean): WifiConnectStep = when (outcome) {
    ProbeOutcome.Ok -> WifiConnectStep(openSession = true, prompt = null, clearKey = false)
    // Not a 401: today's behaviour. The session shows Lost and keeps retrying.
    is ProbeOutcome.Failed -> WifiConnectStep(openSession = true, prompt = null, clearKey = false)
    ProbeOutcome.Unauthorized ->
        if (keyHeld) WifiConnectStep(openSession = false, prompt = KeyPrompt.KeyRefused, clearKey = true)
        else WifiConnectStep(openSession = false, prompt = KeyPrompt.NeedsKey, clearKey = false)
}

/** One status request, classified. Like any poll it may arm the dock's dead-man; nothing is moving yet. */
suspend fun probeDock(client: DockLink): ProbeOutcome = try {
    client.status()
    ProbeOutcome.Ok
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (_: DockUnauthorized) {
    ProbeOutcome.Unauthorized
} catch (e: Throwable) {
    ProbeOutcome.Failed(e)
}
