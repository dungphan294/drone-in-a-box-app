package com.dronebox.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dronebox.app.ble.BleCentral
import com.dronebox.app.ble.BleDock
import com.dronebox.app.ble.BleDockLink
import com.dronebox.app.ble.BlePairingClosed
import com.dronebox.app.ble.BleUnavailable
import com.dronebox.app.ble.platformBle
import com.dronebox.app.ble.readPairingKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Pairing with, connecting to and forgetting Bluetooth docks (spec 002,
 * FR-5..FR-7), without any UI, so it is tested with a fake central.
 */
class BleConnector(
    private val central: BleCentral,
    private val keys: DockKeys,
    private val known: KnownDocks,
) {
    /** Bond, read the key, remember the dock, and hand back a live link. */
    suspend fun pair(dock: BleDock): DockLink {
        val port = central.open(dock.id)
        val key = try {
            readPairingKey(port)
        } catch (e: Throwable) {
            port.close()
            throw e
        }
        keys.save(dock.id, key)
        known.remember(KnownDock(dock.id, dock.name))
        return BleDockLink(port, key, known.nonces(dock.id))
    }

    /** A dock paired before: no BOOT press, no prompt. */
    suspend fun connect(dock: KnownDock): DockLink {
        val key = keys.load(dock.id) ?: throw NoKey()
        val port = central.open(dock.id)
        try {
            port.connect()
        } catch (e: Throwable) {
            port.close()
            throw e
        }
        return BleDockLink(port, key, known.nonces(dock.id))
    }

    fun forget(id: String) {
        keys.forget(id)
        known.forget(id)
    }

    class NoKey : Exception("This phone has no key for that dock any more. Forget it, then pair again.")
}

/** What went wrong, in words for the operator. */
private fun bleProblem(e: Throwable): String = when (e) {
    is BlePairingClosed, is BleUnavailable, is BleConnector.NoKey -> e.message.orEmpty()
    else -> "Bluetooth: ${e.describe()}"
}

/**
 * The Bluetooth half of the connect screen: docks paired before, and a
 * search for nearby ones. [onLink] gets a connected link and the dock's name.
 */
@Composable
fun BluetoothPane(onLink: (DockLink, String) -> Unit) {
    val central = remember { platformBle() }
    if (central == null) {
        Panel("Bluetooth") {
            Text(
                "Bluetooth is in the Android and iOS apps. Here, connect over Wi-Fi.",
                color = Dock.Dim, fontSize = 14.sp, lineHeight = 19.sp,
            )
        }
        return
    }
    val known = remember { KnownDocks() }
    val connector = remember { BleConnector(central, platformDockKeys(), known) }
    val scope = rememberCoroutineScope()

    var paired by remember { mutableStateOf(known.list()) }
    val nearby = remember { mutableStateListOf<BleDock>() }
    var searching by remember { mutableStateOf<Job?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }

    fun stopSearch() {
        searching?.cancel()
        searching = null
    }

    fun search() {
        if (searching != null) { stopSearch(); return }
        problem = null
        nearby.clear()
        searching = scope.launch {
            try {
                central.scan().collect { dock ->
                    val i = nearby.indexOfFirst { it.id == dock.id }
                    if (i >= 0) nearby[i] = dock else nearby += dock
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                problem = bleProblem(e)
            } finally {
                searching = null
            }
        }
    }

    fun open(id: String, name: String, how: suspend () -> DockLink) {
        stopSearch()
        busy = id
        problem = null
        scope.launch {
            try {
                onLink(how(), name)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                problem = bleProblem(e)
            } finally {
                busy = null
                paired = known.list()
            }
        }
    }

    DisposableEffect(Unit) { onDispose { searching?.cancel() } }

    if (paired.isNotEmpty()) {
        Panel("Paired docks") {
            for (dock in paired) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(dock.name, color = Dock.Text, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, modifier = Modifier.weight(1f))
                    ActionButton("Forget", onClick = {
                        connector.forget(dock.id)
                        paired = known.list()
                    }, primary = false, enabled = busy == null)
                    ActionButton(
                        if (busy == dock.id) "Connecting…" else "Connect",
                        onClick = { open(dock.id, dock.name) { connector.connect(dock) } },
                        enabled = busy == null,
                    )
                }
            }
        }
    }

    Panel(
        "Nearby",
        trailing = { Chip(if (searching != null) "Stop" else "Find docks", selected = searching != null, onClick = ::search) },
    ) {
        Text(
            "To pair a new dock: press BOOT on the dock, then tap Pair within 60 seconds. " +
                "Your phone will ask to pair with it; accept.",
            color = Dock.Dim, fontSize = 13.sp, lineHeight = 18.sp,
        )
        if (searching != null && nearby.isEmpty()) {
            Text("Looking for docks…", color = Dock.Faint, fontSize = 13.sp)
        }
        for (dock in nearby.sortedByDescending { it.rssi }) {
            val isPaired = paired.any { it.id == dock.id }
            Row(
                Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SignalBars(dock.bars, Dock.Text)
                Column(Modifier.weight(1f)) {
                    Text(dock.name, color = Dock.Text, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    Text(if (isPaired) "Paired · ${dock.rssi} dBm" else "${dock.rssi} dBm", color = Dock.Faint, fontSize = 12.sp)
                }
                ActionButton(
                    if (busy == dock.id) "Pairing…" else if (isPaired) "Pair again" else "Pair",
                    onClick = { open(dock.id, dock.name) { connector.pair(dock) } },
                    primary = !isPaired,
                    enabled = busy == null,
                )
            }
        }
    }

    problem?.let { ProblemNote(it) }
}
