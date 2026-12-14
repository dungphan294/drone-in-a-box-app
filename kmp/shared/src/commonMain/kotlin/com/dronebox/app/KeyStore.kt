package com.dronebox.app

import com.dronebox.app.ble.NonceStore

/**
 * Device keys, one per Bluetooth dock, kept where the platform keeps secrets
 * (spec 002, FR-6): the Android Keystore and the iOS Keychain. Never in
 * [readPref]/[writePref], which are plain files.
 */
interface DockKeys {
    fun load(id: String): ByteArray?
    fun save(id: String, key: ByteArray)
    fun forget(id: String)
}

/** Android Keystore / iOS Keychain; memory elsewhere, where there is no Bluetooth to need it. */
expect fun platformDockKeys(): DockKeys

/** Gone when the app exits -- the same as the Wi-Fi key has always been. */
class MemoryDockKeys : DockKeys {
    private val keys = mutableMapOf<String, ByteArray>()
    override fun load(id: String) = keys[id]?.copyOf()
    override fun save(id: String, key: ByteArray) { keys[id] = key.copyOf() }
    override fun forget(id: String) { keys.remove(id) }
}

/** A Bluetooth dock this phone has paired with. */
data class KnownDock(val id: String, val name: String)

/**
 * What the app remembers about Bluetooth docks besides the key: their names,
 * and the last nonce each accepted (see BleNonce). Neither is secret, so both
 * live in the ordinary preferences.
 */
class KnownDocks(
    private val read: (String) -> String? = ::readPref,
    private val write: (String, String) -> Unit = ::writePref,
) {
    fun list(): List<KnownDock> =
        read(DOCKS).orEmpty().lines().mapNotNull { line ->
            val tab = line.indexOf('\t')
            if (tab <= 0) null else KnownDock(line.substring(0, tab), line.substring(tab + 1))
        }

    fun remember(dock: KnownDock) = save(list().filter { it.id != dock.id } + dock)

    fun forget(id: String) {
        save(list().filter { it.id != id })
        write(nonceKey(id), "")
    }

    fun nonces(id: String): NonceStore = object : NonceStore {
        override fun load(): Long? = read(nonceKey(id))?.toLongOrNull()
        override fun save(nonce: Long) = write(nonceKey(id), nonce.toString())
    }

    private fun save(docks: List<KnownDock>) =
        write(DOCKS, docks.joinToString("\n") { "${it.id}\t${it.name.replace('\n', ' ').replace('\t', ' ')}" })

    private fun nonceKey(id: String) = "ble.nonce.$id"

    private companion object {
        const val DOCKS = "ble.docks"
    }
}
