package com.wearos.ancsbridge.model

internal sealed interface PairingState {
    data object Idle : PairingState
    data class Waiting(val watchName: String, val expiresAt: Long) : PairingState
    data class Confirm(val deviceName: String?) : PairingState
    data object Connecting : PairingState
    data class Failed(val message: Int) : PairingState
}
