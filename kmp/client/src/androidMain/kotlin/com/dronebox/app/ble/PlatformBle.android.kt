package com.dronebox.app.ble

/**
 * Android starts at the 23-byte minimum MTU. The dock prefers 256, so ask:
 * a status read then takes two packets instead of twenty, and a signed
 * command fits one write instead of a queued long write.
 */
private val central by lazy {
    KableCentral { onServicesDiscovered { requestMtu(DOCK_MTU) } }
}

private const val DOCK_MTU = 256

actual fun platformBle(): BleCentral? = central
