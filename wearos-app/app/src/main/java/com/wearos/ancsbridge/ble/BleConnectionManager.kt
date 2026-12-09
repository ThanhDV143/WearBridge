package com.wearos.ancsbridge.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.wearos.ancsbridge.BuildConfig
import com.wearos.ancsbridge.ams.AmsClient
import com.wearos.ancsbridge.ams.AmsConstants
import com.wearos.ancsbridge.ancs.BridgeDiagnostics
import com.wearos.ancsbridge.model.ConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Manages the BLE GATT connection to an iPhone and the ANCS subscription lifecycle.
 *
 * Flow: connect → bond → discover services → subscribe DS → subscribe NS → active
 */
@SuppressLint("MissingPermission")
class BleConnectionManager(private val context: Context) {

    companion object {
        private const val TAG = "BleConnectionManager"
        private const val MAX_RECONNECT_DELAY_MS = 30_000L
        private const val INITIAL_RECONNECT_DELAY_MS = 3_000L
        private const val TARGET_MTU = 512
        private const val DIRECT_CONNECTION_TIMEOUT_MS = 30_000L
        private const val PAIRING_TIMEOUT_MS = 60_000L
        private const val MTU_TIMEOUT_MS = 2_000L
        private const val SERVICE_DISCOVERY_TIMEOUT_MS = 10_000L
        private const val DESCRIPTOR_TIMEOUT_MS = 5_000L
        private const val DESCRIPTOR_WRITE_ATTEMPTS = 5
        private const val DESCRIPTOR_RETRY_DELAY_MS = 200L
        private const val MAX_SERVICE_DISCOVERY_RETRIES = 2
        private const val CONTROL_POINT_TIMEOUT_MS = 3_000L
        private const val CHARACTERISTIC_READ_TIMEOUT_MS = 2_000L
        private const val KEY_PAIRED_IPHONE = "paired_iphone_address"
        private val BATTERY_SERVICE = java.util.UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")

        /**
         * The bonded device that last gave us an ANCS session. Name matching alone misses
         * iPhones that were renamed, or that bonded without a name (paired from iPhone
         * Settings -> Bluetooth), so getBondedIPhone() returned null after a reboot.
         */
        fun savedIPhoneAddress(context: Context): String? =
            context.getSharedPreferences(ReconnectMode.PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_PAIRED_IPHONE, null)

        fun savedIPhone(context: Context): BluetoothDevice? {
            val address = savedIPhoneAddress(context) ?: return null
            val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
            return adapter?.bondedDevices?.firstOrNull { it.address == address }
        }

        fun forgetIPhone(context: Context) {
            context.getSharedPreferences(ReconnectMode.PREFS_NAME, Context.MODE_PRIVATE).edit()
                .remove(KEY_PAIRED_IPHONE).remove(ReconnectMode.KEY).apply()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _notificationSourceEvents = MutableSharedFlow<ByteArray>(extraBufferCapacity = 64)
    val notificationSourceEvents: SharedFlow<ByteArray> = _notificationSourceEvents.asSharedFlow()

    private val _dataSourceEvents = MutableSharedFlow<ByteArray>(extraBufferCapacity = 64)
    val dataSourceEvents: SharedFlow<ByteArray> = _dataSourceEvents.asSharedFlow()

    private val _callStateEvents = MutableSharedFlow<ByteArray>(extraBufferCapacity = 16)
    val callStateEvents: SharedFlow<ByteArray> = _callStateEvents.asSharedFlow()

    private var gatt: BluetoothGatt? = null
    private val operationLock = Mutex()

    /** Apple Media Service client (music control), sharing this GATT connection. */
    val ams = AmsClient(scope, operationLock, ::readAmsAttribute) { gatt }
    private var amsExtendedReadFailed = false
    private var targetDevice: BluetoothDevice? = null
    private var pairingMode: ReconnectMode? = null
    private var reconnectJob: Job? = null
    private var reconnectDelay = INITIAL_RECONNECT_DELAY_MS
    private var autoReconnect = true
    /** The user chose Disconnect: Bluetooth coming back on must not reconnect. */
    private var userDisconnected = false
    val isUserDisconnected: Boolean get() = userDisconnected

    /** Reconnect was asked for again (app opened, Reconnect tapped) without a connect() call. */
    fun allowReconnect() {
        userDisconnected = false
    }

    private var linkConnected = false
    private var directConnectTimeout: Job? = null
    private var serviceDiscoveryJob: Job? = null
    private var bondDiscoveryJob: Job? = null
    private var optionalServicesJob: Job? = null
    private var awaitingMtu: CompletableDeferred<Unit>? = null
    private var awaitingServices: CompletableDeferred<Int>? = null

    private val descriptorWriteQueue = ArrayDeque<BluetoothGattCharacteristic>()
    private var descriptorWriteJob: Job? = null
    private var pendingDescriptorWrite: Pair<BluetoothGattDescriptor, CompletableDeferred<Int>>? = null

    private var serviceDiscoveryRetries = 0
    private var notificationSourceChar: BluetoothGattCharacteristic? = null
    private var controlPointChar: BluetoothGattCharacteristic? = null
    private var pendingWrite: Pair<BluetoothGattCharacteristic, CompletableDeferred<Boolean>>? = null
    private var pendingRead: Pair<BluetoothGattCharacteristic, CompletableDeferred<ByteArray?>>? = null

    enum class ControlPointWrite { ACKNOWLEDGED, NOT_QUEUED, FAILED }

    // Bond events come for every device the watch pairs with (earbuds...): only the iPhone's matter.
    private fun isTarget(device: BluetoothDevice) = device.address == targetDevice?.address

    val bondStateReceiver = BondStateReceiver(
        onBonded = { device ->
            if (!isTarget(device) || _connectionState.value !is ConnectionState.Bonding) return@BondStateReceiver
            val link = gatt ?: return@BondStateReceiver
            bondDiscoveryJob?.cancel()
            bondDiscoveryJob = scope.launch {
                delay(1000)
                serviceDiscoveryJob?.join()
                if (link === gatt && linkConnected) rediscoverServices(link)
            }
        },
        onBondFailed = { device ->
            if (!isTarget(device)) return@BondStateReceiver
            Log.e(TAG, "Bond failed")
            disconnect()
            _connectionState.value = ConnectionState.Error("Pairing failed")
        }
    )

    private val gattCallback = GattCallback(
        isCurrent = { it === gatt },
        onConnected = { gatt ->
            directConnectTimeout?.cancel()
            linkConnected = true
            _connectionState.value = ConnectionState.Connecting(displayName(gatt.device.name))

            // Request higher MTU for less fragmentation
            discoverServices(gatt, negotiateMtu = true)
        },
        onDisconnected = { gatt, status ->
            Log.i(TAG, "Disconnected, status=$status")
            closeGatt(gatt, disconnectLink = false)
            _connectionState.value = ConnectionState.Disconnected()
            if (autoReconnect && targetDevice != null) {
                scheduleReconnect()
            }
        },
        onServicesDiscoveredCallback = { _, status -> awaitingServices?.complete(status) },
        onServiceChangedCallback = { gatt ->
            if (_connectionState.value is ConnectionState.Connected) {
                failGatt(gatt, "Services changed; reconnecting to renew ANCS handles")
            }
        },
        onNotificationSourceChanged = { data ->
            _notificationSourceEvents.tryEmit(data)
        },
        onDataSourceChanged = { data ->
            _dataSourceEvents.tryEmit(data)
        },
        onDescriptorWritten = { descriptor, status ->
            pendingDescriptorWrite?.let { (expected, result) ->
                if (descriptor === expected) result.complete(status)
            }
        },
        onCharacteristicWritten = { characteristic, status ->
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "Characteristic write failed: $status for ${characteristic.uuid}")
            }
            pendingWrite?.let { (expected, result) ->
                if (characteristic === expected) result.complete(status == BluetoothGatt.GATT_SUCCESS)
            }
            ams.onCharacteristicWritten(characteristic, status)
        },
        onMtuChanged = { mtu, status ->
            Log.i(TAG, "MTU negotiated: $mtu (status=$status)")
            awaitingMtu?.complete(Unit)
        },
        onCharacteristicReadCallback = { characteristic, value ->
            pendingRead?.let { (expected, result) ->
                if (characteristic === expected) result.complete(value)
            }
        },
        onCallStateChanged = if (BuildConfig.LEGACY_COMPANION) { data ->
            _callStateEvents.tryEmit(data)
        } else null,
        onOtherCharacteristicChanged = { uuid, data ->
            ams.onCharacteristicChanged(uuid, data)
        }
    )

