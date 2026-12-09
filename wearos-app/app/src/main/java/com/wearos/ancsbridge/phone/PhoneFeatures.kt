package com.wearos.ancsbridge.phone

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.companion.CompanionDeviceManager
import android.content.Context
import com.wearos.ancsbridge.ble.BleConnectionManager
import com.wearos.ancsbridge.ble.ReconnectMode
import com.wearos.ancsbridge.ancs.BridgeDiagnostics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal data class ClassicPeer(val device: BluetoothDevice, val generation: Long)

@SuppressLint("MissingPermission")
internal object PhoneFeatures {
    private const val PREFS = "iphone_features"
    private const val CLASSIC_ADDRESS = "classic_address"
    private const val ANCS_ADDRESS = "ancs_address"
    private val _generation = MutableStateFlow(0L)
    val generation = _generation.asStateFlow()

    fun activePeer(context: Context): ClassicPeer? = selectedIPhone(context)?.let { ClassicPeer(it, generation.value) }

    fun isCurrent(context: Context, peer: ClassicPeer) =
        peer.generation == generation.value && selectedIPhone(context) == peer.device

    fun invalidatePeer() {
        _generation.update { it + 1 }
        BridgeDiagnostics.clearClassic()
        IPhoneInCallService.invalidateObservation()
    }

    fun pairedDevices(context: Context): List<BluetoothDevice> = runCatching {
        context.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices.orEmpty()
            .filter { it.type == BluetoothDevice.DEVICE_TYPE_CLASSIC || it.type == BluetoothDevice.DEVICE_TYPE_DUAL }
            .sortedBy { it.name.orEmpty() }
    }.getOrDefault(emptyList())

    fun selectedIPhone(context: Context): BluetoothDevice? {
        if (ReconnectMode.isPaused(context)) return null
        val ancsAddress = runCatching { BleConnectionManager.savedIPhone(context)?.address }.getOrNull() ?: return null
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (preferences.getString(ANCS_ADDRESS, null) != ancsAddress) return null
        val address = preferences.getString(CLASSIC_ADDRESS, null) ?: return null
        return pairedDevices(context).firstOrNull { it.address == address }
    }

    fun selectIPhone(context: Context, device: BluetoothDevice): Boolean {
        if (ReconnectMode.isPaused(context)) return false
        val ancsAddress = runCatching { BleConnectionManager.savedIPhone(context)?.address }.getOrNull() ?: return false
        if (device !in pairedDevices(context)) return false
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (preferences.getString(CLASSIC_ADDRESS, null) != device.address) clearSelection(context)
        preferences.edit().putString(ANCS_ADDRESS, ancsAddress).putString(CLASSIC_ADDRESS, device.address).apply()
        invalidatePeer()
        return true
    }

    fun clearSelection(context: Context) {
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val address = preferences.getString(CLASSIC_ADDRESS, null)
        preferences.edit().remove(ANCS_ADDRESS).remove(CLASSIC_ADDRESS).apply()
        invalidatePeer()
        if (address == null) return
        val manager = context.getSystemService(CompanionDeviceManager::class.java) ?: return
        runCatching {
            manager.myAssociations.filter { it.deviceMacAddress?.toString().equals(address, ignoreCase = true) }
                .forEach { manager.disassociate(it.id) }
        }
    }
}
