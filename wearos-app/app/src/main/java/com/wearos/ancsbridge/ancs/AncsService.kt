package com.wearos.ancsbridge.ancs

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.IBinder
import android.os.Vibrator
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat
import com.wearos.ancsbridge.ams.AmsMediaSession
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import com.wearos.ancsbridge.AncsApplication
import com.wearos.ancsbridge.BuildConfig
import com.wearos.ancsbridge.accessory.AccessoryReplies
import com.wearos.ancsbridge.R
import com.wearos.ancsbridge.ble.AncsAdvertiser
import com.wearos.ancsbridge.ble.AncsConstants
import com.wearos.ancsbridge.ble.BleConnectionManager
import com.wearos.ancsbridge.ble.BleScanner
import com.wearos.ancsbridge.ble.BondStateReceiver
import com.wearos.ancsbridge.ble.ReconnectMode
import com.wearos.ancsbridge.model.AncsEvent
import com.wearos.ancsbridge.model.AncsNotification
import com.wearos.ancsbridge.model.ConnectionState
import com.wearos.ancsbridge.phone.PhoneFeatures
import com.wearos.ancsbridge.phone.PhoneFeaturesActivity
import com.wearos.ancsbridge.ui.ActiveCallActivity
import com.wearos.ancsbridge.ui.IncomingCallActivity
import com.wearos.ancsbridge.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Foreground service that manages the BLE connection to iPhone and ANCS notification pipeline.
 *
 * Pipeline: BLE scan → connect → bond → subscribe → receive NS events →
 *           fetch attributes via CP → parse DS response → post Android notification
 */
@SuppressLint("MissingPermission")
class AncsService : Service() {

    companion object {
        private const val TAG = "AncsService"
        private const val SERVICE_NOTIFICATION_ID = 1
        private const val NOTIFICATION_ID_BASE = 1000
        private const val EXTRA_NOTIFICATION_SOURCE = "com.wearos.ancsbridge.notificationSource"

        const val ACTION_START = "com.wearos.ancsbridge.START"
        const val ACTION_STOP = "com.wearos.ancsbridge.STOP"
        const val ACTION_CONNECT = "com.wearos.ancsbridge.CONNECT"
        const val ACTION_DISCONNECT = "com.wearos.ancsbridge.DISCONNECT"
        const val ACTION_RECONNECT = "com.wearos.ancsbridge.RECONNECT"
        const val ACTION_PERFORM_NOTIFICATION_ACTION = "com.wearos.ancsbridge.PERFORM_ACTION"
        const val ACTION_SEND_QUICK_REPLY = "com.wearos.ancsbridge.QUICK_REPLY"
        const val ACTION_CLEAR_ALL = "com.wearos.ancsbridge.CLEAR_ALL"
        const val ACTION_ACCESSORY_REPLIES = "com.wearos.ancsbridge.ACCESSORY_REPLIES"
        const val EXTRA_ACCESSORY_ENABLED = "accessory_enabled"
        internal const val ACTION_DEBUG_EVENT = "com.wearos.ancsbridge.DEBUG_EVENT"
        internal const val ACTION_DEBUG_CONNECTION = "com.wearos.ancsbridge.DEBUG_CONNECTION"
        internal const val ACTION_DEBUG_SOURCE_ICON = "com.wearos.ancsbridge.DEBUG_SOURCE_ICON"
        internal const val EXTRA_DEBUG_SOURCE = "debug_source"
        internal const val EXTRA_DEBUG_RESPONSE = "debug_response"
        internal const val EXTRA_DEBUG_STATE = "debug_state"
        internal const val EXTRA_DEBUG_ICON_SOURCE = "debug_icon_source"
        internal const val EXTRA_DEBUG_ICON_IMAGE = "debug_icon_image"
        internal const val EXTRA_DEBUG_ICON_STATUS = "debug_icon_status"
        const val EXTRA_DEVICE_ADDRESS = "device_address"
        const val EXTRA_ACTION_ID = "action_id"
        const val EXTRA_QUICK_REPLY_TEXT = "quick_reply_text"
        const val NOTIFICATION_ID_CALL = 999
        private const val CONTROL_POINT_WRITE_ATTEMPTS = 5
        private const val CONTROL_POINT_RETRY_DELAY_MS = 200L
        private const val ATTRIBUTE_RESPONSE_TIMEOUT_MS = 3_000L
        private const val MAX_PENDING_ATTRIBUTES = 64
        private const val MAX_ACTIVE_NOTIFICATIONS = 20 // Android limit is 25; keep headroom

        private val callApps = setOf(
            "net.whatsapp.WhatsApp", "net.whatsapp.WhatsAppSMB", "com.apple.mobilephone", "com.apple.facetime"
        )
        private val alarmApps = setOf("com.apple.mobiletimer", "com.apple.reminders", "com.apple.mobilecal")

        // ReconnectMode.ADVERTISE: some watches restart Bluetooth without a STATE_CHANGED
        // broadcast (OnePlus Watch 2's co-processor handover), silently dropping the
        // advertising set, so restart it on this cadence while waiting for the iPhone
        private const val ADVERTISE_REFRESH_MS = 60_000L
        private const val ADVERTISE_RETRY_MS = 15_000L

        /** Shared connection state observable by the ViewModel */
        private val _sharedConnectionState = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
        val sharedConnectionState: StateFlow<ConnectionState> = _sharedConnectionState.asStateFlow()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var connectionManager: BleConnectionManager
    private lateinit var scanner: BleScanner
    private lateinit var advertiser: AncsAdvertiser
    private var advertiseJob: Job? = null
    private lateinit var notificationManager: NotificationManager
    private lateinit var vibrator: Vibrator
    private lateinit var amsMediaSession: AmsMediaSession
    private lateinit var accessoryReplies: AccessoryReplies

    private val dataSourceAssembler = DataSourceAssembler()
    private val ancsDateFormat by lazy { SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.US) }
    private val redeliveryFilter = RedeliveryFilter()