    private fun discoverServices(link: BluetoothGatt, negotiateMtu: Boolean = false) {
        if (serviceDiscoveryJob?.isActive == true) return
        serviceDiscoveryJob = scope.launch {
            if (negotiateMtu) {
                val result = CompletableDeferred<Unit>()
                awaitingMtu = result
                try {
                    // Discovery can proceed at the default MTU if the stack omits the callback.
                    if (link.requestMtu(TARGET_MTU)) withTimeoutOrNull(MTU_TIMEOUT_MS) { result.await() }
                } finally {
                    if (awaitingMtu === result) awaitingMtu = null
                }
            }

            val result = CompletableDeferred<Int>()
            awaitingServices = result
            val status = try {
                val timeout = pairingAwareTimeout(link, SERVICE_DISCOVERY_TIMEOUT_MS)
                if (link.discoverServices()) withTimeoutOrNull(timeout) { result.await() } else null
            } finally {
                if (awaitingServices === result) awaitingServices = null
            }
            if (status == BluetoothGatt.GATT_SUCCESS) onServicesDiscovered(link)
            else failGatt(link, "Service discovery failed (status=$status)")
        }
    }

    private fun rediscoverServices(link: BluetoothGatt) {
        // iOS can discard pre-bond subscriptions or move handles after a Service Changed event.
        // Invalidate the ANCS session before reusing any handles or notification UIDs.
        _connectionState.value = ConnectionState.Connecting(resolveDeviceName())
        clearCharacteristics()
        discoverServices(link)
    }

