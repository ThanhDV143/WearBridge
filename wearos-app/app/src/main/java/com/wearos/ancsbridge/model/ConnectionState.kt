package com.wearos.ancsbridge.model

sealed class ConnectionState {
    val isLinkInUse: Boolean
        get() = this is Connecting || this is Bonding || this is Connected

    data object Idle : ConnectionState()
    data object Scanning : ConnectionState()
    data class Connecting(val deviceName: String?) : ConnectionState()
    data class Bonding(val deviceName: String?) : ConnectionState()
    data class Connected(val deviceName: String?) : ConnectionState()
    data object NotificationsUnavailable : ConnectionState() {
        const val HELP = "On iPhone, open Settings → Bluetooth → ⓘ next to the watch and check Share System Notifications."
    }
    data class Disconnected(val reason: String? = null) : ConnectionState()
    data class Error(val message: String) : ConnectionState()
}
