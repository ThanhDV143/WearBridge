package com.wearos.ancsbridge.phone

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import com.wearos.ancsbridge.ble.BleConnectionManager

@SuppressLint("MissingPermission")
internal object PhoneFeatures {
    private const val PREFS = "iphone_features"
    private const val CLASSIC_ADDRESS = "classic_address"

    fun pairedDevices(context: Context): List<BluetoothDevice> = runCatching {
        context.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices.orEmpty()
            .filter { it.type == BluetoothDevice.DEVICE_TYPE_CLASSIC || it.type == BluetoothDevice.DEVICE_TYPE_DUAL }
            .sortedBy { it.name.orEmpty() }
    }.getOrDefault(emptyList())

    fun selectedIPhone(context: Context): BluetoothDevice? {
        val address = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(CLASSIC_ADDRESS, null)
        val devices = pairedDevices(context)
        if (address != null) return devices.firstOrNull { it.address == address }
        val ancsAddress = runCatching { BleConnectionManager.savedIPhone(context)?.address }.getOrNull()
        return devices.firstOrNull { it.address == ancsAddress }
    }

    fun selectIPhone(context: Context, device: BluetoothDevice) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(CLASSIC_ADDRESS, device.address).apply()
    }
}
