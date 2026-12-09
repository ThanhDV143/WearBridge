package com.wearos.ancsbridge.phone

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.ParcelUuid
import java.util.UUID
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull

internal data class AdvertisedProfiles(val hfp: Boolean, val pbap: Boolean, val map: Boolean, val a2dpSource: Boolean)

@SuppressLint("MissingPermission")
internal suspend fun discoverClassicProfiles(context: Context, peer: ClassicPeer): AdvertisedProfiles? = withTimeoutOrNull(12_000) {
    callbackFlow {
        if (!PhoneFeatures.isCurrent(context, peer)) {
            close()
            return@callbackFlow
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != BluetoothDevice.ACTION_UUID ||
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) != peer.device ||
                    !PhoneFeatures.isCurrent(context, peer)
                ) return
                val uuids = intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID, ParcelUuid::class.java)?.map { it.uuid } ?: return
                trySend(AdvertisedProfiles(HFP_AG in uuids, PbapClient.PSE_UUID in uuids, MAP_MAS in uuids, A2DP_SOURCE in uuids))
            }
        }
        context.registerReceiver(receiver, IntentFilter(BluetoothDevice.ACTION_UUID), Context.RECEIVER_EXPORTED)
        try {
            if (!peer.device.fetchUuidsWithSdp()) close()
            awaitClose()
        } finally {
            context.unregisterReceiver(receiver)
        }
    }.firstOrNull()
}

private val HFP_AG = UUID.fromString("0000111f-0000-1000-8000-00805f9b34fb")
private val A2DP_SOURCE = UUID.fromString("0000110a-0000-1000-8000-00805f9b34fb")
internal val MAP_MAS: UUID = UUID.fromString("00001132-0000-1000-8000-00805f9b34fb")
