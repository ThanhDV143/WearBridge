package com.wearos.ancsbridge.ancs

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.wearos.ancsbridge.ble.BleConnectionManager
import com.wearos.ancsbridge.ble.ReconnectMode

/**
 * Restarts AncsService after device boot if a bonded iPhone exists.
 */
class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "BootReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && AncsService.canStart(context) &&
            !ReconnectMode.isPaused(context) && BleConnectionManager.savedIPhoneAddress(context) != null
        ) {
            Log.i(TAG, "Boot completed, starting AncsService")
            val serviceIntent = Intent(context, AncsService::class.java).apply {
                action = AncsService.ACTION_START
            }
            try {
                context.startForegroundService(serviceIntent)
            } catch (error: IllegalStateException) {
                Log.w(TAG, "Boot recovery unavailable: ${error.javaClass.simpleName}")
            } catch (_: SecurityException) {
                Log.w(TAG, "Boot recovery requires permission")
            }
        }
    }
}