    // Track active notification IDs in posting order (oldest first) for auto-cleanup
    private val activeNotificationIds = ArrayDeque<Int>()

    private var activeCallUid: Long = -1
    private var activeCallFlags = 0
    // ANCS uid of the "call in progress" notification, shown as an ongoing activity
    private var ongoingCallUid: Long = -1
    // Keep one queued request per UID and wake the worker when anything can be processed.
    private val attributeRequestsReady = Channel<Unit>(Channel.CONFLATED)
    private val pendingAttributes = LinkedHashMap<Long, AttributeRequest>()
    private var attributeResponse: CompletableDeferred<AncsNotification?>? = null
    private val pendingActions = mutableSetOf<Long>()
    private var sessionGeneration = 0

    private data class AttributeRequest(
        val event: AncsEvent,
        val requestedAttributes: List<Int>,
        val debugResponse: ByteArray?
    )

    override fun onCreate() {
        super.onCreate()
        connectionManager = BleConnectionManager(this)
        scanner = BleScanner(this)
        advertiser = AncsAdvertiser(this)
        notificationManager = getSystemService(NotificationManager::class.java)
        vibrator = getSystemService(Vibrator::class.java)
        accessoryReplies = AccessoryReplies(this, scope, ::refreshSourceIcon)

        // Register bond state receiver
        registerReceiver(connectionManager.bondStateReceiver, BondStateReceiver.intentFilter)
        // Reset on Bluetooth off, reconnect as soon as it comes back on
        registerReceiver(bluetoothStateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))

        // Register PhoneAccount for Telecom framework integration
        // This lets us show incoming calls via the system call UI
        AncsConnectionService.registerPhoneAccount(this)

        startForeground(SERVICE_NOTIFICATION_ID, buildServiceNotification("Starting..."))

        // Listen for Notification Source events
        scope.launch {
            connectionManager.notificationSourceEvents.collect { data ->
                handleNotificationSourceEvent(data)
            }
        }

        // Listen for Data Source events
        scope.launch {
            connectionManager.dataSourceEvents.collect { data ->
                handleDataSourceEvent(data)
            }
        }

        // Listen for companion app call state events (Live Call Status feature)
        scope.launch {
            connectionManager.callStateEvents.collect { data ->
                handleCompanionCallState(data)
            }
        }

        // Update service notification and shared state based on connection state
        scope.launch {
            connectionManager.connectionState.collectLatest { state ->
                updateConnectionState(state)
                // ReconnectMode.ADVERTISE: advertise while the link is down so the iPhone can
                // come back. Not on Idle: it's also the initial value, which can arrive after
                // onStartCommand started advertising; user Disconnect stops it explicitly.
                when (state) {
                    is ConnectionState.Connected -> {
                        stopAdvertising()
                        advertiser.close()
                        accessoryReplies.resume()
                    }
                    is ConnectionState.Connecting,
                    is ConnectionState.Bonding -> stopAdvertising()
                    ConnectionState.NotificationsUnavailable -> {
                        stopAdvertising()
                        advertiser.close()
                    }
                    is ConnectionState.Disconnected, is ConnectionState.Error -> startAdvertisingForBondedIPhone()
                    else -> Unit
                }
            }
        }

        // Mirror the iPhone's playback (AMS) as a local media session
        amsMediaSession = AmsMediaSession(this) { command -> connectionManager.ams.sendCommand(command) }
        scope.launch {
            connectionManager.ams.state.collect { state -> amsMediaSession.update(state) }
        }