    private fun onServicesDiscovered(link: BluetoothGatt) {
        val service = link.getService(AncsConstants.ANCS_SERVICE_UUID)
        val device = link.device
        if (device.bondState != BluetoothDevice.BOND_BONDED && (service == null || pairingMode == null)) {
            if (pairingMode == null) {
                failGatt(link, "The saved iPhone is no longer paired")
                return
            }
            _connectionState.value = ConnectionState.Bonding(resolveDeviceName())
            if (device.bondState == BluetoothDevice.BOND_NONE && !device.createBond()) {
                failGatt(link, "Could not start pairing")
            }
            return
        }
        if (service == null) {
            autoReconnect = false
            closeGatt(link)
            if (++serviceDiscoveryRetries <= MAX_SERVICE_DISCOVERY_RETRIES) {
                Log.w(TAG, "Bonded but ANCS not found, retry $serviceDiscoveryRetries/$MAX_SERVICE_DISCOVERY_RETRIES")
                reconnectJob = scope.launch {
                    delay(2_000L)
                    connect(device, autoReconnect = false, retryDiscovery = true)
                }
            } else {
                _connectionState.value = ConnectionState.NotificationsUnavailable
            }
            return
        }

        serviceDiscoveryRetries = 0
        val dataSource = service.getCharacteristic(AncsConstants.DATA_SOURCE_UUID)
        notificationSourceChar = service.getCharacteristic(AncsConstants.NOTIFICATION_SOURCE_UUID)
        controlPointChar = service.getCharacteristic(AncsConstants.CONTROL_POINT_UUID)
        if (dataSource == null || notificationSourceChar == null || controlPointChar == null) {
            failGatt(link, "ANCS characteristics missing")
            return
        }
        // The iPhone can send events as soon as Notification Source is enabled.
        subscribeToCharacteristic(dataSource)
    }

