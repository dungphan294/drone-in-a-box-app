package com.dronebox.app.ble

/** No Bluetooth transport in this build; the connect screen says so (spec 002, FR-14). */
actual fun platformBle(): BleCentral? = null
