package com.wearos.ancsbridge.viewmodel

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.wearos.ancsbridge.BuildConfig
import com.wearos.ancsbridge.ams.AmsMediaSession
import com.wearos.ancsbridge.ancs.AncsService
import com.wearos.ancsbridge.ble.BleConnectionManager
import com.wearos.ancsbridge.ble.BleScanner
import com.wearos.ancsbridge.R
import com.wearos.ancsbridge.model.ConnectionState
import com.wearos.ancsbridge.model.PairingState
import com.wearos.ancsbridge.ble.ReconnectMode
import com.wearos.ancsbridge.phone.PhoneFeatures
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val scanner = BleScanner(application)

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    // Observe the service's shared connection state directly
    val connectionState: StateFlow<ConnectionState> = AncsService.sharedConnectionState
    internal val pairingState = AncsService.pairingState
    internal val paused = AncsService.paused
    internal val hasSavedIPhone = AncsService.hasSavedPeer

    private val _scanStatus = MutableStateFlow("")
    val scanStatus: StateFlow<String> = _scanStatus.asStateFlow()

    private var scanJob: Job? = null
    private var pairingRequested = false

    init {
        AncsService.readPeerState(application)
    }

    /**
     * Scan for the iOS companion for up to 10 seconds and connect to the first match.
     */
    fun scanAndConnect() {
        if (!BuildConfig.LEGACY_COMPANION || _isScanning.value) return
        _isScanning.value = true
        _scanStatus.value = "Looking for WearBridge app..."
        scanJob = viewModelScope.launch {
            try {
                val result = withTimeoutOrNull(10_000L) { scanner.scanForCompanion().first() }
                if (result == null) {
                    _scanStatus.value = "WearBridge app not found.\nOpen it on your iPhone."
                    _isScanning.value = false
                    return@launch
                }
                Log.i("MainViewModel", "Found companion")
                _scanStatus.value = "Found iPhone! Connecting..."
                startBridge(AncsService.ACTION_CONNECT, result.device.address)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _scanStatus.value = getApplication<Application>().getString(R.string.pair_failed)
            } finally {
                _isScanning.value = false
            }
        }
    }

    fun pairWithoutApp() {
        _scanStatus.value = ""
        pairingRequested = true
        startBridge(AncsService.ACTION_PAIR)
    }

    fun showPairWithoutAppPermissionDenied() {
        _scanStatus.value = getApplication<Application>().getString(R.string.pair_permissions_required)
    }

    fun stopScan() {
        scanJob?.cancel()
        scanJob = null
        _isScanning.value = false
    }

    fun confirmPairing() = startBridge(AncsService.ACTION_CONFIRM_PAIRING)

    fun cancelPairing() {
        stopScan()
        _scanStatus.value = ""
        val context = getApplication<Application>()
        if (AncsService.canStart(context) && (pairingRequested || pairingState.value !is PairingState.Idle)) {
            context.startService(Intent(context, AncsService::class.java).setAction(AncsService.ACTION_CANCEL_PAIRING))
        }
        pairingRequested = false
    }

    fun startService() = startBridge(AncsService.ACTION_START)

    fun reconnect() = startBridge(AncsService.ACTION_RECONNECT)

    fun disconnect() = startBridge(AncsService.ACTION_DISCONNECT)

    fun forget() {
        val context = getApplication<Application>()
        if (AncsService.canStart(context)) {
            startBridge(AncsService.ACTION_FORGET)
        } else {
            BleConnectionManager.forgetIPhone(context)
            ReconnectMode.setPaused(context, false)
            PhoneFeatures.clearSelection(context)
            AncsService.readPeerState(context)
        }
    }

    private fun startBridge(action: String, address: String? = null) {
        val context = getApplication<Application>()
        if (!AncsService.canStart(context)) return
        val intent = Intent(context, AncsService::class.java).setAction(action)
        if (address != null) intent.putExtra(AncsService.EXTRA_DEVICE_ADDRESS, address)
        context.startForegroundService(intent)
    }

    /**
     * Clear all WearBridge notifications from the watch.
     * Frees up slots so new notifications can come through.
     */
    fun clearAllNotifications() {
        val context = getApplication<Application>()
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // Cancel all except the foreground service (ID 1) and now-playing notifications
        nm.activeNotifications.forEach { sbn ->
            if (sbn.id != 1 && sbn.id != AmsMediaSession.NOTIFICATION_ID) {
                nm.cancel(sbn.id)
            }
        }
        // Also tell the service to reset its tracking
        val intent = Intent(context, AncsService::class.java).apply {
            action = AncsService.ACTION_CLEAR_ALL
        }
        context.startService(intent)
    }

    override fun onCleared() {
        super.onCleared()
        stopScan()
    }
}
