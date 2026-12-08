package com.wearos.ancsbridge.phone

import android.bluetooth.BluetoothDevice
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.telecom.Call
import android.telecom.InCallService
import android.telecom.PhoneAccountHandle
import android.telecom.VideoProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class IPhoneInCallService : InCallService() {
    private val callback = object : Call.Callback() {
        override fun onDetailsChanged(call: Call, details: Call.Details) = publish()
        override fun onStateChanged(call: Call, state: Int) = publish()
    }

    override fun onCallAdded(call: Call) {
        call.registerCallback(callback)
        publish()
    }

    override fun onCallRemoved(call: Call) {
        call.unregisterCallback(callback)
        publish()
    }

    override fun onDestroy() {
        calls.forEach { it.unregisterCallback(callback) }
        activeCalls.value = emptyList()
        super.onDestroy()
    }

    private fun publish() {
        activeCalls.value = calls.mapNotNull { call ->
            val details = call.details
            if (details.state !in supportedStates || !isSelectedIPhoneAccount(this, details.accountHandle)) {
                return@mapNotNull null
            }
            RemoteCall(call, details.state, details.callerDisplayName ?: details.handle?.schemeSpecificPart)
        }
    }

    internal data class RemoteCall(val call: Call, val state: Int, val caller: String?)

    companion object {
        private val supportedStates = setOf(Call.STATE_RINGING, Call.STATE_ACTIVE, Call.STATE_HOLDING)
        private val activeCalls = MutableStateFlow<List<RemoteCall>>(emptyList())
        internal val iphoneCalls = activeCalls.asStateFlow()

        internal fun answer(context: Context, remote: RemoteCall) = change(context, remote) { call ->
            if (call.details.state == Call.STATE_RINGING) call.answer(VideoProfile.STATE_AUDIO_ONLY)
        }

        internal fun end(context: Context, remote: RemoteCall) = change(context, remote) { call ->
            when (call.details.state) {
                Call.STATE_RINGING -> call.reject(false, null)
                Call.STATE_ACTIVE, Call.STATE_HOLDING -> call.disconnect()
            }
        }

        private inline fun change(context: Context, remote: RemoteCall, perform: (Call) -> Unit) {
            if (activeCalls.value.any { it.call === remote.call } &&
                isSelectedIPhoneAccount(context, remote.call.details.accountHandle)
            ) perform(remote.call)
        }

        private fun isSelectedIPhoneAccount(context: Context, account: PhoneAccountHandle?): Boolean {
            val device = PhoneFeatures.selectedIPhone(context) ?: return false
            if (account == null || !matchesHfpAccount(account.componentName.className, account.id, device.address)) return false
            val associations = context.getSystemService(CompanionDeviceManager::class.java)?.myAssociations.orEmpty()
            if (associations.none { it.deviceMacAddress?.toString().equals(device.address, ignoreCase = true) }) return false
            val systemFlags = runCatching {
                context.packageManager.getApplicationInfo(account.componentName.packageName, 0).flags
            }.getOrDefault(0)
            return systemFlags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        }
    }
}

internal fun matchesHfpAccount(component: String, accountId: String, selectedAddress: String): Boolean =
    component.endsWith(".HfpClientConnectionService") && accountId.equals(selectedAddress, ignoreCase = true)