        // Start the attribute request processor
        startRequestProcessor()
    }

    private fun updateConnectionState(state: ConnectionState) {
        if (_sharedConnectionState.value is ConnectionState.Connected && state !is ConnectionState.Connected) {
            // ANCS UIDs and their actions are scoped to one session.
            sessionGeneration++
            pendingAttributes.clear()
            attributeResponse?.complete(null)
            dataSourceAssembler.reset()
            activeNotificationIds.forEach(notificationManager::cancel)
            activeNotificationIds.clear()
            if (activeCallUid != -1L) endActiveCall()
            if (ongoingCallUid != -1L) clearOngoingCall()
        }
        _sharedConnectionState.value = state
        val text = when (state) {
            ConnectionState.Idle -> "Idle"
            ConnectionState.Scanning -> "Scanning..."
            is ConnectionState.Connecting -> "Connecting to ${state.deviceName ?: "iPhone"}..."
            is ConnectionState.Bonding -> "Pairing with ${state.deviceName ?: "iPhone"}..."
            is ConnectionState.Connected -> "Connected to ${state.deviceName ?: "iPhone"}"
            ConnectionState.NotificationsUnavailable -> "Paired · notifications unavailable"
            is ConnectionState.Disconnected -> "Disconnected"
            is ConnectionState.Error -> "Error: ${state.message}"
        }
        notificationManager.notify(SERVICE_NOTIFICATION_ID, buildServiceNotification(text))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START, null -> {
                // Try to reconnect to bonded iPhone
                tryReconnectBonded()
            }
            ACTION_CONNECT -> {
                val address = intent.getStringExtra(EXTRA_DEVICE_ADDRESS)
                if (address != null) {
                    val device = scanner.let {
                        val manager = getSystemService(BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager
                        manager.adapter.getRemoteDevice(address)
                    }
                    connectionManager.connect(device)
                }
            }
            ACTION_DISCONNECT -> {
                stopAdvertising()
                advertiser.close()
                connectionManager.disconnect()
            }
            ACTION_RECONNECT -> {
                tryReconnectBonded()
            }
            ACTION_PERFORM_NOTIFICATION_ACTION -> {
                val uid = intent.getLongExtra(NotificationActionReceiver.EXTRA_NOTIFICATION_UID, -1)
                val actionId = intent.getIntExtra(EXTRA_ACTION_ID, -1)
                if (uid != -1L && actionId != -1) {
                    performNotificationAction(uid, actionId)
                }
            }
            ACTION_SEND_QUICK_REPLY -> {
                val replyText = intent.getStringExtra(EXTRA_QUICK_REPLY_TEXT) ?: return START_STICKY
                val callerName = intent.getStringExtra("caller_name") ?: "Unknown"
                val uid = intent.getLongExtra(NotificationActionReceiver.EXTRA_NOTIFICATION_UID, -1)
                performNotificationAction(uid, AncsConstants.ACTION_NEGATIVE) {
                    connectionManager.writeQuickReply("$callerName|$replyText")
                }
            }
            ACTION_DEBUG_EVENT -> if (BuildConfig.DEBUG && _sharedConnectionState.value is ConnectionState.Connected &&
                connectionManager.connectionState.value !is ConnectionState.Connected
            ) {
                intent.getByteArrayExtra(EXTRA_DEBUG_SOURCE)?.let { source ->
                    handleNotificationSourceEvent(source, intent.getByteArrayExtra(EXTRA_DEBUG_RESPONSE))
                }
            }
            ACTION_DEBUG_CONNECTION -> if (BuildConfig.DEBUG && connectionManager.connectionState.value !is ConnectionState.Connected) {
                when (intent.getStringExtra(EXTRA_DEBUG_STATE)) {
                    "connected" -> updateConnectionState(ConnectionState.Connected("ANCS test"))
                    "disconnected" -> updateConnectionState(ConnectionState.Disconnected())
                    "unavailable" -> updateConnectionState(ConnectionState.NotificationsUnavailable)
                }
            }
            ACTION_DEBUG_SOURCE_ICON -> if (BuildConfig.DEBUG && _sharedConnectionState.value is ConnectionState.Connected &&
                connectionManager.connectionState.value !is ConnectionState.Connected
            ) {
                val source = intent.getStringExtra(EXTRA_DEBUG_ICON_SOURCE) ?: return START_STICKY
                intent.getStringExtra(EXTRA_DEBUG_ICON_IMAGE)?.let { accessoryReplies.receiveSourceIcon(source, it) }
                intent.getStringExtra(EXTRA_DEBUG_ICON_STATUS)?.let { accessoryReplies.receiveSourceIconStatus(source, it) }
            }
            ACTION_CLEAR_ALL -> {
                Log.i(TAG, "Clearing all notifications (${activeNotificationIds.size} tracked)")
                activeNotificationIds.forEach { id ->
                    notificationManager.cancel(id)
                }
                activeNotificationIds.clear()
                notificationManager.cancel(NOTIFICATION_ID_CALL)
            }
            ACTION_STOP -> {
                stopAdvertising()
                advertiser.close()
                connectionManager.disconnect()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            ACTION_ACCESSORY_REPLIES -> {
                if (intent.getBooleanExtra(EXTRA_ACCESSORY_ENABLED, false)) accessoryReplies.enable()
                else accessoryReplies.disable()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        updateConnectionState(ConnectionState.Idle)
        stopForeground(STOP_FOREGROUND_REMOVE)
        try {
            unregisterReceiver(connectionManager.bondStateReceiver)
        } catch (_: IllegalArgumentException) { }
        try {
            unregisterReceiver(bluetoothStateReceiver)
        } catch (_: IllegalArgumentException) { }
        amsMediaSession.release()
        accessoryReplies.stop()
        connectionManager.destroy()
        advertiser.close()
        attributeRequestsReady.close()
        scope.cancel()
    }

    /**
     * A Bluetooth restart (toggle, stack crash, OTA, some OEM co-processor handovers) kills
     * every GATT client without an onConnectionStateChange callback, so the service stayed
     * in Connecting/Connected with a dead BluetoothGatt. Reset on OFF, reconnect on ON.
     */
    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    Log.w(TAG, "Bluetooth going off: resetting connection")
                    stopAdvertising()
                    advertiser.close()
                    accessoryReplies.stop("Bluetooth is off")
                    connectionManager.onBluetoothOff()
                }
                BluetoothAdapter.STATE_ON -> {
                    Log.i(TAG, "Bluetooth on: reconnecting")
                    // ADVERTISE mode: restart on the live stack (no-op in AUTO_CONNECT)
                    stopAdvertising()
                    startAdvertisingForBondedIPhone()
                    connectionManager.onBluetoothOn()
                }
            }
        }
    }

    /**
     * [ReconnectMode.ADVERTISE] only: advertise as an ANCS accessory until a bonded iPhone links
     * in, then attach the GATT client to that link. No-op in the default AUTO_CONNECT mode.
     */
    private fun startAdvertisingForBondedIPhone() {
        if (ReconnectMode.get(this) != ReconnectMode.ADVERTISE) return
        if (!scanner.isBluetoothEnabled) return
        if (connectionManager.isUserDisconnected) return
        if (connectionManager.connectionState.value.isLinkInUse) return
        if (advertiseJob?.isActive == true) return
        advertiseJob = scope.launch {
            while (isActive && scanner.isBluetoothEnabled && !connectionManager.connectionState.value.isLinkInUse) {
                if (connectionManager.getBondedIPhone() == null) break
                try {
                    val device = withTimeoutOrNull(ADVERTISE_REFRESH_MS) {
                        advertiser.advertise(background = true).first {
                            it.bondState == BluetoothDevice.BOND_BONDED
                        }
                    }
                    if (device != null) {
                        Log.i(TAG, "Bonded iPhone reconnected: ${device.address}")
                        connectionManager.connect(device, autoReconnect = false)
                        return@launch
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Advertising unavailable: ${e.message}")
                    delay(ADVERTISE_RETRY_MS)
                }
            }
            advertiser.close()
        }
    }

    private fun stopAdvertising() {
        advertiseJob?.cancel()
        advertiseJob = null
    }

    /** Dismisses the call screen, Telecom call and call notification. */
    private fun endActiveCall() {
        activeCallUid = -1
        activeCallFlags = 0
        vibrator.cancel()
        notificationManager.cancel(NOTIFICATION_ID_CALL)
        AncsConnectionService.endActiveCall()
        sendBroadcast(Intent(IncomingCallActivity.ACTION_CALL_ENDED).apply {
            setPackage(packageName)
        })
    }

    private fun tryReconnectBonded() {
        if (connectionManager.connectionState.value.isLinkInUse) return
        val device = connectionManager.getBondedIPhone()
        if (device != null && ReconnectMode.get(this) == ReconnectMode.ADVERTISE) {
            Log.i(TAG, "Found bonded device: ${device.name ?: device.address}, advertising for it")
            connectionManager.allowReconnect()
            startAdvertisingForBondedIPhone()
        } else if (device != null) {
            Log.i(TAG, "Found bonded device: ${device.name ?: device.address}")
            connectionManager.reconnect(device)
        } else {
            Log.i(TAG, "No bonded iPhone found")
        }
    }

    private fun handleNotificationSourceEvent(data: ByteArray, debugResponse: ByteArray? = null) {
        val event = NotificationSourceParser.parse(data) ?: run {
            Log.w(TAG, "Failed to parse NS event")
            return
        }

        Log.d(TAG, "NS event: id=${event.eventId} cat=${event.categoryId} uid=${event.notificationUid}")

        when {
            event.isAdded || event.isModified -> {
                // Skip pre-existing notifications at the NS level — don't even
                // fetch attributes. This avoids GATT writes that trigger system haptics.
                if (event.isPreExisting) {
                    Log.d(TAG, "Skipping pre-existing NS event uid=${event.notificationUid}")
                    return
                }

                if (event.isIncomingCall && !event.isSilent && activeCallUid != event.notificationUid) {
                    // IMMEDIATELY show call screen — don't wait for attribute fetch.
                    // The NS payload already tells us it's a call. We'll update
                    // the caller name later if attributes arrive in time.
                    Log.i(TAG, "Incoming call NS event (cat=1) uid=${event.notificationUid} — showing call screen NOW")
                    showIncomingCall(AncsNotification(
                        uid = event.notificationUid,
                        categoryId = event.categoryId,
                        eventFlags = event.eventFlags,
                        appIdentifier = "com.apple.mobilephone",
                        title = "Incoming Call",
                        subtitle = null,
                        message = "",
                        date = null,
                        appDisplayName = "Phone",
                        positiveActionLabel = "Answer on iPhone".takeIf { event.hasPositiveAction },
                        negativeActionLabel = "Decline".takeIf { event.hasNegativeAction }
                    ), attributesPending = true)
                }

                // Build list of attributes to request
                val attrs = mutableListOf(
                    AncsConstants.ATTR_APP_IDENTIFIER,
                    AncsConstants.ATTR_TITLE,
                    AncsConstants.ATTR_SUBTITLE,
                    AncsConstants.ATTR_MESSAGE,
                    AncsConstants.ATTR_DATE
                )
                if (event.hasPositiveAction) attrs.add(AncsConstants.ATTR_POSITIVE_ACTION_LABEL)
                if (event.hasNegativeAction) attrs.add(AncsConstants.ATTR_NEGATIVE_ACTION_LABEL)

                // Enqueue attribute fetch (for all notifications including calls)
                pendingAttributes.remove(event.notificationUid)
                if (pendingAttributes.size < MAX_PENDING_ATTRIBUTES) {
                    pendingAttributes[event.notificationUid] = AttributeRequest(event, attrs, debugResponse)
                    attributeRequestsReady.trySend(Unit)
                } else {
                    Log.w(TAG, "ANCS attribute request queue full")
                }
            }
            event.isRemoved -> {
                pendingAttributes.remove(event.notificationUid)
                // Cancel the Android notification and remove from tracking
                val removedId = notificationIdForUid(event.notificationUid)
                notificationManager.cancel(removedId)
                activeNotificationIds.remove(removedId)
                if (event.notificationUid == ongoingCallUid) {
                    Log.i(TAG, "Call in progress ended uid=${event.notificationUid}")
                    clearOngoingCall()
                }

                // If this was the call on screen, dismiss everything (not for another
                // call ending while a second one rings: call waiting).
                if (activeCallUid == event.notificationUid) {
                    Log.i(TAG, "Call ended (REMOVE) uid=${event.notificationUid}")
                    endActiveCall()
                }
            }
        }
    }

    /**
     * Handle call state pushed from the iOS companion app via BLE.
     * This is the "Live Call Status" feature. ANCS modifications alone do not confirm an answer.
     * Values: 0x00=idle, 0x01=ringing, 0x02=active (answered), 0x03=ended
     */
    private fun handleCompanionCallState(data: ByteArray) {
        if (data.isEmpty()) return
        val state = data[0]
        Log.i(TAG, "Companion call state: ${when (state) {
            AncsConstants.CALL_STATE_RINGING -> "ringing"
            AncsConstants.CALL_STATE_ACTIVE -> "active"
            AncsConstants.CALL_STATE_ENDED -> "ended"
            else -> "idle"
        }}")

        when (state) {
            AncsConstants.CALL_STATE_ACTIVE -> {
                // Call was answered on iPhone — transition overlay
                if (activeCallUid != -1L) {
                    Log.i(TAG, "Companion: call answered on iPhone, transitioning overlay")
                    vibrator.cancel()
                    notificationManager.cancel(NOTIFICATION_ID_CALL)
                    AncsConnectionService.endActiveCall()
                    sendBroadcast(Intent(IncomingCallActivity.ACTION_CALL_ANSWERED).apply {
                        setPackage(packageName)
                    })
                }
            }
            AncsConstants.CALL_STATE_ENDED -> {
                // Call ended on iPhone — dismiss everything
                if (activeCallUid != -1L) {
                    Log.i(TAG, "Companion: call ended on iPhone, dismissing overlay")
                    endActiveCall()
                }
            }
        }
    }

    private fun handleDataSourceEvent(data: ByteArray) {
        val response = attributeResponse ?: return
        if (!response.isCompleted) dataSourceAssembler.onDataReceived(data)?.let(response::complete)
    }

    private fun startRequestProcessor() {
        scope.launch {
            for (signal in attributeRequestsReady) {
                while (true) {
                    val request = pendingAttributes.values.firstOrNull() ?: break
                    processAttributeRequest(request)
                }
            }
        }
    }

    private suspend fun processAttributeRequest(request: AttributeRequest) {
        val event = request.event
        if (pendingAttributes[event.notificationUid] !== request) return
        val response = CompletableDeferred<AncsNotification?>()
        attributeResponse = response

        // Prepare the assembler to expect this response
        dataSourceAssembler.expectNotificationAttributes(
            uid = event.notificationUid,
            requestedAttributes = request.requestedAttributes,
            category = event.categoryId,
            flags = event.eventFlags
        )

        // Write the Control Point request
        val cpData = ControlPointWriter.buildGetNotificationAttributes(
            uid = event.notificationUid,
            hasPositiveAction = event.hasPositiveAction,
            hasNegativeAction = event.hasNegativeAction
        )

        try {
            val written = if (BuildConfig.DEBUG && request.debugResponse != null) {
                val split = minOf(7, request.debugResponse.size)
                handleDataSourceEvent(request.debugResponse.copyOfRange(0, split))
                handleDataSourceEvent(request.debugResponse.copyOfRange(split, request.debugResponse.size))
                true
            } else {
                writeControlPointWithRetry(cpData) { pendingAttributes[event.notificationUid] === request }
            }
            val notification = if (written) {
                withTimeoutOrNull(ATTRIBUTE_RESPONSE_TIMEOUT_MS) { response.await() }
            } else null
            if (pendingAttributes[event.notificationUid] === request) {
                pendingAttributes.remove(event.notificationUid)
                if (notification != null) postNotification(notification, event.isModified)
                else Log.w(TAG, "No ANCS attributes for uid=${event.notificationUid}")
            }
        } finally {
            attributeResponse = null
            dataSourceAssembler.reset()
        }
    }

    private fun postNotification(notification: AncsNotification, isUpdate: Boolean) {
        val isSilent = notification.eventFlags and AncsConstants.EVENT_FLAG_SILENT != 0

        // Resolve app display name if not cached
        val appName = resolveAppName(notification.appIdentifier)
        val updatedNotification = notification.copy(appDisplayName = appName)

        // Detect incoming calls by category OR by message content
        // WhatsApp sends calls as cat=4 (Social) with "☎" or "Incoming" in message
        // Regular phone may send as cat=1 (IncomingCall) or cat=2 with "Incoming" content
        val isIncomingCall = CallDetection.isIncomingCall(
            categoryId = notification.categoryId,
            appIdentifier = notification.appIdentifier,
            title = notification.title,
            message = notification.message,
            positiveActionLabel = notification.positiveActionLabel,
            callApps = callApps
        )

        if (isIncomingCall && !isSilent) {
            showIncomingCall(updatedNotification)
            return
        }

        // iOS re-adds some notifications under a new uid without the PreExisting flag
        // (the Phone app's missed call, after every call). Announce each one once.
        val notifId = notificationIdForUid(notification.uid)
        if (redeliveryFilter.isRedelivery(notification) && !(isUpdate && notifId in activeNotificationIds)) {
            Log.d(TAG, "Skipping redelivered notification uid=${notification.uid}")
            return
        }

        // Route alarm/timer apps to the schedule channel regardless of ANCS category
        val channelId = when {
            isSilent -> AncsApplication.CHANNEL_SILENT
            notification.appIdentifier in alarmApps -> AncsApplication.CHANNEL_SCHEDULE
            else -> AncsApplication.channelForCategory(notification.categoryId)
        }
        val iconResId = AppIconMapper.getIconResId(notification.appIdentifier, notification.categoryId)
        Log.d(TAG, "Icon mapping: app='${notification.appIdentifier}' cat=${notification.categoryId} -> resId=$iconResId (default=${R.drawable.ic_notification_default})")

        val notificationScreen = if (notification.appIdentifier == "com.apple.MobileSMS" && PhoneFeatures.selectedIPhone(this) != null) {
            PhoneFeaturesActivity.intent(this, PhoneFeaturesActivity.SMS)
        } else Intent(this, MainActivity::class.java)
        val contentIntent = PendingIntent.getActivity(
            this, notifId, notificationScreen,
            PendingIntent.FLAG_IMMUTABLE
        )

        // Layout: contentTitle = sender, contentText = message preview, subText = app name
        val senderName = notification.title.ifEmpty { notification.appDisplayName ?: notification.appIdentifier }
        val messagePreview = notification.message.ifEmpty { notification.subtitle ?: "" }
        val notifTime = parseAncsDate(notification.date)

        val builder = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(iconResId)
            .setContentTitle(senderName)
            .setContentText(messagePreview)
            .setSubText(appName ?: notification.appIdentifier)
            .setWhen(notifTime)
            .setShowWhen(true)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(androidCategory(notification.categoryId))
            // Each notification gets a unique group key to prevent Android's auto-grouping.
            // Auto-grouping adds SILENT flag via GROUP_ALERT_SUMMARY which kills
            // heads-up overlays, vibration, and sound on ALL child notifications.
            .setGroup("ancs_${notification.uid}")
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_ALL)
        if (isSilent) builder.setSilent(true)

        // MessagingStyle — Samsung One UI Watch renders this with message body
        // in the heads-up overlay, matching native Android-paired notification style.
        // BigTextStyle only shows body in expanded view, not the overlay.
        if (messagePreview.isNotEmpty()) {
            val person = androidx.core.app.Person.Builder()
                .setName(senderName)
                .build()
            builder.setStyle(
                NotificationCompat.MessagingStyle(person)
                    // Without a conversation title, OnePlus's watch UI prints "null" in the header
                    .setConversationTitle(appName ?: notification.appIdentifier)
                    .addMessage(messagePreview, notifTime, person)
            )
        } else if (notification.message.isNotEmpty()) {
            builder.setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(notification.message)
                    .setBigContentTitle(senderName)
                    .setSummaryText(appName)
            )
        }

        // Add action buttons if available
        if (!notification.positiveActionLabel.isNullOrBlank()) {
            val positiveIntent = PendingIntent.getBroadcast(
                this, notifId,
                NotificationActionReceiver.intent(this, NotificationActionReceiver.ACTION_POSITIVE, notification.uid),
                PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(R.drawable.ic_check, notification.positiveActionLabel, positiveIntent)
        }

        if (!notification.negativeActionLabel.isNullOrBlank()) {
            val negativeIntent = PendingIntent.getBroadcast(
                this, notifId + 500_000,
                NotificationActionReceiver.intent(this, NotificationActionReceiver.ACTION_NEGATIVE, notification.uid),
                PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(R.drawable.ic_close, notification.negativeActionLabel, negativeIntent)
        }

        // Auto-cleanup: evict oldest notifications if approaching the system cap
        activeNotificationIds.remove(notifId)
        evictOldestIfNeeded()

        if (notification.categoryId == AncsConstants.CATEGORY_ACTIVE_CALL) {
            showAsOngoingCall(notification, senderName, notifId, builder)
        }

        applySourceIcon(builder, notification.appIdentifier)
        notificationManager.notify(notifId, builder.build())
        // An update (MODIFIED) re-posts the same ID: keep one entry per notification.
        activeNotificationIds.addLast(notifId)
    }

    private fun applySourceIcon(builder: NotificationCompat.Builder, source: String, logFallback: Boolean = true) {
        builder.addExtras(Bundle().apply { putString(EXTRA_NOTIFICATION_SOURCE, source) })
        val bitmap = accessoryReplies.sourceIcon(source)
        if (bitmap != null) {
            builder.setSmallIcon(IconCompat.createWithBitmap(bitmap)).setLargeIcon(bitmap)
        } else if (logFallback) {
            accessoryReplies.logSourceIconFallback(source)
        }
    }

    private fun refreshSourceIcon(source: String, bitmap: Bitmap) {
        val icon = Icon.createWithBitmap(bitmap)
        for (posted in notificationManager.activeNotifications) {
            if (!source.equals(posted.notification.extras.getString(EXTRA_NOTIFICATION_SOURCE), ignoreCase = true)) continue
            val updated = Notification.Builder.recoverBuilder(this, posted.notification)
                .setSmallIcon(icon)
                .setLargeIcon(icon)
                .setOnlyAlertOnce(true)
                .build()
            notificationManager.notify(posted.tag, posted.id, updated)
        }
    }

    /**
     * Evict the oldest notifications to stay under the system limit.
     * Keeps MAX_ACTIVE_NOTIFICATIONS slots, leaving room for service + call notifications.
     */
    private fun evictOldestIfNeeded() {
        while (activeNotificationIds.size >= MAX_ACTIVE_NOTIFICATIONS) {
            val oldId = activeNotificationIds.removeFirst()
            notificationManager.cancel(oldId)
            Log.d(TAG, "Auto-evicted oldest notification id=$oldId (${activeNotificationIds.size} active)")
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun showIncomingCall(notification: AncsNotification, attributesPending: Boolean = false) {
        val callerName = notification.title.ifEmpty { "Incoming Call" }
        val appName = notification.appDisplayName ?: "Phone"

        val isNew = activeCallUid != notification.uid
        val canAnswer = notification.eventFlags and AncsConstants.EVENT_FLAG_POSITIVE_ACTION != 0
        val canDecline = notification.eventFlags and AncsConstants.EVENT_FLAG_NEGATIVE_ACTION != 0
        val canQuickReply = !attributesPending && canDecline && connectionManager.canQuickReply &&
            notification.appIdentifier == "com.apple.mobilephone"
        if (isNew && activeCallUid != -1L) AncsConnectionService.endActiveCall()
        activeCallUid = notification.uid
        activeCallFlags = notification.eventFlags

        // 2. Directly launch call activity — the Telecom self-managed connection
        //    grants us the background activity start exception
        val callIntent = Intent(this, IncomingCallActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_NO_USER_ACTION or
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            putExtra(IncomingCallActivity.EXTRA_CALLER_NAME, callerName)
            putExtra(IncomingCallActivity.EXTRA_NOTIFICATION_UID, notification.uid)
            putExtra(IncomingCallActivity.EXTRA_APP_NAME, appName)
            putExtra(IncomingCallActivity.EXTRA_CAN_ANSWER, canAnswer)
            putExtra(IncomingCallActivity.EXTRA_CAN_DECLINE, canDecline)
            putExtra(IncomingCallActivity.EXTRA_CAN_QUICK_REPLY, canQuickReply)
        }
        if (isNew) {
            if (canAnswer && canDecline) {
                // The self-managed Telecom connection also allows the call UI to launch in the background.
                AncsConnectionService.reportIncomingCall(this, notification.uid, callerName, appName)
            }
            try {
                startActivity(callIntent)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start IncomingCallActivity", e)
            }
        } else {
            AncsConnectionService.activeConnection?.updateCallerName(callerName)
            sendBroadcast(Intent(IncomingCallActivity.ACTION_CALLER_NAME_UPDATED).apply {
                setPackage(packageName)
                putExtras(callIntent)
            })
        }

        // 3. Post CallStyle notification as fallback
        val fullScreenPendingIntent = PendingIntent.getActivity(
            this, notificationIdForUid(notification.uid), callIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val declinePendingIntent = PendingIntent.getBroadcast(
            this, notificationIdForUid(notification.uid),
            NotificationActionReceiver.intent(this, NotificationActionReceiver.ACTION_NEGATIVE, notification.uid),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val caller = androidx.core.app.Person.Builder()
            .setName(callerName)
            .setImportant(true)
            .build()
        val callNotification = NotificationCompat.Builder(this, AncsApplication.CHANNEL_INCOMING_CALL)
            .setSmallIcon(R.drawable.ic_phone)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(Notification.CATEGORY_CALL)
            .setContentIntent(fullScreenPendingIntent)
            .setFullScreenIntent(fullScreenPendingIntent, true)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        if (canAnswer && canDecline) {
            callNotification.setStyle(NotificationCompat.CallStyle.forIncomingCall(
                caller, declinePendingIntent, fullScreenPendingIntent
            ))
        } else {
            callNotification.setContentTitle(callerName).setContentText("Incoming call · $appName")
            if (canAnswer) callNotification.addAction(R.drawable.ic_call_answer, "Answer on iPhone", fullScreenPendingIntent)
            if (canDecline) callNotification.addAction(R.drawable.ic_call_decline, "Decline", declinePendingIntent)
        }
        applySourceIcon(callNotification, notification.appIdentifier, logFallback = !attributesPending)
        notificationManager.notify(NOTIFICATION_ID_CALL, callNotification.build())
    }


    /**
     * A read or subscription on the same link can temporarily make the stack busy.
     * Retry only rejected writes that the stack confirms were never queued.
     */
    private suspend fun writeControlPointWithRetry(data: ByteArray, stillCurrent: () -> Boolean): Boolean {
        repeat(CONTROL_POINT_WRITE_ATTEMPTS) { attempt ->
            if (!stillCurrent()) return false
            when (connectionManager.writeControlPoint(data)) {
                BleConnectionManager.ControlPointWrite.ACKNOWLEDGED -> return true
                BleConnectionManager.ControlPointWrite.FAILED -> return false
                BleConnectionManager.ControlPointWrite.NOT_QUEUED -> Unit
            }
            if (attempt < CONTROL_POINT_WRITE_ATTEMPTS - 1) {
                delay(CONTROL_POINT_RETRY_DELAY_MS)
            }
        }
        return false
    }

    private fun performNotificationAction(uid: Long, actionId: Int, onAcknowledged: (() -> Unit)? = null) {
        if (actionId != AncsConstants.ACTION_POSITIVE && actionId != AncsConstants.ACTION_NEGATIVE) return
        val generation = sessionGeneration
        val callFlag = if (actionId == AncsConstants.ACTION_POSITIVE) AncsConstants.EVENT_FLAG_POSITIVE_ACTION
            else AncsConstants.EVENT_FLAG_NEGATIVE_ACTION
        val stillCurrent = {
            generation == sessionGeneration && uid != -1L &&
                ((activeCallUid == uid && activeCallFlags and callFlag != 0) ||
                    notificationIdForUid(uid) in activeNotificationIds)
        }
        if (!stillCurrent() || !pendingActions.add(uid)) return
        val data = ControlPointWriter.buildPerformNotificationAction(uid, actionId)
        scope.launch {
            try {
                if (writeControlPointWithRetry(data, stillCurrent)) {
                    if (generation == sessionGeneration) onAcknowledged?.invoke()
                    // iOS owns the notification and call lifecycle. Wait for its state event.
                } else if (stillCurrent()) {
                    Log.w(TAG, "iPhone action unconfirmed for uid=$uid")
                    Toast.makeText(this@AncsService, "iPhone action unconfirmed", Toast.LENGTH_SHORT).show()
                }
            } finally {
                pendingActions.remove(uid)
            }
        }
    }

    private fun resolveAppName(appIdentifier: String): String? {
        if (appIdentifier.isEmpty()) return null
        return knownAppNames[appIdentifier] ?: appIdentifier.substringAfterLast('.')
    }

    private fun buildNotificationText(notification: AncsNotification): String {
        return buildString {
            if (notification.title.isNotEmpty()) {
                append(notification.title)
            }
            if (!notification.subtitle.isNullOrEmpty()) {
                if (isNotEmpty()) append(": ")
                append(notification.subtitle)
            }
            if (notification.message.isNotEmpty()) {
                if (isNotEmpty()) append("\n")
                append(notification.message)
            }
        }
    }

    private fun parseAncsDate(date: String?): Long {
        if (date == null) return System.currentTimeMillis()
        return try {
            val zone = TimeZone.getDefault()
            if (ancsDateFormat.timeZone != zone) ancsDateFormat.timeZone = zone
            ancsDateFormat.parse(date)?.time ?: System.currentTimeMillis()
        } catch (_: Exception) {
            System.currentTimeMillis()
        }
    }

    /**
     * A call in progress on the iPhone: pin its notification and publish it as an ongoing
     * activity, so the watch face shows a chip that opens a screen with a hang-up button.
     * Swiping the notification away would otherwise lose the only way to end the call
     * from the watch.
     */
    private fun showAsOngoingCall(
        notification: AncsNotification,
        callerName: String,
        notifId: Int,
        builder: NotificationCompat.Builder
    ) {
        val touchIntent = PendingIntent.getActivity(
            this, notifId,
            Intent(this, ActiveCallActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(ActiveCallActivity.EXTRA_CALLER_NAME, callerName)
                putExtra(ActiveCallActivity.EXTRA_NOTIFICATION_UID, notification.uid)
                putExtra(ActiveCallActivity.EXTRA_END_LABEL, notification.negativeActionLabel)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        builder
            .setOngoing(true)
            .setAutoCancel(false)
            .setCategory(Notification.CATEGORY_CALL)
            .setContentIntent(touchIntent)
            // The user just answered on the iPhone; no need to buzz the watch about it
            .setSilent(true)

        OngoingActivity.Builder(applicationContext, notifId, builder)
            .setStaticIcon(R.drawable.ic_phone)
            .setTouchIntent(touchIntent)
            .setStatus(Status.Builder().addTemplate(callerName).build())
            .build()
            .apply(applicationContext)

        ongoingCallUid = notification.uid
        Log.i(TAG, "Showing call in progress as ongoing activity uid=${notification.uid}")
    }

    private fun clearOngoingCall() {
        ongoingCallUid = -1
        sendBroadcast(Intent(ActiveCallActivity.ACTION_ACTIVE_CALL_ENDED).apply {
            setPackage(packageName)
        })
    }

    private fun androidCategory(categoryId: Int): String = when (categoryId) {
        AncsConstants.CATEGORY_INCOMING_CALL -> Notification.CATEGORY_CALL
        AncsConstants.CATEGORY_MISSED_CALL -> Notification.CATEGORY_MISSED_CALL
        AncsConstants.CATEGORY_VOICEMAIL -> Notification.CATEGORY_VOICEMAIL
        AncsConstants.CATEGORY_SOCIAL -> Notification.CATEGORY_SOCIAL
        AncsConstants.CATEGORY_SCHEDULE -> Notification.CATEGORY_EVENT
        AncsConstants.CATEGORY_EMAIL -> Notification.CATEGORY_EMAIL
        else -> Notification.CATEGORY_MESSAGE
    }

    private fun notificationIdForUid(uid: Long): Int =
        (NOTIFICATION_ID_BASE + (uid % 500_000)).toInt()

    private fun buildServiceNotification(text: String): Notification {
        val intent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, AncsApplication.CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_notification_default)
            .setContentTitle("WearBridge")
            .setContentText(text)
            .setContentIntent(intent)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private val knownAppNames = mapOf(
        // Apple Apps
        "com.apple.MobileSMS" to "Messages",
        "com.apple.mobilephone" to "Phone",
        "com.apple.mobilemail" to "Mail",
        "com.apple.mobilecal" to "Calendar",
        "com.apple.facetime" to "FaceTime",
        "com.apple.reminders" to "Reminders",
        "com.apple.news" to "News",
        "com.apple.mobilenotes" to "Notes",
        "com.apple.Health" to "Health",
        "com.apple.Fitness" to "Fitness",
        "com.apple.weather" to "Weather",
        "com.apple.Maps" to "Maps",
        "com.apple.Music" to "Music",
        "com.apple.stocks" to "Stocks",
        "com.apple.camera" to "Camera",
        "com.apple.Passbook" to "Wallet",
        "com.apple.Preferences" to "Settings",
        "com.apple.mobiletimer" to "Clock",
        "com.apple.podcasts" to "Podcasts",
        "com.apple.findmy" to "Find My",
        "com.apple.Photos" to "Photos",
        "com.apple.TestFlight" to "TestFlight",
        "com.apple.AppStore" to "App Store",
        "com.apple.Passwords" to "Passwords",
        "com.apple.tips" to "Tips",
        "com.apple.shortcuts" to "Shortcuts",
        "com.apple.Home" to "Home",
        "com.apple.iBooks" to "Books",
        "com.apple.tv" to "TV",
        "com.apple.ScreenTimeNotifications" to "Screen Time",

        // Messaging
        "net.whatsapp.WhatsApp" to "WhatsApp",
        "net.whatsapp.WhatsAppSMB" to "WhatsApp Business",
        "org.telegram.Telegram" to "Telegram",
        "com.facebook.Messenger" to "Messenger",
        "org.whispersystems.signal" to "Signal",
        "com.slack.Slack" to "Slack",
        "com.hammerandchisel.discord" to "Discord",

        // Social
        "com.atebits.Tweetie2" to "X",
        "com.burbn.instagram" to "Instagram",
        "com.facebook.Facebook" to "Facebook",
        "com.linkedin.LinkedIn" to "LinkedIn",
        "com.zhiliaoapp.musically" to "TikTok",
        "com.toyopagroup.picaboo" to "Snapchat",
        "com.burbn.barcelona" to "Threads",
        "com.reddit.Reddit" to "Reddit",

        // Email & Productivity
        "com.google.Gmail" to "Gmail",
        "com.microsoft.Office.Outlook" to "Outlook",
        "com.google.calendar" to "Google Calendar",
        "notion.id" to "Notion",
        "com.grammarly.keyboard" to "Grammarly",

        // Google Apps
        "com.google.GoogleMobile" to "Google",
        "com.google.Maps" to "Google Maps",
        "com.google.Drive" to "Google Drive",
        "com.google.Photos" to "Google Photos",
        "com.google.photos" to "Google Photos",
        "com.google.Home" to "Google Home",
        "com.google.chrome.ios" to "Chrome",
        "com.google.ios.youtube" to "YouTube",

        // Entertainment & Media
        "com.spotify.client" to "Spotify",
        "com.shazam.Shazam" to "Shazam",

        // Ride-sharing & Delivery
        "com.ubercab.UberClient" to "Uber",
        "com.ubercab.UberEats" to "Uber Eats",

        // Finance & Banking
        "au.com.westpac.ConsultWPC" to "Westpac",
        "au.com.westpac.banking" to "Westpac",
        "com.stake.stake" to "Stake",
        "au.com.hellostake" to "Stake",
        "com.afterpay.afterpay-consumer" to "Afterpay",

        // Health & Fitness
        "com.anytimefitness.club" to "Anytime Fitness",
        "com.anytimefitness.atfmobile" to "Anytime Fitness",
        "au.com.hotdoc.app" to "HotDoc",
        "com.hotdoc.patient" to "HotDoc",

        // Telecom
        "com.jio.myjio" to "Jio",
        "com.ril.ajio" to "Jio",

        // Shopping & Services
        "au.com.auspost" to "AusPost",
        "com.auspost.MyPost" to "AusPost",

        // Smart Home
        "com.philips.hue.gen4" to "Hue",
        "com.signify.hue.blue" to "Hue",

        // Gaming
        "com.microsoft.smartglass" to "Xbox",
        "com.microsoft.xboxapp" to "Xbox",

        // VPN
        "com.surfshark.vpnclient" to "Surfshark",

        // Other
        "com.producthunt.ProductHuntApp" to "Product Hunt",
        "com.github.stormcrow" to "GitHub",
    )
}