    private fun onSubscribed(link: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        when (characteristic.uuid) {
            AncsConstants.DATA_SOURCE_UUID -> notificationSourceChar?.let(::subscribeToCharacteristic)
            AncsConstants.NOTIFICATION_SOURCE_UUID -> {
                if (link.device.bondState != BluetoothDevice.BOND_BONDED) {
                    failGatt(link, "Pairing was not confirmed")
                    return
                }
                pairingMode?.let { mode ->
                    context.getSharedPreferences(ReconnectMode.PREFS_NAME, Context.MODE_PRIVATE).edit()
                        .putString(KEY_PAIRED_IPHONE, link.device.address)
                        .putString(ReconnectMode.KEY, mode.name)
                        .apply()
                    pairingMode = null
                    ReconnectMode.setPaused(context, false)
                }
                autoReconnect = !reconnectsByAdvertising
                reconnectDelay = INITIAL_RECONNECT_DELAY_MS
                val name = resolveDeviceName()
                _connectionState.value = ConnectionState.Connected(name)
                BridgeDiagnostics.batteryService(link.getService(BATTERY_SERVICE) != null)
                Log.i(TAG, "ANCS session active")
                val hasCompanion = BuildConfig.LEGACY_COMPANION &&
                    link.getService(AncsConstants.COMPANION_SERVICE_UUID) != null
                val hasAms = link.getService(AmsConstants.AMS_SERVICE_UUID) != null
                if (name == "iPhone" || hasCompanion || hasAms) optionalServicesJob = scope.launch {
                    if (name == "iPhone") readGapDeviceName(link)
                    if (hasCompanion) {
                        delay(500)
                        readCompanionStatus()
                        subscribeToCallState()
                    }
                    if (hasAms) {
                        delay(1000)
                        ams.attach(link).forEach(::subscribeToCharacteristic)
                    }
                }
            }
            AmsConstants.ENTITY_UPDATE_UUID -> ams.onEntityUpdateSubscribed()
        }
    }

    private fun failGatt(link: BluetoothGatt, reason: String) {
        if (link !== gatt) return
        Log.w(TAG, reason)
        closeGatt(link)
        _connectionState.value = ConnectionState.Error(reason)
        if (autoReconnect && targetDevice != null) scheduleReconnect()
    }

    private fun closeGatt(link: BluetoothGatt, disconnectLink: Boolean = true) {
        gatt = null
        linkConnected = false
        cachedDeviceName = null
        directConnectTimeout?.cancel()
        bondDiscoveryJob?.cancel()
        clearCharacteristics()
        if (disconnectLink) link.disconnect()
        link.close()
    }

    /**
     * Connect to a BLE device (iPhone).
     */
    fun connect(device: BluetoothDevice, autoReconnect: Boolean = true) =
        connect(device, autoReconnect, retryDiscovery = false)

    fun pair(device: BluetoothDevice, mode: ReconnectMode) {
        disconnect()
        pairingMode = mode
        connect(device, autoReconnect = false)
    }

    fun cancelPairing() {
        if (pairingMode != null) disconnect()
    }

