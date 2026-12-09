package com.wearos.ancsbridge.ancs

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log

/**
 * Receives notification action button presses (positive/negative)
 * and forwards them to AncsService for Control Point writing.
 */
class NotificationActionReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "NotifActionReceiver"
        const val ACTION_POSITIVE = "com.wearos.ancsbridge.ACTION_POSITIVE"
        const val ACTION_NEGATIVE = "com.wearos.ancsbridge.ACTION_NEGATIVE"
        const val EXTRA_NOTIFICATION_UID = "notification_uid"
        const val EXTRA_SESSION = "ancs_session"

        internal fun notificationUri(session: String, uid: Long): Uri = Uri.parse("wearbridge://ancs/$session/$uid")

        /**
         * Intent for a notification action button. It names this receiver explicitly:
         * the receiver is declared without an intent filter, so an implicit intent
         * (action + package only) matches nothing and the button silently does nothing.
         */
        fun intent(context: Context, action: String, notificationUid: Long, session: String): Intent =
            Intent(context, NotificationActionReceiver::class.java)
                .setAction(action)
                .setData(notificationUri(session, notificationUid))
                .putExtra(EXTRA_NOTIFICATION_UID, notificationUid)
                .putExtra(EXTRA_SESSION, session)
    }

    override fun onReceive(context: Context, intent: Intent) {
        val uid = intent.getLongExtra(EXTRA_NOTIFICATION_UID, -1)
        val session = intent.getStringExtra(EXTRA_SESSION) ?: return
        if (uid == -1L) {
            Log.w(TAG, "No notification UID in intent")
            return
        }

        val actionId = when (intent.action) {
            ACTION_POSITIVE -> 0
            ACTION_NEGATIVE -> 1
            else -> {
                Log.w(TAG, "Unknown action: ${intent.action}")
                return
            }
        }

        Log.d(TAG, "Notification action: uid=$uid actionId=$actionId")

        // Forward to service
        val serviceIntent = Intent(context, AncsService::class.java).apply {
            action = AncsService.ACTION_PERFORM_NOTIFICATION_ACTION
            putExtra(EXTRA_NOTIFICATION_UID, uid)
            putExtra(EXTRA_SESSION, session)
            putExtra(AncsService.EXTRA_ACTION_ID, actionId)
        }
        context.startService(serviceIntent)
    }
}
