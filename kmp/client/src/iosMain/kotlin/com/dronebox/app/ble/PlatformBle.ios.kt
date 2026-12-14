package com.dronebox.app.ble

/** CoreBluetooth negotiates the MTU itself, so nothing to tune. */
private val central by lazy { KableCentral() }

actual fun platformBle(): BleCentral? = central
