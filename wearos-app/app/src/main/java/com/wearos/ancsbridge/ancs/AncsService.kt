package com.wearos.ancsbridge.ancs

import android.Manifest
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
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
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
import com.wearos.ancsbridge.model.PairingState
import com.wearos.ancsbridge.phone.PhoneFeatures
import com.wearos.ancsbridge.phone.PhoneFeaturesActivity
import com.wearos.ancsbridge.ui.ActiveCallActivity
import com.wearos.ancsbridge.ui.IncomingCallActivity
import com.wearos.ancsbridge.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
import java.util.UUID
import kotlin.random.Random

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
        const val ACTION_FORGET = "com.wearos.ancsbridge.FORGET"
        const val ACTION_PAIR = "com.wearos.ancsbridge.PAIR"
        const val ACTION_CONFIRM_PAIRING = "com.wearos.ancsbridge.CONFIRM_PAIRING"
        const val ACTION_CANCEL_PAIRING = "com.wearos.ancsbridge.CANCEL_PAIRING"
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
        internal const val EXTRA_DEBUG_APP_RESPONSE = "debug_app_response"
        internal const val ACTION_NOTIFICATION_SETTINGS = "com.wearos.ancsbridge.NOTIFICATION_SETTINGS"
        internal const val EXTRA_CLEAR_NOTIFICATION_SETTINGS = "clear_notification_settings"
        internal const val EXTRA_CHANGED_APP_RULE = "changed_app_rule"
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

        private val alarmApps = setOf("com.apple.mobiletimer", "com.apple.reminders", "com.apple.mobilecal")

        // ReconnectMode.ADVERTISE: some watches restart Bluetooth without a STATE_CHANGED
        // broadcast (OnePlus Watch 2's co-processor handover), silently dropping the
        // advertising set, so restart it on this cadence while waiting for the iPhone
        private const val ADVERTISE_REFRESH_MS = 60_000L
        private const val ADVERTISE_RETRY_MS = 15_000L
        private const val INITIAL_RECONNECT_DELAY_MS = 3_000L
        private const val MAX_RECONNECT_DELAY_MS = 30_000L
        private const val PAIRING_WINDOW_MS = 120_000L

        /** Shared connection state observable by the ViewModel */
        private val _sharedConnectionState = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
        val sharedConnectionState: StateFlow<ConnectionState> = _sharedConnectionState.asStateFlow()
        private val _pairingState = MutableStateFlow<PairingState>(PairingState.Idle)
        internal val pairingState = _pairingState.asStateFlow()
        private val _paused = MutableStateFlow(false)
        internal val paused = _paused.asStateFlow()
        private val _hasSavedPeer = MutableStateFlow(false)
        internal val hasSavedPeer = _hasSavedPeer.asStateFlow()

        internal fun readPeerState(context: Context) {
            _paused.value = ReconnectMode.isPaused(context)
            _hasSavedPeer.value = BleConnectionManager.savedIPhoneAddress(context) != null
        }

        internal fun canStart(context: Context): Boolean =
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var connectionManager: BleConnectionManager
    private lateinit var scanner: BleScanner
    private lateinit var advertiser: AncsAdvertiser
    private var advertiseJob: Job? = null
    private var advertisingReconnectDelay = INITIAL_RECONNECT_DELAY_MS
    private var pairingJob: Job? = null
    private var pairingConfirmation: CompletableDeferred<Unit>? = null
    private var savedPeerAddress: String? = null
    private lateinit var notificationManager: NotificationManager
    private lateinit var amsMediaSession: AmsMediaSession
    private var accessoryReplies: AccessoryReplies? = null

    private val dataSourceAssembler = DataSourceAssembler()
    private val ancsDateFormat by lazy { SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.US) }
    private val redeliveryFilter = RedeliveryFilter()

    // Track active notification IDs in posting order (oldest first) for auto-cleanup
    private val postedNotifications = LinkedHashMap<Long, PostedNotification>()
    private data class PostedNotification(val id: Int, val actionFlags: Int, val app: String)

    private var activeCallUid: Long = -1
    private var activeCallFlags = 0
    private var activeCallApp: String? = null
    // ANCS uid of the "call in progress" notification, shown as an ongoing activity
    private var ongoingCallUid: Long = -1
    // Keep one queued request per UID and wake the worker when anything can be processed.
    private val attributeRequestsReady = Channel<Unit>(Channel.CONFLATED)
    private val pendingAttributes = AttributeQueue(MAX_PENDING_ATTRIBUTES)
    private val pendingAppNames = LinkedHashMap<String, ByteArray?>()
    private val appNames = LinkedHashMap<String, String?>()
    private val pendingLabelRefresh = linkedSetOf<String>()
    private var labelRefreshJob: Job? = null
    private var lastNotificationEvent = 0L
    private var metadataSuspended = false
    private var attributeResponse: CompletableDeferred<AncsNotification?>? = null
    private var appNameResponse: CompletableDeferred<String?>? = null
    private var appNameAssembler: AppAttributesAssembler? = null
    private val pendingActions = mutableSetOf<Long>()
    private var sessionToken = UUID.randomUUID().toString()

    override fun onCreate() {
        super.onCreate()
        connectionManager = BleConnectionManager(this)
        scanner = BleScanner(this)
        advertiser = AncsAdvertiser(this)
        notificationManager = getSystemService(NotificationManager::class.java)
        savedPeerAddress = BleConnectionManager.savedIPhoneAddress(this)
        readPeerState(this)
        if (BuildConfig.LEGACY_COMPANION) {
            accessoryReplies = AccessoryReplies(this, scope, ::refreshSourceIcon)
        }
        Log.i(TAG, "Bridge started: legacyCompanion=${BuildConfig.LEGACY_COMPANION}")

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
        if (BuildConfig.LEGACY_COMPANION) scope.launch {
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
                        advertisingReconnectDelay = INITIAL_RECONNECT_DELAY_MS
                        val address = BleConnectionManager.savedIPhoneAddress(this@AncsService)
                        if (address != savedPeerAddress) {
                            PhoneFeatures.clearSelection(this@AncsService)
                            redeliveryFilter.clear()
                            NotificationPreferences.clearPeer()
                            metadataSuspended = false
                            savedPeerAddress = address
                        }
                        readPeerState(this@AncsService)
                        stopAdvertising()
                        advertiser.close()
                        accessoryReplies?.resume()
                    }
                    is ConnectionState.Connecting,
                    is ConnectionState.Bonding -> stopAdvertising()
                    ConnectionState.NotificationsUnavailable -> {
                        stopAdvertising()
                        advertiser.close()
                    }
                    is ConnectionState.Disconnected, is ConnectionState.Error -> {
                        advertiser.close()
                        startAdvertisingForBondedIPhone(afterLinkLoss = true)
                    }
                    else -> Unit
                }
            }
        }

        // Mirror the iPhone's playback (AMS) as a local media session
        amsMediaSession = AmsMediaSession(this) { command -> connectionManager.ams.sendCommand(command) }
        scope.launch {
            connectionManager.ams.state.collect { state ->
                BridgeDiagnostics.media(state != null)
                amsMediaSession.update(state.takeIf { NotificationPreferences.flag(this@AncsService, NotificationPreferences.MEDIA) })
            }
        }

        // Start the attribute request processor
        startRequestProcessor()
    }

    private fun updateConnectionState(state: ConnectionState) {
        if (_sharedConnectionState.value is ConnectionState.Connected && state !is ConnectionState.Connected) {
            // ANCS UIDs and their actions are scoped to one session.
            sessionToken = UUID.randomUUID().toString()
            pendingActions.clear()
            pendingAttributes.clear()
            pendingAppNames.clear()
            appNames.clear()
            labelRefreshJob?.cancel()
            labelRefreshJob = null
            pendingLabelRefresh.clear()
            NotificationPreferences.clearPeer()
            attributeResponse?.complete(null)
            appNameResponse?.complete(null)
            dataSourceAssembler.reset()
            postedNotifications.values.forEach { notificationManager.cancel(it.id) }
            postedNotifications.clear()
            if (activeCallUid != -1L) endActiveCall()
            if (ongoingCallUid != -1L) clearOngoingCall()
        }
        _sharedConnectionState.value = state
        BridgeDiagnostics.connection(state.javaClass.simpleName)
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
            ACTION_CONNECT -> if (BuildConfig.LEGACY_COMPANION && pairingJob == null) {
                val address = intent.getStringExtra(EXTRA_DEVICE_ADDRESS)
                if (BluetoothAdapter.checkBluetoothAddress(address)) {
                    stopAdvertising()
                    advertiser.close()
                    val manager = getSystemService(android.bluetooth.BluetoothManager::class.java)
                    manager.adapter?.getRemoteDevice(address)?.let { connectionManager.pair(it, ReconnectMode.AUTO_CONNECT) }
                }
            }
            ACTION_DISCONNECT, ACTION_FORGET -> {
                setPaused(true)
                pairingJob?.cancel()
                stopAdvertising()
                advertiser.close()
                connectionManager.disconnect()
                accessoryReplies?.stop()
                if (intent.action == ACTION_FORGET) {
                    BleConnectionManager.forgetIPhone(this)
                    PhoneFeatures.clearSelection(this)
                    redeliveryFilter.clear()
                    NotificationPreferences.clearPeer()
                    savedPeerAddress = null
                    _hasSavedPeer.value = false
                    setPaused(false)
                }
            }
            ACTION_RECONNECT -> {
                setPaused(false)
                advertisingReconnectDelay = INITIAL_RECONNECT_DELAY_MS
                tryReconnectBonded(requested = true)
            }
            ACTION_PAIR -> beginPairing()
            ACTION_CONFIRM_PAIRING -> if (_pairingState.value is PairingState.Confirm) pairingConfirmation?.complete(Unit)
            ACTION_CANCEL_PAIRING -> {
                pairingJob?.cancel()
                _pairingState.value = PairingState.Idle
            }
            ACTION_PERFORM_NOTIFICATION_ACTION -> if (intent.getStringExtra(NotificationActionReceiver.EXTRA_SESSION) == sessionToken) {
                val uid = intent.getLongExtra(NotificationActionReceiver.EXTRA_NOTIFICATION_UID, -1)
                val actionId = intent.getIntExtra(EXTRA_ACTION_ID, -1)
                if (uid != -1L && actionId != -1) {
                    performNotificationAction(uid, actionId)
                }
            }
            ACTION_SEND_QUICK_REPLY -> if (BuildConfig.LEGACY_COMPANION && connectionManager.canQuickReply &&
                intent.getStringExtra(NotificationActionReceiver.EXTRA_SESSION) == sessionToken
            ) {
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
                    handleNotificationSourceEvent(source, intent.getByteArrayExtra(EXTRA_DEBUG_RESPONSE),
                        intent.getByteArrayExtra(EXTRA_DEBUG_APP_RESPONSE))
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
                val replies = accessoryReplies ?: return START_STICKY
                val source = intent.getStringExtra(EXTRA_DEBUG_ICON_SOURCE) ?: return START_STICKY
                intent.getStringExtra(EXTRA_DEBUG_ICON_IMAGE)?.let { replies.receiveSourceIcon(source, it) }
                intent.getStringExtra(EXTRA_DEBUG_ICON_STATUS)?.let { replies.receiveSourceIconStatus(source, it) }
            }
            ACTION_CLEAR_ALL, ACTION_NOTIFICATION_SETTINGS -> {
                if (intent.action == ACTION_CLEAR_ALL || intent.getBooleanExtra(EXTRA_CLEAR_NOTIFICATION_SETTINGS, false)) {
                    val changedApp = intent.getStringExtra(EXTRA_CHANGED_APP_RULE)
                    val toRemove = postedNotifications.filterValues { changedApp == null || it.app == changedApp }
                    for ((uid, notification) in toRemove) {
                        notificationManager.cancel(notification.id)
                        postedNotifications.remove(uid)
                    }
                    if (activeCallUid != -1L && (changedApp == null || changedApp == activeCallApp)) endActiveCall()
                    if (ongoingCallUid != -1L && (changedApp == null || ongoingCallUid in toRemove)) clearOngoingCall()
                }
                if (intent.action == ACTION_NOTIFICATION_SETTINGS) {
                    amsMediaSession.update(connectionManager.ams.state.value.takeIf {
                        NotificationPreferences.flag(this, NotificationPreferences.MEDIA)
                    })
                }
            }
            ACTION_STOP -> {
                stopAdvertising()
                advertiser.close()
                connectionManager.disconnect()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            ACTION_ACCESSORY_REPLIES -> {
                if (intent.getBooleanExtra(EXTRA_ACCESSORY_ENABLED, false)) accessoryReplies?.enable()
                else accessoryReplies?.disable()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        _pairingState.value = PairingState.Idle
        updateConnectionState(ConnectionState.Idle)
        stopForeground(STOP_FOREGROUND_REMOVE)
        try {
            unregisterReceiver(connectionManager.bondStateReceiver)
        } catch (_: IllegalArgumentException) { }
        try {
            unregisterReceiver(bluetoothStateReceiver)
        } catch (_: IllegalArgumentException) { }
        amsMediaSession.release()
        accessoryReplies?.stop()
        connectionManager.destroy()
        advertiser.close()
        attributeRequestsReady.close()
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
                    pairingJob?.cancel()
                    stopAdvertising()
                    advertiser.close()
                    accessoryReplies?.stop("Bluetooth is off")
                    connectionManager.onBluetoothOff()
                }
                BluetoothAdapter.STATE_ON -> {
                    if (ReconnectMode.isPaused(this@AncsService) || pairingJob != null) return
                    Log.i(TAG, "Bluetooth on: reconnecting")
                    // ADVERTISE mode: restart on the live stack (no-op in AUTO_CONNECT)
                    stopAdvertising()
                    startAdvertisingForBondedIPhone()
                    connectionManager.onBluetoothOn()
                }
            }
        }
    }

    private fun beginPairing() {
        if (pairingJob != null || connectionManager.connectionState.value is ConnectionState.Connected) return
        if (!scanner.isBluetoothEnabled) {
            _pairingState.value = PairingState.Failed(R.string.bluetooth_required)
            return
        }
        stopAdvertising()
        advertiser.close()
        connectionManager.disconnect()

        val confirmation = CompletableDeferred<Unit>()
        pairingConfirmation = confirmation
        _pairingState.value = PairingState.Waiting(advertiser.advertisedName, SystemClock.elapsedRealtime() + PAIRING_WINDOW_MS)
        val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val paired = withTimeoutOrNull(PAIRING_WINDOW_MS) {
                    val device = advertiser.advertise().first()
                    _pairingState.value = PairingState.Confirm(device.name)
                    confirmation.await()
                    if (!advertiser.isLinked(device)) return@withTimeoutOrNull ConnectionState.Disconnected()
                    _pairingState.value = PairingState.Connecting
                    connectionManager.pair(device, ReconnectMode.ADVERTISE)
                    connectionManager.connectionState.first { !it.isLinkInUse || it is ConnectionState.Connected }
                }
                _pairingState.value = when (paired) {
                    is ConnectionState.Connected -> PairingState.Idle
                    ConnectionState.NotificationsUnavailable -> PairingState.Failed(R.string.pair_notification_permission)
                    null -> PairingState.Failed(R.string.pair_timed_out)
                    else -> PairingState.Failed(R.string.pair_failed)
                }
            } catch (e: CancellationException) {
                _pairingState.value = PairingState.Idle
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Pairing failed: ${e.javaClass.simpleName}")
                _pairingState.value = PairingState.Failed(R.string.pair_failed)
            } finally {
                pairingConfirmation = null
                advertiser.close()
                connectionManager.cancelPairing()
                pairingJob = null
                _paused.value = ReconnectMode.isPaused(this@AncsService)
                if (scope.isActive) tryReconnectBonded()
            }
        }
        pairingJob = job.takeUnless { it.isCompleted }
    }

    private fun setPaused(paused: Boolean) {
        val changed = ReconnectMode.isPaused(this) != paused
        ReconnectMode.setPaused(this, paused)
        _paused.value = paused
        if (changed) PhoneFeatures.invalidatePeer()
    }

    /**
     * [ReconnectMode.ADVERTISE] only: advertise as an ANCS accessory until a bonded iPhone links
     * in, then attach the GATT client to that link. No-op in the default AUTO_CONNECT mode.
     */
    private fun startAdvertisingForBondedIPhone(afterLinkLoss: Boolean = false) {
        if (pairingJob != null || ReconnectMode.isPaused(this)) return
        if (ReconnectMode.get(this) != ReconnectMode.ADVERTISE) return
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED) return
        if (!scanner.isBluetoothEnabled) return
        if (connectionManager.isUserDisconnected) return
        if (connectionManager.connectionState.value.isLinkInUse) return
        if (advertiseJob?.isActive == true) return
        advertiseJob = scope.launch {
            if (afterLinkLoss) waitToAdvertiseAgain()
            while (isActive && scanner.isBluetoothEnabled && !connectionManager.connectionState.value.isLinkInUse) {
                val expected = connectionManager.getBondedIPhone() ?: break
                try {
                    val device = withTimeoutOrNull(ADVERTISE_REFRESH_MS) {
                        advertiser.advertise(background = true).first {
                            val matches = it == expected && it.bondState == BluetoothDevice.BOND_BONDED
                            if (!matches) advertiser.reject(it)
                            matches
                        }
                    }
                    if (device != null) {
                        Log.i(TAG, "Bonded iPhone reconnected to ANCS solicitation")
                        connectionManager.connect(device, autoReconnect = false)
                        if (connectionManager.connectionState.value is ConnectionState.Disconnected) {
                            advertiser.close()
                            waitToAdvertiseAgain()
                            continue
                        }
                        return@launch
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Advertising unavailable: ${e.javaClass.simpleName}")
                    delay(ADVERTISE_RETRY_MS)
                }
            }
            advertiser.close()
        }
    }

    private suspend fun waitToAdvertiseAgain() {
        val delayMs = (advertisingReconnectDelay + Random.nextLong(500L)).coerceAtMost(MAX_RECONNECT_DELAY_MS)
        advertisingReconnectDelay = (advertisingReconnectDelay * 2).coerceAtMost(MAX_RECONNECT_DELAY_MS)
        delay(delayMs)
    }

    private fun stopAdvertising() {
        advertiseJob?.cancel()
        advertiseJob = null
    }

    /** Dismisses the call screen, Telecom call and call notification. */
    private fun endActiveCall() {
        activeCallUid = -1
        activeCallFlags = 0
        activeCallApp = null
        notificationManager.cancel(NOTIFICATION_ID_CALL)
        AncsConnectionService.endActiveCall()
        sendBroadcast(Intent(IncomingCallActivity.ACTION_CALL_ENDED).apply {
            setPackage(packageName)
        })
    }

    private fun tryReconnectBonded(requested: Boolean = false) {
        val state = connectionManager.connectionState.value
        if (!canStart(this) || pairingJob != null || ReconnectMode.isPaused(this) || !scanner.isBluetoothEnabled ||
            state.isLinkInUse || (!requested && state is ConnectionState.NotificationsUnavailable)
        ) return
        val device = connectionManager.getBondedIPhone()
        if (device != null && ReconnectMode.get(this) == ReconnectMode.ADVERTISE) {
            Log.i(TAG, "Waiting for the bonded peer via ANCS solicitation")
            connectionManager.allowReconnect()
            startAdvertisingForBondedIPhone()
        } else if (device != null) {
            Log.i(TAG, "Reconnecting to the bonded peer via autoConnect")
            connectionManager.reconnect(device)
        } else {
            Log.i(TAG, "No bonded iPhone found")
        }
    }

    private fun handleNotificationSourceEvent(data: ByteArray, debugResponse: ByteArray? = null, debugAppResponse: ByteArray? = null) {
        val event = NotificationSourceParser.parse(data) ?: run {
            Log.w(TAG, "Failed to parse NS event")
            return
        }

        BridgeDiagnostics.event()
        lastNotificationEvent = SystemClock.elapsedRealtime()
        Log.d(TAG, "NS event: id=${event.eventId} cat=${event.categoryId} uid=${event.notificationUid}")

        when {
            event.isAdded || event.isModified -> {
                // Skip pre-existing notifications at the NS level — don't even
                // fetch attributes. This avoids GATT writes that trigger system haptics.
                if (event.isPreExisting || !NotificationPreferences.flag(this, NotificationPreferences.ENABLED) ||
                    !NotificationPreferences.categoryAllowed(this, event.categoryId)
                ) {
                    Log.d(TAG, "Skipping pre-existing NS event uid=${event.notificationUid}")
                    return
                }

                postedNotifications[event.notificationUid]?.let { posted ->
                    postedNotifications[event.notificationUid] = posted.copy(actionFlags = posted.actionFlags and event.eventFlags)
                }
                if (activeCallUid == event.notificationUid) activeCallFlags = activeCallFlags and event.eventFlags

                if (event.isIncomingCall && !event.isSilent && activeCallUid != event.notificationUid &&
                    NotificationPreferences.flag(this, NotificationPreferences.PREVIEWS) &&
                    NotificationPreferences.configuredApps(this).isEmpty()
                ) {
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

                if (pendingAttributes.offer(AttributeRequest(event, debugResponse, debugAppResponse, SystemClock.elapsedRealtime()))) {
                    BridgeDiagnostics.drop()
                    Log.w(TAG, "ANCS attribute request queue full")
                }
                attributeRequestsReady.trySend(Unit)
            }
            event.isRemoved -> {
                pendingAttributes.remove(event.notificationUid)
                // Cancel the Android notification and remove from tracking
                postedNotifications.remove(event.notificationUid)?.let { notificationManager.cancel(it.id) }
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
        appNameAssembler?.let { assembler ->
            assembler.accept(data)?.let { appNameResponse?.complete(it) }
            return
        }
        val response = attributeResponse ?: return
        if (!response.isCompleted) dataSourceAssembler.onDataReceived(data)?.let(response::complete)
    }

    private fun startRequestProcessor() {
        scope.launch {
            for (signal in attributeRequestsReady) {
                while (true) {
                    val request = pendingAttributes.next()
                    if (request != null) processAttributeRequest(request)
                    else {
                        val app = pendingAppNames.keys.firstOrNull() ?: break
                        processAppName(app, pendingAppNames.remove(app))
                    }
                }
            }
        }
    }

    private suspend fun processAttributeRequest(request: AttributeRequest) {
        val event = request.event
        if (!pendingAttributes.contains(request)) return
        val response = CompletableDeferred<AncsNotification?>()
        attributeResponse = response

        // Prepare the assembler to expect this response
        val attributes = mutableListOf(AncsConstants.ATTR_APP_IDENTIFIER, AncsConstants.ATTR_TITLE,
            AncsConstants.ATTR_SUBTITLE, AncsConstants.ATTR_MESSAGE, AncsConstants.ATTR_DATE)
        if (event.hasPositiveAction) attributes.add(AncsConstants.ATTR_POSITIVE_ACTION_LABEL)
        if (event.hasNegativeAction) attributes.add(AncsConstants.ATTR_NEGATIVE_ACTION_LABEL)
        dataSourceAssembler.expectNotificationAttributes(
            uid = event.notificationUid,
            requestedAttributes = attributes,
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
                writeControlPointWithRetry(cpData) { pendingAttributes.contains(request) }
            }
            val notification = if (written) {
                withTimeoutOrNull(ATTRIBUTE_RESPONSE_TIMEOUT_MS) { response.await() }
            } else null
            if (written && !response.isCompleted && request.debugResponse == null) {
                BridgeDiagnostics.timeout()
                pendingAttributes.clear()
                connectionManager.onAttributeResponseTimeout()
            }
            if (pendingAttributes.contains(request)) {
                if (notification != null) {
                    postNotification(notification, event.isModified, request.receivedAt)
                    val app = notification.appIdentifier
                    if ((!metadataSuspended || request.debugAppResponse != null) && AppAttributesAssembler.validIdentifier(app) &&
                        app !in appNames && app !in pendingAppNames && pendingAppNames.size < 32 &&
                        (request.debugResponse == null || request.debugAppResponse != null)
                    ) pendingAppNames[app] = request.debugAppResponse
                }
                else Log.w(TAG, "No ANCS attributes for uid=${event.notificationUid}")
            }
        } finally {
            pendingAttributes.finish(request)
            attributeResponse = null
            dataSourceAssembler.reset()
        }
    }

    private suspend fun processAppName(app: String, debugResponse: ByteArray?) {
        val session = sessionToken
        val assembler = AppAttributesAssembler(app)
        val response = CompletableDeferred<String?>()
        appNameAssembler = assembler
        appNameResponse = response
        try {
            val written = if (BuildConfig.DEBUG && debugResponse != null) {
                for (byte in debugResponse) handleDataSourceEvent(byteArrayOf(byte))
                true
            } else writeControlPointWithRetry(ControlPointWriter.buildGetAppAttributes(app)) { session == sessionToken }
            val name = if (written) withTimeoutOrNull(ATTRIBUTE_RESPONSE_TIMEOUT_MS) { response.await() } else null
            if (session != sessionToken) return
            if (written && !response.isCompleted && debugResponse == null) {
                BridgeDiagnostics.timeout()
                metadataSuspended = true
                pendingAppNames.clear()
                pendingAttributes.clear()
                connectionManager.onAttributeResponseTimeout()
                return
            }
            if (appNames.size >= 100) appNames.remove(appNames.keys.first())
            appNames[app] = name?.takeIf { it.isNotBlank() }
            val label = appNames[app] ?: return
            NotificationPreferences.observeApp(app, label)
            scheduleLabelRefresh(app)
        } finally {
            appNameAssembler = null
            appNameResponse = null
        }
    }

    private fun scheduleLabelRefresh(app: String) {
        if (pendingLabelRefresh.size >= 100) pendingLabelRefresh.remove(pendingLabelRefresh.first())
        pendingLabelRefresh.add(app)
        if (labelRefreshJob?.isActive == true) return
        labelRefreshJob = scope.launch {
            // Android can shed notification updates during a burst. Refresh once the source is quiet.
            delay(1000)
            while (pendingLabelRefresh.isNotEmpty()) {
                val quietIn = lastNotificationEvent + 1000 - SystemClock.elapsedRealtime()
                if (quietIn > 0) {
                    delay(quietIn)
                    continue
                }
                val source = pendingLabelRefresh.first()
                pendingLabelRefresh.remove(source)
                val label = appNames[source] ?: continue
                val ids = postedNotifications.values.filter { it.app == source }.map { it.id }.toSet()
                for (id in ids) {
                    if (postedNotifications.values.none { it.id == id && it.app == source }) continue
                    val posted = notificationManager.activeNotifications.firstOrNull { it.id == id } ?: continue
                    val builder = Notification.Builder.recoverBuilder(this@AncsService, posted.notification)
                        .setSubText(label).setOnlyAlertOnce(true)
                    notificationManager.notify(posted.tag, posted.id, builder.build())
                    delay(250)
                }
            }
        }
    }

    private fun postNotification(notification: AncsNotification, isUpdate: Boolean, receivedAt: Long) {
        val rule = NotificationPreferences.rule(this, notification.appIdentifier)
        val isSilent = notification.eventFlags and AncsConstants.EVENT_FLAG_SILENT != 0 || rule == NotificationPreferences.Rule.SILENT
        val previews = NotificationPreferences.flag(this, NotificationPreferences.PREVIEWS) && rule != NotificationPreferences.Rule.PRIVATE

        // Resolve app display name if not cached
        val appName = resolveAppName(notification.appIdentifier)
        if (appName != null) NotificationPreferences.observeApp(notification.appIdentifier, appName)
        if (!NotificationPreferences.flag(this, NotificationPreferences.ENABLED) || rule == NotificationPreferences.Rule.OFF ||
            !NotificationPreferences.categoryAllowed(this, notification.categoryId)
        ) {
            postedNotifications.remove(notification.uid)?.let { notificationManager.cancel(it.id) }
            if (activeCallUid == notification.uid) endActiveCall()
            return
        }
        val updatedNotification = notification.copy(appDisplayName = appName,
            title = if (previews) notification.title else getString(R.string.iphone_notification))

        val isIncomingCall = CallDetection.isIncomingCall(
            categoryId = notification.categoryId,
            title = notification.title,
            message = notification.message,
            positiveActionLabel = notification.positiveActionLabel.takeIf {
                notification.eventFlags and AncsConstants.EVENT_FLAG_POSITIVE_ACTION != 0
            }
        )

        if (isIncomingCall && !isSilent && rule != NotificationPreferences.Rule.VIBRATE) {
            showIncomingCall(updatedNotification)
            BridgeDiagnostics.posted(receivedAt)
            return
        }

        // iOS re-adds some notifications under a new uid without the PreExisting flag
        // (the Phone app's missed call, after every call). Announce each one once.
        val notifId = notificationIdForUid(notification.uid)
        if (redeliveryFilter.isRedelivery(notification) && !(isUpdate && notification.uid in postedNotifications)) {
            Log.d(TAG, "Skipping redelivered notification uid=${notification.uid}")
            return
        }

        // Route alarm/timer apps to the schedule channel regardless of ANCS category
        val channelId = when {
            isSilent -> AncsApplication.CHANNEL_SILENT
            rule == NotificationPreferences.Rule.VIBRATE -> AncsApplication.CHANNEL_VIBRATE
            notification.appIdentifier in alarmApps -> AncsApplication.CHANNEL_SCHEDULE
            else -> AncsApplication.channelForCategory(notification.categoryId)
        }
        val iconResId = AppIconMapper.getIconResId(notification.appIdentifier, notification.categoryId)
        Log.d(TAG, "Icon mapping: category=${notification.categoryId} fallback=${iconResId == R.drawable.ic_notification_default}")

        val notificationScreen = if (notification.appIdentifier == "com.apple.MobileSMS" && PhoneFeatures.selectedIPhone(this) != null) {
            PhoneFeaturesActivity.intent(this, PhoneFeaturesActivity.SMS)
        } else Intent(this, MainActivity::class.java)
        val contentIntent = PendingIntent.getActivity(
            this, notifId, notificationScreen,
            PendingIntent.FLAG_IMMUTABLE
        )

        // Layout: contentTitle = sender, contentText = message preview, subText = app name
        val senderName = updatedNotification.title.ifEmpty { appName ?: getString(R.string.iphone_notification) }
        val messagePreview = if (previews) notification.message.ifEmpty { notification.subtitle ?: "" } else ""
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
        } else if (previews && notification.message.isNotEmpty()) {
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
                NotificationActionReceiver.intent(this, NotificationActionReceiver.ACTION_POSITIVE, notification.uid, sessionToken),
                PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(R.drawable.ic_check, notification.positiveActionLabel, positiveIntent)
        }

        if (!notification.negativeActionLabel.isNullOrBlank()) {
            val negativeIntent = PendingIntent.getBroadcast(
                this, notifId + 500_000,
                NotificationActionReceiver.intent(this, NotificationActionReceiver.ACTION_NEGATIVE, notification.uid, sessionToken),
                PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(R.drawable.ic_close, notification.negativeActionLabel, negativeIntent)
        }

        // Auto-cleanup: evict oldest notifications if approaching the system cap
        postedNotifications.remove(notification.uid)
        evictOldestIfNeeded()

        if (notification.categoryId == AncsConstants.CATEGORY_ACTIVE_CALL) {
            showAsOngoingCall(notification, senderName, notifId, builder)
        }

        applySourceIcon(builder, notification.appIdentifier)
        notificationManager.notify(notifId, builder.build())
        // An update (MODIFIED) re-posts the same ID: keep one entry per notification.
        val actionFlags = (if (notification.positiveActionLabel.isNullOrBlank()) 0 else AncsConstants.EVENT_FLAG_POSITIVE_ACTION) or
            (if (notification.negativeActionLabel.isNullOrBlank()) 0 else AncsConstants.EVENT_FLAG_NEGATIVE_ACTION)
        postedNotifications[notification.uid] = PostedNotification(notifId, actionFlags and notification.eventFlags, notification.appIdentifier)
        BridgeDiagnostics.posted(receivedAt)
        if (NotificationPreferences.flag(this, NotificationPreferences.HISTORY)) {
            NotificationPreferences.recordHistory(NotificationPreferences.HistoryEntry(notification.uid, appName.orEmpty(), notifTime))
        }
    }

    private fun applySourceIcon(builder: NotificationCompat.Builder, source: String, logFallback: Boolean = true) {
        val replies = accessoryReplies ?: return
        builder.addExtras(Bundle().apply { putString(EXTRA_NOTIFICATION_SOURCE, source) })
        val bitmap = replies.sourceIcon(source)
        if (bitmap != null) {
            builder.setSmallIcon(IconCompat.createWithBitmap(bitmap)).setLargeIcon(bitmap)
        } else if (logFallback) {
            replies.logSourceIconFallback(source)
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
        while (postedNotifications.size >= MAX_ACTIVE_NOTIFICATIONS) {
            val oldest = postedNotifications.entries.iterator()
            val oldId = oldest.next().value.id
            oldest.remove()
            notificationManager.cancel(oldId)
            Log.d(TAG, "Auto-evicted oldest notification id=$oldId (${postedNotifications.size} active)")
        }
    }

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
        activeCallApp = notification.appIdentifier

        // 2. Directly launch call activity — the Telecom self-managed connection
        //    grants us the background activity start exception
        val callIntent = Intent(this, IncomingCallActivity::class.java).apply {
            data = NotificationActionReceiver.notificationUri(sessionToken, notification.uid)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_NO_USER_ACTION or
                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            putExtra(IncomingCallActivity.EXTRA_CALLER_NAME, callerName)
            putExtra(IncomingCallActivity.EXTRA_NOTIFICATION_UID, notification.uid)
            putExtra(NotificationActionReceiver.EXTRA_SESSION, sessionToken)
            putExtra(IncomingCallActivity.EXTRA_APP_NAME, appName)
            putExtra(IncomingCallActivity.EXTRA_CAN_ANSWER, canAnswer)
            putExtra(IncomingCallActivity.EXTRA_CAN_DECLINE, canDecline)
            putExtra(IncomingCallActivity.EXTRA_CAN_QUICK_REPLY, canQuickReply)
        }
        val canInterrupt = notificationManager.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALL &&
            (android.os.Build.VERSION.SDK_INT < 34 || notificationManager.canUseFullScreenIntent())
        if (isNew) {
            if (canInterrupt && canAnswer && canDecline) {
                // The self-managed Telecom connection also allows the call UI to launch in the background.
                AncsConnectionService.reportIncomingCall(this, notification.uid, callerName, appName, sessionToken)
            }
            if (canInterrupt) {
                try {
                    startActivity(callIntent)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to start IncomingCallActivity", e)
                }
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
            NotificationActionReceiver.intent(this, NotificationActionReceiver.ACTION_NEGATIVE, notification.uid, sessionToken),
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
            .apply { if (canInterrupt) setFullScreenIntent(fullScreenPendingIntent, true) }
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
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
            when (connectionManager.writeControlPoint(data, stillCurrent)) {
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
        val session = sessionToken
        val callFlag = if (actionId == AncsConstants.ACTION_POSITIVE) AncsConstants.EVENT_FLAG_POSITIVE_ACTION
            else AncsConstants.EVENT_FLAG_NEGATIVE_ACTION
        val stillCurrent = {
            session == sessionToken && uid != -1L &&
                ((activeCallUid == uid && activeCallFlags and callFlag != 0) ||
                    postedNotifications[uid]?.let { posted ->
                        posted.actionFlags and callFlag != 0 && notificationManager.activeNotifications.any { it.id == posted.id }
                    } == true)
        }
        if (!stillCurrent() || !pendingActions.add(uid)) return
        val data = ControlPointWriter.buildPerformNotificationAction(uid, actionId)
        scope.launch {
            try {
                if (writeControlPointWithRetry(data, stillCurrent)) {
                    if (session == sessionToken) onAcknowledged?.invoke()
                    // iOS owns the notification and call lifecycle. Wait for its state event.
                } else if (stillCurrent()) {
                    Log.w(TAG, "iPhone action unconfirmed for uid=$uid")
                    Toast.makeText(this@AncsService, "iPhone action unconfirmed", Toast.LENGTH_SHORT).show()
                }
            } finally {
                if (session == sessionToken) pendingActions.remove(uid)
            }
        }
    }

    private fun resolveAppName(appIdentifier: String): String? {
        if (appIdentifier.isEmpty()) return null
        return appNames[appIdentifier] ?: knownAppNames[appIdentifier] ?: appIdentifier.substringAfterLast('.')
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
                data = NotificationActionReceiver.notificationUri(sessionToken, notification.uid)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(ActiveCallActivity.EXTRA_CALLER_NAME, callerName)
                putExtra(ActiveCallActivity.EXTRA_NOTIFICATION_UID, notification.uid)
                putExtra(NotificationActionReceiver.EXTRA_SESSION, sessionToken)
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

    private fun notificationIdForUid(uid: Long): Int {
        postedNotifications[uid]?.let { return it.id }
        var id = NOTIFICATION_ID_BASE + (uid % 500_000).toInt()
        while (postedNotifications.values.any { it.id == id }) id++
        return id
    }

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
