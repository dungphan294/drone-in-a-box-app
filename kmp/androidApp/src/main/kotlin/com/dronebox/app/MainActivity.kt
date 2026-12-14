package com.dronebox.app

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts

/**
 * Hosts the shared Compose app. The remote itself -- connect screen, controls,
 * the 400 ms dead-man poll -- lives in :shared, so every platform runs the
 * same code.
 *
 * Polling stops in onStop via the lifecycle the app observes: the dock then
 * stops a running actuator by itself ~1.5 s later, by design.
 */
class MainActivity : ComponentActivity() {

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        // Nothing to do either way. Refused local network: polls time out and
        // the app says it lost contact. Refused Bluetooth: the Bluetooth pane
        // says what to allow in the system settings.
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        initPrefs(this)
        initDockKeys(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        requestPermissions()
        setContent { App(onDarkTheme = ::matchSystemBars) }
    }

    /** Light icons on the dark theme, dark icons on the light one -- whatever the device is set to. */
    private fun matchSystemBars(dark: Boolean) {
        val style = if (dark) SystemBarStyle.dark(Color.TRANSPARENT)
        else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
    }

    /**
     * The local network (the dock over Wi-Fi) and Bluetooth (the dock nearby):
     * one of the two is how the app reaches the dock at all, so ask up front.
     */
    private fun requestPermissions() {
        val wanted = buildList {
            if (Build.VERSION.SDK_INT >= LOCAL_NETWORK_SDK) add(LOCAL_NETWORK)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isNotEmpty()) askPermissions.launch(wanted.toTypedArray())
    }

    private companion object {
        const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
        const val LOCAL_NETWORK_SDK = 37
    }
}
