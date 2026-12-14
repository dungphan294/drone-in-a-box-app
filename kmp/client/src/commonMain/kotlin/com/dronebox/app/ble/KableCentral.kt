package com.dronebox.app.ble

import com.dronebox.app.DockGatt
import com.juul.kable.Advertisement
import com.juul.kable.GattStatusException
import com.juul.kable.Peripheral
import com.juul.kable.PeripheralBuilder
import com.juul.kable.Scanner
import com.juul.kable.UnmetRequirementException
import com.juul.kable.UnmetRequirementReason
import com.juul.kable.WriteType
import com.juul.kable.characteristicOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.uuid.Uuid

/**
 * [BleCentral] on Kable. The only BLE code that touches a radio; everything it
 * hands out is a [GattPort], so the link above it is tested without one.
 *
 * [configure] lets a platform tune the connection, e.g. Android asks for a
 * larger MTU so a status read takes two packets instead of twenty.
 */
class KableCentral(
    private val configure: PeripheralBuilder.() -> Unit = {},
) : BleCentral {

    private val service = Uuid.parse(DockGatt.SERVICE)

    /** The last advertisement heard per dock: Kable opens a peripheral from one. */
    private val heard = mutableMapOf<String, Advertisement>()

    private val scanner = Scanner {
        filters { match { services = listOf(service) } }
    }

    override fun scan(): Flow<BleDock> =
        scanner.advertisements
            .catch { throw unavailable(it) }
            .map { ad ->
                val id = ad.identifier.toString()
                heard[id] = ad
                BleDock(id = id, name = ad.name ?: ad.peripheralName ?: "dock", rssi = ad.rssi)
            }

    override suspend fun open(id: String): GattPort {
        val ad = heard[id]
            ?: withTimeoutOrNull(FIND_TIMEOUT_MS) { scan().first { it.id == id } }?.let { heard[id] }
            ?: throw BleUnavailable("The dock is not in range, or is switched off.")
        return KablePort(Peripheral(ad, configure), service)
    }

    companion object {
        const val FIND_TIMEOUT_MS = 10_000L
    }
}

private class KablePort(private val peripheral: Peripheral, private val service: Uuid) : GattPort {

    override suspend fun connect() {
        guard { peripheral.connect() }
    }

    override suspend fun read(characteristic: String): ByteArray =
        guard { peripheral.read(characteristicOf(service, Uuid.parse(characteristic))) }

    override suspend fun write(characteristic: String, value: ByteArray) {
        guard {
            peripheral.write(characteristicOf(service, Uuid.parse(characteristic)), value, WriteType.WithResponse)
        }
    }

    override fun close() = peripheral.close()

    private suspend fun <T> guard(block: suspend () -> T): T =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw classify(e)
        }
}

/**
 * Turns the platform's failure into one the link understands. Android reports
 * an ATT status number; Apple an NSError whose text carries the code.
 */
internal fun classify(e: Throwable): Throwable {
    val code = (e as? GattStatusException)?.status ?: AttError.appleCode(e.message)
    return when {
        e is UnmetRequirementException -> unavailable(e)
        code == null -> e
        AttError.isAuth(code) -> BleAuthRefused("ATT $code", e)
        code == AttError.READ_NOT_PERMITTED -> BleReadRefused("ATT $code", e)
        else -> e
    }
}

private fun unavailable(e: Throwable): Throwable = when {
    e is BleUnavailable -> e
    e is UnmetRequirementException && e.reason == UnmetRequirementReason.BluetoothDisabled ->
        BleUnavailable("Bluetooth is off. Turn it on, then try again.", e)
    e is UnmetRequirementException ->
        BleUnavailable("Location services are off; this Android version needs them to find Bluetooth devices.", e)
    e is IllegalStateException ->
        BleUnavailable("Bluetooth is not allowed for this app. Allow Nearby devices / Bluetooth in the system settings.", e)
    else -> e
}
