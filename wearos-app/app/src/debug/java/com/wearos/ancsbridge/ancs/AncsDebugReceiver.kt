package com.wearos.ancsbridge.ancs

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64

/** ADB shell entry point for replaying iPhone notification data on a debug installation. */
class AncsDebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!AncsService.canStart(context)) return
        val service = Intent(context, AncsService::class.java).setAction(intent.action)
        when (intent.action) {
            AncsService.ACTION_DEBUG_EVENT -> {
                val source = intent.getStringExtra(AncsService.EXTRA_DEBUG_SOURCE) ?: return
                val response = intent.getStringExtra(AncsService.EXTRA_DEBUG_RESPONSE)
                try {
                    service.putExtra(AncsService.EXTRA_DEBUG_SOURCE, Base64.decode(source, Base64.NO_WRAP))
                    if (response != null) {
                        service.putExtra(AncsService.EXTRA_DEBUG_RESPONSE, Base64.decode(response, Base64.NO_WRAP))
                    }
                    intent.getStringExtra(AncsService.EXTRA_DEBUG_APP_RESPONSE)?.let {
                        service.putExtra(AncsService.EXTRA_DEBUG_APP_RESPONSE, Base64.decode(it, Base64.NO_WRAP))
                    }
                } catch (_: IllegalArgumentException) {
                    return
                }
            }
            AncsService.ACTION_DEBUG_CONNECTION -> service.putExtra(
                AncsService.EXTRA_DEBUG_STATE, intent.getStringExtra(AncsService.EXTRA_DEBUG_STATE)
            )
            AncsService.ACTION_DEBUG_SOURCE_ICON -> {
                service.putExtra(AncsService.EXTRA_DEBUG_ICON_SOURCE, intent.getStringExtra(AncsService.EXTRA_DEBUG_ICON_SOURCE))
                service.putExtra(AncsService.EXTRA_DEBUG_ICON_IMAGE, intent.getStringExtra(AncsService.EXTRA_DEBUG_ICON_IMAGE))
                service.putExtra(AncsService.EXTRA_DEBUG_ICON_STATUS, intent.getStringExtra(AncsService.EXTRA_DEBUG_ICON_STATUS))
            }
            else -> return
        }
        context.startForegroundService(service)
    }
}
