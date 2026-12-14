@file:OptIn(ExperimentalForeignApi::class)

package com.dronebox.app

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFDictionarySetValue
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFTypeRef
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.create
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.errSecSuccess
import platform.Security.kSecAttrAccessible
import platform.Security.kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnData
import platform.Security.kSecValueData
import platform.posix.memcpy

/**
 * Device keys as Keychain generic passwords, one per dock. ThisDeviceOnly:
 * never in an iCloud Keychain or a backup restored to another phone.
 */
private object KeychainDockKeys : DockKeys {
    private const val SERVICE = "com.dronebox.app.dockkey"

    override fun load(id: String): ByteArray? = withQuery(id) { q ->
        CFDictionarySetValue(q, kSecReturnData, kCFBooleanTrue)
        CFDictionarySetValue(q, kSecMatchLimit, kSecMatchLimitOne)
        memScoped {
            val out = alloc<CFTypeRefVar>()
            if (SecItemCopyMatching(q, out.ptr) != errSecSuccess) return@withQuery null
            (CFBridgingRelease(out.value) as? NSData)?.toByteArray()
        }
    }

    override fun save(id: String, key: ByteArray) {
        forget(id)
        withQuery(id) { q ->
            val data = CFBridgingRetain(key.toNSData())
            CFDictionarySetValue(q, kSecValueData, data)
            CFDictionarySetValue(q, kSecAttrAccessible, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly)
            val status = SecItemAdd(q, null)
            CFRelease(data)
            check(status == errSecSuccess) { "Keychain refused the key ($status)" }
        }
    }

    override fun forget(id: String) {
        withQuery(id) { q -> SecItemDelete(q) }
    }

    /** A query for this dock's item; everything retained here is released after [block]. */
    private fun <T> withQuery(id: String, block: (CFMutableDictionaryRef?) -> T): T {
        val service: CFTypeRef? = CFBridgingRetain(SERVICE)
        val account: CFTypeRef? = CFBridgingRetain(id)
        val q = CFDictionaryCreateMutable(null, 0.convert(), kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
        try {
            CFDictionarySetValue(q, kSecClass, kSecClassGenericPassword)
            CFDictionarySetValue(q, kSecAttrService, service)
            CFDictionarySetValue(q, kSecAttrAccount, account)
            return block(q)
        } finally {
            CFRelease(q)
            CFRelease(service)
            CFRelease(account)
        }
    }

    private fun ByteArray.toNSData(): NSData = usePinned {
        NSData.create(bytes = it.addressOf(0), length = size.convert())
    }

    private fun NSData.toByteArray(): ByteArray = ByteArray(length.toInt()).also { out ->
        if (out.isNotEmpty()) out.usePinned { memcpy(it.addressOf(0), bytes, length) }
    }
}

actual fun platformDockKeys(): DockKeys = KeychainDockKeys