    private fun connect(device: BluetoothDevice, autoReconnect: Boolean, retryDiscovery: Boolean) {
        // Guard: skip if already connected or connecting to this device
        val currentState = _connectionState.value
        if (gatt != null && gatt?.device?.address == device.address &&
            currentState.isLinkInUse) {
            Log.d(TAG, "Already connected/connecting to requested peer")
            return
        }

        if (!retryDiscovery) reconnectJob?.cancel()
        this.autoReconnect = autoReconnect
        this.userDisconnected = false
        this.targetDevice = device
        if (!retryDiscovery) serviceDiscoveryRetries = 0

        _connectionState.value = ConnectionState.Connecting(displayName(device.name))

        // A new link starts from scratch: stale characteristics would make it skip the ANCS subscription.
        gatt?.let(::closeGatt)
        gatt = connectGatt(device, autoConnect = false) // faster initial connection
    }

    /**
     * Reconnect to a previously bonded device using autoConnect.
     */
    fun reconnect(device: BluetoothDevice) {
        // Guard: skip if already connected or connecting to this device
        val currentState = _connectionState.value
        if (gatt != null && gatt?.device?.address == device.address &&
            currentState.isLinkInUse) {
            Log.d(TAG, "Already connected/connecting to requested peer; skipping reconnect")
            return
        }

        reconnectJob?.cancel()
        this.targetDevice = device
        this.autoReconnect = true
        this.userDisconnected = false
        this.serviceDiscoveryRetries = 0

        _connectionState.value = ConnectionState.Connecting(displayName(device.name))

        gatt?.let(::closeGatt)
        gatt = connectGatt(device, autoConnect = true) // chipset whitelist, battery efficient
    }

    /**
     * GATT callbacks run on the main thread, like the coroutines that share this
     * class's state (characteristics, descriptor queue, reconnect job).
     * Null (Bluetooth off) is treated like a disconnect.
     */
    private fun connectGatt(device: BluetoothDevice, autoConnect: Boolean): BluetoothGatt? {
        val connection = device.connectGatt(
            context,
            autoConnect,
            gattCallback,
            BluetoothDevice.TRANSPORT_LE,
            BluetoothDevice.PHY_LE_1M_MASK,
            Handler(Looper.getMainLooper())
        )
        if (connection == null) {
            Log.w(TAG, "connectGatt failed (Bluetooth off?)")
            _connectionState.value = ConnectionState.Disconnected()
            if (autoReconnect) scheduleReconnect()
        } else if (!autoConnect) {
            directConnectTimeout = scope.launch {
                delay(pairingAwareTimeout(connection, DIRECT_CONNECTION_TIMEOUT_MS))
                if (!linkConnected) failGatt(connection, "Bluetooth connection timed out")
            }
        }
        return connection
    }

    /**
     * Bluetooth was turned back on: reconnect right away instead of waiting for the backoff.
     * Falls back to the bonded iPhone when there is no target yet: a service started with
     * Bluetooth off sees no bonded devices, so it never set one.
     */
    fun onBluetoothOn() {
        if (userDisconnected || reconnectsByAdvertising) return
        val device = getBondedIPhone() ?: return
        reconnectDelay = INITIAL_RECONNECT_DELAY_MS
        reconnect(device)
    }

    /** The stack is gone: our BluetoothGatt is dead and no disconnect callback will come. */
    fun onBluetoothOff() {
        reconnectJob?.cancel()
        gatt?.let { closeGatt(it, disconnectLink = false) }
        _connectionState.value = ConnectionState.Disconnected("Bluetooth off")
    }

    /**
     * Write to the ANCS Control Point characteristic.
     */
    suspend fun writeControlPoint(data: ByteArray, stillCurrent: () -> Boolean): ControlPointWrite {
        val link = gatt ?: return ControlPointWrite.FAILED
        val char = controlPointChar ?: return ControlPointWrite.FAILED
        return writeCharacteristic(link, char, data, ancs = true, stillCurrent = stillCurrent)
    }

