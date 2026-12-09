package com.wearos.ancsbridge.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import com.wearos.ancsbridge.BuildConfig
import com.wearos.ancsbridge.ble.ReconnectMode
import com.wearos.ancsbridge.ui.theme.AncsBridgeTheme
import com.wearos.ancsbridge.viewmodel.MainViewModel

internal val STARTUP_REQUIRED_PERMISSIONS = listOf(
    Manifest.permission.BLUETOOTH_CONNECT,
    Manifest.permission.POST_NOTIFICATIONS,
) + if (BuildConfig.LEGACY_COMPANION) listOf(Manifest.permission.BLUETOOTH_SCAN) else emptyList()

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (missingPermissions(STARTUP_REQUIRED_PERMISSIONS).isEmpty()) {
            viewModel.startService()
        }
    }

    private val pairingPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (missingPermissions(STARTUP_REQUIRED_PERMISSIONS + Manifest.permission.BLUETOOTH_ADVERTISE).isEmpty()) {
            viewModel.pairWithoutApp()
        } else viewModel.showPairWithoutAppPermissionDenied()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestPermissionsIfNeeded()

        setContent {
            AncsBridgeTheme {
                MainScreen(
                    viewModel = viewModel,
                    onPairWithoutApp = ::requestAdvertisePermissionAndPair,
                    onReconnect = ::requestPermissionsAndReconnect
                )
            }
        }
    }

    private fun requestPermissionsIfNeeded() {
        val needed = missingPermissions(STARTUP_REQUIRED_PERMISSIONS)

        if (needed.isEmpty()) {
            viewModel.startService()
        } else {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun requestAdvertisePermissionAndPair() {
        val needed = missingPermissions(STARTUP_REQUIRED_PERMISSIONS + Manifest.permission.BLUETOOTH_ADVERTISE)
        if (needed.isEmpty()) viewModel.pairWithoutApp()
        else pairingPermissionLauncher.launch(needed.toTypedArray())
    }

    private val reconnectPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (missingPermissions(reconnectPermissions()).isEmpty()) viewModel.reconnect()
    }

    private fun requestPermissionsAndReconnect() {
        val needed = missingPermissions(reconnectPermissions())
        if (needed.isEmpty()) viewModel.reconnect()
        else reconnectPermissionLauncher.launch(needed.toTypedArray())
    }

    private fun reconnectPermissions() =
        STARTUP_REQUIRED_PERMISSIONS + if (ReconnectMode.get(this) == ReconnectMode.ADVERTISE) {
            listOf(Manifest.permission.BLUETOOTH_ADVERTISE)
        } else emptyList()

    private fun missingPermissions(permissions: List<String>) = permissions.filter {
        ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
    }
}
