package com.dronebox.app.ble

/**
 * One connected dock, as far as the BLE link needs it: three operations.
 *
 * Kept this small on purpose. Everything above it -- framing, nonces, the
 * order writes go out in, the liveness tick -- is plain code tested against a
 * fake port. Everything below it is Kable and the radio.
 *
 * Characteristics are named by their UUID strings from [com.dronebox.app.DockGatt].
 */
interface GattPort {
    /** Connect if not connected. Cheap when already connected. */
    suspend fun connect()

    suspend fun read(characteristic: String): ByteArray

    /** Write with response, so a refusal comes back as an exception. */
    suspend fun write(characteristic: String, value: ByteArray)

    fun close()
}

/**
 * The dock refused a signed write: bad signature, or a nonce outside its
 * window. It answers both with ATT "insufficient authentication" (0x05), so
 * the two cannot be told apart from here.
 */
class BleAuthRefused(message: String? = null, cause: Throwable? = null) : Exception(message, cause)

/** The dock refused a read: the pairing characteristic while the window is closed (ATT 0x02). */
class BleReadRefused(message: String? = null, cause: Throwable? = null) : Exception(message, cause)

/** Bluetooth is off, not permitted, or not present. [message] is written for the operator. */
class BleUnavailable(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Which ATT failures mean what. Android reports the status number; Apple
 * reports an NSError whose description carries CBATTErrorDomain and the code.
 */
object AttError {
    const val READ_NOT_PERMITTED = 0x02
    const val INSUFFICIENT_AUTHENTICATION = 0x05
    const val INSUFFICIENT_ENCRYPTION = 0x0F

    /** Android's GATT_AUTH_FAIL; some stacks report a refused signed write this way. */
    const val ANDROID_AUTH_FAIL = 137

    fun isAuth(status: Int): Boolean = status == INSUFFICIENT_AUTHENTICATION || status == ANDROID_AUTH_FAIL

    /** Reads the ATT code out of an Apple NSError description, e.g. `... Domain=CBATTErrorDomain Code=5 ...`. */
    fun appleCode(description: String?): Int? {
        if (description == null || "CBATTErrorDomain" !in description) return null
        return Regex("""Code=(\d+)""").find(description)?.groupValues?.get(1)?.toIntOrNull()
    }
}
