package com.wearos.ancsbridge.phone

import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.CallEndpoint
import android.telecom.InCallService
import android.telecom.PhoneAccountHandle
import androidx.annotation.RequiresApi
import com.wearos.ancsbridge.ancs.BridgeDiagnostics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class IPhoneInCallService : InCallService() {
    private var legacyRoute: Int? = null
    private val callback = object : Call.Callback() {
        override fun onDetailsChanged(call: Call, details: Call.Details) = publish()
        override fun onStateChanged(call: Call, state: Int) = publish()
    }

    override fun onCallAdded(call: Call) {
        if (calls.size == 1) legacyRoute = null
        call.registerCallback(callback)
        publish()
    }

    override fun onCallRemoved(call: Call) {
        if (calls.isEmpty()) legacyRoute = null
        call.unregisterCallback(callback)
        publish()
    }

    @Deprecated("Platform callback on Wear OS versions below API 34")
    override fun onCallAudioStateChanged(audioState: CallAudioState) {
        legacyRoute = audioState.route
        publish()
    }

    @RequiresApi(34)
    override fun onCallEndpointChanged(callEndpoint: CallEndpoint) {
        // Map public endpoint types to the corresponding legacy route bit values.
        legacyRoute = when (callEndpoint.endpointType) {
            CallEndpoint.TYPE_EARPIECE -> CallAudioState.ROUTE_EARPIECE
            CallEndpoint.TYPE_BLUETOOTH -> CallAudioState.ROUTE_BLUETOOTH
            CallEndpoint.TYPE_WIRED_HEADSET -> CallAudioState.ROUTE_WIRED_HEADSET
            CallEndpoint.TYPE_SPEAKER -> CallAudioState.ROUTE_SPEAKER
            else -> null
        }
        publish()
    }

    override fun onDestroy() {
        calls.forEach { it.unregisterCallback(callback) }
        selectedCalls.value = 0
        BridgeDiagnostics.hfp(0, 0)
        super.onDestroy()
    }

    private fun publish() {
        val selected = calls.mapNotNull { call ->
            val details = call.details
            if (details.state !in supportedStates || !isSelectedIPhoneAccount(this, details.accountHandle)) {
                return@mapNotNull null
            }
            details.callCapabilities
        }
        selectedCalls.value = selected.size
        BridgeDiagnostics.hfp(selected.size, selected.fold(0, Int::or), legacyRoute.takeIf { selected.size == 1 && calls.size == 1 })
    }

    companion object {
        private val supportedStates = setOf(Call.STATE_RINGING, Call.STATE_ACTIVE, Call.STATE_HOLDING)
        private val selectedCalls = MutableStateFlow(0)
        internal val matchedCalls = selectedCalls.asStateFlow()
        internal fun invalidateObservation() { selectedCalls.value = 0 }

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