    private suspend fun writeCharacteristic(
        link: BluetoothGatt,
        char: BluetoothGattCharacteristic,
        data: ByteArray,
        ancs: Boolean,
        stillCurrent: () -> Boolean = { true }
    ): ControlPointWrite = operationLock.withLock {
        if (link !== gatt || (ancs && char !== controlPointChar) || !stillCurrent()) return@withLock ControlPointWrite.FAILED
        val completion = CompletableDeferred<Boolean>()
        pendingWrite = char to completion
        try {
            when (link.writeCharacteristic(char, data, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)) {
                BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY -> return@withLock ControlPointWrite.NOT_QUEUED
                BluetoothStatusCodes.SUCCESS -> Unit
                else -> return@withLock ControlPointWrite.FAILED
            }
            when (withTimeoutOrNull(CONTROL_POINT_TIMEOUT_MS) { completion.await() }) {
                true -> ControlPointWrite.ACKNOWLEDGED
                false -> ControlPointWrite.FAILED
                null -> {
                    // The result is unknown. Close the session before another ANCS write.
                    if (ancs) failGatt(link, "ANCS write timed out")
                    ControlPointWrite.FAILED
                }
            }
        } finally {
            pendingWrite = null
        }
    }

    /** Cached real device name read from GAP characteristic */
    private var cachedDeviceName: String? = null

    /**
     * Resolve a user-friendly device name from the bonded device list or GATT connection.
     * BLE advertised names are often truncated (e.g., "AncsBrid" instead of "iPhone").
     */
    private fun resolveDeviceName(): String {
        // Return cached GAP name if available
        cachedDeviceName?.let { return it }

        // Check bonded devices for a full name
        val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = bluetoothManager.adapter
        val bondedName = adapter?.bondedDevices?.firstOrNull { device ->
            device.address == gatt?.device?.address
        }?.name

        // Prefer the bonded name, fall back to GATT device name
        return displayName(bondedName ?: gatt?.device?.name)
    }

    private fun displayName(name: String?): String =
        if (name.isNullOrBlank() || isTruncatedBleName(name)) "iPhone" else name

    private fun isTruncatedBleName(name: String): Boolean {
        return name.startsWith("AncsBrid", ignoreCase = true) ||
            name.startsWith("AppleToWe", ignoreCase = true) ||
            name.startsWith("WearBrid", ignoreCase = true) ||
            name.startsWith("WearBridge", ignoreCase = true)
    }

    /**
     * Read the real device name from the GAP (Generic Access Profile) service.
     * The Device Name characteristic (0x2A00) contains the actual iPhone name
     * (e.g., "Karthik's iPhone Max") rather than the truncated BLE advertising name.
     */
    private suspend fun readGapDeviceName(link: BluetoothGatt) {
        val gapServiceUuid = java.util.UUID.fromString("00001800-0000-1000-8000-00805f9b34fb")
        val deviceNameUuid = java.util.UUID.fromString("00002A00-0000-1000-8000-00805f9b34fb")
        val service = link.getService(gapServiceUuid) ?: return
        val char = service.getCharacteristic(deviceNameUuid) ?: return
        val value = readCharacteristic(link, char) ?: return
        val name = String(value, Charsets.UTF_8)
        if (link === gatt && name.isNotBlank() && !isTruncatedBleName(name)) {
            cachedDeviceName = name
            Log.i(TAG, "GAP device name resolved")
            _connectionState.value = ConnectionState.Connected(name)
            onDeviceNameResolved?.invoke(name)
        }
    }

    /** Callback to notify the UI when the real device name is resolved */
    var onDeviceNameResolved: ((String) -> Unit)? = null

    /**
     * Read the companion app's status characteristic to notify the iPhone app
     * that the watch has connected. This triggers didReceiveRead on the iOS side.
     */
    private suspend fun readCompanionStatus() {
        val link = gatt ?: return
        val statusCharUuid = java.util.UUID.fromString("A0E3D5B2-4C6F-4E8A-9B2D-7F1E3A5C8D0B")
        val char = link.getService(AncsConstants.COMPANION_SERVICE_UUID)?.getCharacteristic(statusCharUuid) ?: return
        readCharacteristic(link, char)
    }

