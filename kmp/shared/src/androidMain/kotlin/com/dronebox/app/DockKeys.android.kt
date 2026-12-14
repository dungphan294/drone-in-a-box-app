package com.dronebox.app

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Device keys wrapped by an AES-256-GCM key that lives in the Android
 * Keystore and never leaves it. What reaches the preferences file is only
 * `iv ‖ ciphertext`, useless without that key. A backup restored to another
 * phone carries the blob but not the Keystore key, so there it reads as "no
 * key" and the operator pairs again.
 */
private class KeystoreDockKeys(private val wrapped: SharedPreferences) : DockKeys {

    override fun load(id: String): ByteArray? {
        val blob = wrapped.getString(id, null)?.let { Base64.decode(it, Base64.NO_WRAP) } ?: return null
        return try {
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, wrappingKey(), GCMParameterSpec(128, blob, 0, IV_BYTES))
            cipher.doFinal(blob, IV_BYTES, blob.size - IV_BYTES)
        } catch (_: Exception) {
            null            // the wrapping key was reset (e.g. lock screen removed): pair again
        }
    }

    override fun save(id: String, key: ByteArray) {
        val cipher = Cipher.getInstance(TRANSFORM)
        cipher.init(Cipher.ENCRYPT_MODE, wrappingKey())
        val blob = cipher.iv + cipher.doFinal(key)
        wrapped.edit().putString(id, Base64.encodeToString(blob, Base64.NO_WRAP)).apply()
    }

    override fun forget(id: String) {
        wrapped.edit().remove(id).apply()
    }

    private fun wrappingKey(): SecretKey {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).run { init(spec); generateKey() }
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "dock-device-keys"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
    }
}

private var keys: DockKeys = MemoryDockKeys()

/** Called once by the activity, with [initPrefs]. */
fun initDockKeys(context: Context) {
    keys = KeystoreDockKeys(context.applicationContext.getSharedPreferences("dock-keys", Context.MODE_PRIVATE))
}

actual fun platformDockKeys(): DockKeys = keys
