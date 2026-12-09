package com.wearos.ancsbridge.phone

import android.annotation.SuppressLint
import android.bluetooth.BluetoothSocket
import android.content.Context
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

internal class ClassicPeerChanged : IOException("Selected iPhone changed")

/** Serializes user-initiated OBEX across profiles and closes a blocking socket on cancellation. */
internal object ClassicObexTransport {
    private val operation = Mutex()

    @SuppressLint("MissingPermission")
    suspend fun <T> exchange(context: Context, peer: ClassicPeer, service: UUID,
        block: (BluetoothSocket, () -> Unit) -> T): T = withTimeout(15_000L) {
        operation.withLock {
            suspendCancellableCoroutine { continuation ->
                val checkPeer = {
                    if (!continuation.isActive || !PhoneFeatures.isCurrent(context, peer)) throw ClassicPeerChanged()
                }
                checkPeer()
                val socket = peer.device.createRfcommSocketToServiceRecord(service)
                continuation.invokeOnCancellation { runCatching { socket.close() } }
                Dispatchers.IO.dispatch(continuation.context, Runnable {
                    try {
                        val result = socket.use {
                            checkPeer()
                            it.connect()
                            checkPeer()
                            block(it, checkPeer).also { checkPeer() }
                        }
                        continuation.resume(result)
                    } catch (error: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                    }
                })
            }
        }
    }
}