    private suspend fun readCharacteristic(link: BluetoothGatt, char: BluetoothGattCharacteristic): ByteArray? =
        operationLock.withLock {
            if (link !== gatt) return@withLock null
            val completion = CompletableDeferred<ByteArray?>()
            pendingRead = char to completion
            try {
                if (!link.readCharacteristic(char)) return@withLock null
                withTimeoutOrNull(CHARACTERISTIC_READ_TIMEOUT_MS) { completion.await() }
            } finally {
                pendingRead = null
            }
        }

    private suspend fun readAmsAttribute(link: BluetoothGatt, selector: ByteArray): String? {
        if (link !== gatt || amsExtendedReadFailed) return null
        val characteristic = link.getService(AmsConstants.AMS_SERVICE_UUID)
            ?.getCharacteristic(AmsConstants.ENTITY_ATTRIBUTE_UUID) ?: return null
        val result = if (writeCharacteristic(link, characteristic, selector, ancs = false) == ControlPointWrite.ACKNOWLEDGED) {
            readCharacteristic(link, characteristic)
        } else null
        if (link === gatt && result == null) amsExtendedReadFailed = true
        return result?.takeIf { it.size <= 2048 }?.decodeToString()
    }

    /**
     * Subscribe to the call state characteristic from the iOS companion app.
     * When enabled, the companion pushes real-time call state (ringing/active/ended).
     */
    fun subscribeToCallState() {
        val gatt = this.gatt ?: return
        val service = gatt.getService(AncsConstants.COMPANION_SERVICE_UUID) ?: run {
            Log.d(TAG, "subscribeToCallState: companion service not found")
            return
        }
        val char = service.getCharacteristic(AncsConstants.CALL_STATE_CHARACTERISTIC_UUID) ?: run {
            Log.d(TAG, "subscribeToCallState: call state characteristic not found")
            return
        }
        subscribeToCharacteristic(char)
        Log.i(TAG, "Subscribing to call state characteristic")
    }

    val canQuickReply: Boolean get() = BuildConfig.LEGACY_COMPANION && gatt?.getService(AncsConstants.COMPANION_SERVICE_UUID)
        ?.getCharacteristic(AncsConstants.QUICK_REPLY_CHARACTERISTIC_UUID) != null

    /**
     * Write quick reply payload to the iPhone companion app via BLE.
     * Format: "callerName|replyMessage"
     */
    fun writeQuickReply(payload: String) {
        if (!canQuickReply) return
        val gatt = this.gatt ?: run {
            Log.e(TAG, "writeQuickReply: no GATT connection")
            return
        }
        val service = gatt.getService(AncsConstants.COMPANION_SERVICE_UUID) ?: run {
            Log.e(TAG, "writeQuickReply: companion service not found")
            return
        }
        val char = service.getCharacteristic(AncsConstants.QUICK_REPLY_CHARACTERISTIC_UUID) ?: run {
            Log.e(TAG, "writeQuickReply: quick reply characteristic not found")
            return
        }
        val data = payload.toByteArray(Charsets.UTF_8)
        scope.launch {
            val result = writeCharacteristic(gatt, char, data, ancs = false)
            Log.i(TAG, "Quick Reply write result=$result")
        }
    }

    fun disconnect() {
        autoReconnect = false
        userDisconnected = true
        pairingMode = null
        reconnectJob?.cancel()
        gatt?.let(::closeGatt)
        targetDevice = null
        _connectionState.value = ConnectionState.Idle
    }

    /**
     * Get the bonded iPhone device if one exists.
     */
    fun getBondedIPhone(): BluetoothDevice? = savedIPhone(context)

    private fun subscribeToCharacteristic(characteristic: BluetoothGattCharacteristic) {
        val link = gatt ?: return
        descriptorWriteQueue.addLast(characteristic)
        if (descriptorWriteJob?.isActive == true) return

        descriptorWriteJob = scope.launch {
            while (descriptorWriteQueue.isNotEmpty()) {
                val next = descriptorWriteQueue.removeFirst()
                val descriptor = next.getDescriptor(AncsConstants.CCCD_UUID)
                val status = if (descriptor != null && link.setCharacteristicNotification(next, true)) {
                    writeDescriptor(link, descriptor)
                } else null
                if (link !== gatt) return@launch
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    onSubscribed(link, next)
                    continue
                }
                val reason = "Could not subscribe to ${next.uuid}"
                when (next.uuid) {
                    AncsConstants.DATA_SOURCE_UUID, AncsConstants.NOTIFICATION_SOURCE_UUID -> {
                        when (status) {
                            BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION,
                            BluetoothGatt.GATT_INSUFFICIENT_AUTHORIZATION,
                            BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION -> {
                                autoReconnect = false
                                closeGatt(link)
                                _connectionState.value = ConnectionState.NotificationsUnavailable
                            }
                            else -> failGatt(link, "ANCS subscription failed ($reason, status=$status)")
                        }
                        return@launch
                    }
                    else -> Log.w(TAG, reason)
                }
            }
        }
    }

    private suspend fun writeDescriptor(link: BluetoothGatt, descriptor: BluetoothGattDescriptor): Int? = operationLock.withLock {
        if (link !== gatt) return@withLock null
        val result = CompletableDeferred<Int>()
        pendingDescriptorWrite = descriptor to result
        val timeout = pairingAwareTimeout(link, DESCRIPTOR_TIMEOUT_MS)
        try {
            repeat(DESCRIPTOR_WRITE_ATTEMPTS) { attempt ->
                val status = link.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                when (status) {
                    BluetoothStatusCodes.SUCCESS -> {
                        return@withLock withTimeoutOrNull(timeout) { result.await() }
                    }
                    BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY -> {
                        if (attempt < DESCRIPTOR_WRITE_ATTEMPTS - 1) delay(DESCRIPTOR_RETRY_DELAY_MS)
                    }
                    else -> return@withLock null
                }
            }
            null
        } finally {
            if (pendingDescriptorWrite?.second === result) pendingDescriptorWrite = null
        }
    }

    fun onAttributeResponseTimeout() {
        gatt?.let { failGatt(it, "ANCS attribute response timed out") }
    }

    private fun pairingAwareTimeout(link: BluetoothGatt, timeout: Long): Long =
        if (link.device.bondState == BluetoothDevice.BOND_BONDED) timeout else PAIRING_TIMEOUT_MS

    /** In [ReconnectMode.ADVERTISE] the iPhone reconnects to us; AncsService advertises for it. */
    private val reconnectsByAdvertising: Boolean
        get() = ReconnectMode.get(context) == ReconnectMode.ADVERTISE

    private fun scheduleReconnect() {
        if (reconnectsByAdvertising || ReconnectMode.isPaused(context)) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            Log.i(TAG, "Scheduling reconnect in ${reconnectDelay}ms")
            delay(reconnectDelay)
            reconnectDelay = (reconnectDelay * 2).coerceAtMost(MAX_RECONNECT_DELAY_MS)
            targetDevice?.let { reconnect(it) }
        }
    }

    private fun clearCharacteristics() {
        BridgeDiagnostics.batteryService(null)
        amsExtendedReadFailed = false
        serviceDiscoveryJob?.cancel()
        serviceDiscoveryJob = null
        descriptorWriteJob?.cancel()
        descriptorWriteJob = null
        optionalServicesJob?.cancel()
        pendingWrite?.second?.complete(false)
        pendingRead?.second?.complete(null)
        notificationSourceChar = null
        controlPointChar = null
        descriptorWriteQueue.clear()
        ams.reset()
    }

    fun destroy() {
        autoReconnect = false
        scope.cancel()
        gatt?.let(::closeGatt)
    }
}
